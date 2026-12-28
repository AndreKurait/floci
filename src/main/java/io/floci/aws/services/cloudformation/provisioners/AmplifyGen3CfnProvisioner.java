package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.amplifygen3.AmplifyGen3Service;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Provisions {@code AWS::AmplifyGen3::App} and {@code Environment}, whose {@code Ref} is the ARN of each. An app holds
 * the settings and variables of its production and preview environments; an {@code Environment} is a custom one.
 *
 * <p>An update sends the properties the template has. Of those it drops, the backend of an app, the branches of an
 * {@code Environment} and the variables are removed, and so are the tags the stack gave; the other settings keep their
 * value. An app that adds or drops its repository changes the create-only {@code ProductionBranch}, so the update needs
 * a new {@code AppName} to replace it.
 */
@ApplicationScoped
public class AmplifyGen3CfnProvisioner implements CfnResourceProvisioner {

    private static final String APP = "AWS::AmplifyGen3::App";
    private static final String ENVIRONMENT = "AWS::AmplifyGen3::Environment";
    /** The environments an app holds, by the property that has each. */
    private static final Map<String, String> HELD =
            Map.of("ProductionEnvironment", "production", "PreviewEnvironment", "preview");
    private static final String VARIABLES = "EnvironmentVariables";
    /** What an environment has settings of only as long as its app has them. */
    private static final Set<String> OF_THE_APP = Set.of("SourceConfig", "Backend");
    private static final List<String> LOG_GROUPS = List.of("/Web/AccessLogConfig/CloudWatchLogsConfig",
            "/Backend/DatabaseLogConfig/CloudWatchLogsConfig", "/WafLogConfigs/0/CloudWatchLogsConfig");
    private static final String ACCESS_LOG_GROUP = "Web.AccessLogConfig.CloudWatchLogsConfig.LogGroupArn";

    private static final String SNAPSHOT = CfnRollback.AMPLIFY_GEN3_UPDATE_SNAPSHOT_ATTR;
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AmplifyGen3Service gen3;
    private final EmulatorConfig config;

    @Inject
    public AmplifyGen3CfnProvisioner(AmplifyGen3Service gen3, EmulatorConfig config) {
        this.gen3 = gen3;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(APP, ENVIRONMENT);
    }

    @Override
    public boolean serviceDisabled() {
        return !config.services().amplifygen3().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.amplifygen3.enabled";
    }

    /** Creates the entity, or updates the one the resource has, and leaves its ARN as the physical id. */
    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String type = r.getResourceType();
        refuseReadOnly(type, props);
        ObjectNode body = (ObjectNode) CfnPropertyTypes.readValidated(type, props, ctx.engine());
        Map<String, String> tags = tags(body);
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement()) {
            updateInPlace(r, ctx, props, body, tags);
            return;
        }
        String region = ctx.region();
        String app = JsonNodes.asText(body.path("AppName"));
        // Only a create-only property other than the name can be what replaces an app that keeps its name.
        if (APP.equals(type) && ctx.isUpdate() && Named.find(ctx.priorPhysicalId())
                .filter(prior -> prior.app().equals(app)).isPresent()) {
            throw CfnExceptions.customNamedReplacement(app);
        }
        String identifier = APP.equals(type) ? app
                : app + "|" + JsonNodes.asText(body.path("EnvironmentName"));
        String arn = handled(type, identifier, () -> APP.equals(type)
                ? createApp(body, tags, region) : createEnvironment(body, tags, region));
        r.setPhysicalId(arn);
        CfnRollback.guarded(r, ctx, true, () -> delete(type, arn, region), () -> { }, () -> handled(type, arn, () -> {
            applyEnvironments(type, Named.of(arn), body, property -> Edit.OF_NEW);
            describe(r);
            return arn;
        }));
    }

    private String createApp(ObjectNode body, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String member : List.of("AppName", "SourceConfig", "Web", "Backend")) {
            if (body.has(member)) {
                request.set(member, body.get(member));
            }
        }
        request.set("Tags", MAPPER.valueToTree(tags));
        ArrayNode environments = request.putArray("DefaultEnvironmentsConfiguration");
        HELD.forEach((property, name) -> {
            JsonNode held = body.get(property);
            ObjectNode permissions = environments.addObject().put("EnvironmentType", name.toUpperCase())
                    .putObject("EnvironmentPermissionsConfig");
            permissions.set("ExecutionRoleArn", held.get("EnvironmentRoleArn"));
            if (held.has("EnvironmentRolePermissionMode")) {
                permissions.set("PermissionMode", held.get("EnvironmentRolePermissionMode"));
            }
        });
        return gen3.createApp(request, region).arn();
    }

    private String createEnvironment(ObjectNode body, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String member : List.of("EnvironmentName", "EnvironmentRoleArn")) {
            request.set(member, body.get(member));
        }
        request.set("Tags", MAPPER.valueToTree(tags));
        return gen3.createEnvironment(JsonNodes.asText(body.get("AppName")), request, region).arn();
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, JsonNode props, ObjectNode body,
                               Map<String, String> tags) {
        String type = r.getResourceType();
        Set<String> dropped = ctx.changes(type, props).dropped();
        String arn = ctx.priorPhysicalId();
        Named named = Named.of(arn);
        JsonNode before = MAPPER.valueToTree(handled(type, arn, () -> stored(type, named)));
        r.setPhysicalId(arn);
        r.getAttributes().put(SNAPSHOT, before.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> handled(type, arn, () -> {
            if (dropped.contains("SourceConfig")) {
                body.putObject("SourceConfig").putObject("NoSource");
            }
            if (APP.equals(type)) {
                updateApp(named, ctx.written(APP, props, body), dropped.contains("Backend"));
            }
            applyEnvironments(type, named, body, property -> edit(property, props, dropped, ctx));
            MovedTags.move(r, tags, ctx, arn, this::tagCalls);
            describe(r);
            return arn;
        }));
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> gen3.listTags(region, arn), keys -> gen3.untagResource(region, arn, keys),
                tags -> gen3.tagResource(region, arn, tags));
    }

    private void updateApp(Named named, JsonNode body, boolean dropsBackend) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String member : List.of("SourceConfig", "Web", "Backend")) {
            if (body.has(member)) {
                request.set(member, body.get(member).deepCopy());
            }
        }
        request.path("SourceConfig").forEach(repository -> repository.asObject().remove("ProductionBranch"));
        if (!request.isEmpty()) {
            gen3.updateApp(named.app(), request, named.region());
        }
        if (dropsBackend) {
            gen3.removeBackend(named.app(), named.region());
        }
    }

    /**
     * Gives each environment the resource has its settings and variables. {@code edits} tells what of it is written: of
     * an app by the property that holds the environment, of an environment by null.
     */
    private void applyEnvironments(String type, Named named, ObjectNode body, Function<String, Edit> edits) {
        if (ENVIRONMENT.equals(type)) {
            applyEnvironment(named.app(), named.environment(), body, edits.apply(null), named.region());
            return;
        }
        HELD.forEach((property, name) ->
                applyEnvironment(named.app(), name, body.get(property), edits.apply(property), named.region()));
    }

    /**
     * What is written of an environment: the members that {@code writes} accepts, and of the variables that the template
     * lacks those go that {@code removes} accepts. {@code hadVariables} is whether the template before had any.
     */
    private record Edit(Predicate<String> writes, Predicate<String> removes, boolean hadVariables) {
        private static final Edit OF_NEW = new Edit(member -> true, variable -> true, false);
    }

    /**
     * An update writes what the template changed of an environment and takes away the variables an earlier template gave
     * it. What was changed outside the stack stays: its right was not asked for. {@code held} is the property of an app
     * that holds the environment, or null for an environment of its own.
     */
    private static Edit edit(String held, JsonNode props, Set<String> dropped, ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        if (prior == null) {
            return Edit.OF_NEW;
        }
        JsonNode before = ctx.priorEngine().resolveNode(held == null ? prior : prior.path(held));
        boolean hadVariables = before.has(VARIABLES);
        if (ctx.writesAll()) {
            return new Edit(member -> true, variable -> true, hadVariables);
        }
        JsonNode now = ctx.engine().resolveNode(held == null ? props : props.path(held));
        Set<String> given = keys(before.path(VARIABLES));
        // An environment whose app loses its repository or backend cannot keep the settings of one: that is refused.
        return new Edit(member -> held != null && OF_THE_APP.contains(member) && dropped.contains(member)
                || !before.path(member).equals(now.path(member))
                && !ctx.leaves(held == null ? ENVIRONMENT : APP, props, held == null ? member : held),
                given::contains, hadVariables);
    }

    private static Set<String> keys(JsonNode variables) {
        Set<String> keys = new HashSet<>();
        variables.forEach(variable -> keys.add(JsonNodes.asText(variable.path("Key"))));
        return keys;
    }

    private void applyEnvironment(String app, String name, JsonNode settings, Edit edit, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String member : List.of("EnvironmentRoleArn", "EnvironmentRolePermissionMode", "GradualRolloutConfig",
                "NetworkConfig", "SourceConfig", "WafLogConfigs", "Web", "Backend")) {
            if (settings.has(member) && edit.writes().test(member)) {
                request.set(member, settings.get(member).deepCopy());
            }
        }
        if (request.path("Backend").path("Auth").isObject()) {
            request.withObject("Backend").put("Auth", request.get("Backend").get("Auth").toString());
        }
        if (!request.isEmpty()) {
            gen3.updateEnvironment(app, name, request, region);
        }
        JsonNode variables = settings.path(VARIABLES);
        if (!variables.isArray() && !edit.hadVariables() || !edit.writes().test(VARIABLES)) {
            return;
        }
        List<String> unwanted = new ArrayList<>(gen3.getEnvironment(app, name, region).variables().keySet());
        unwanted.removeIf(edit.removes().negate());
        unwanted.removeAll(keys(variables));
        if (!unwanted.isEmpty()) {
            gen3.deleteVariables(app, name, unwanted, region);
        }
        if (!variables.isEmpty()) {
            ObjectNode put = MAPPER.createObjectNode();
            put.set(VARIABLES, variables);
            gen3.putVariables(app, name, put, region);
        }
    }

    private static void refuseReadOnly(String type, JsonNode props) {
        if (ENVIRONMENT.equals(type)) {
            CfnExceptions.refuseReadOnly(props, List.of("EnvironmentArn", "Type", "CreatedAt"));
            refuseLogGroups(props);
            return;
        }
        CfnExceptions.refuseReadOnly(props, List.of("AppArn", "CreatedAt"));
        for (String property : HELD.keySet()) {
            CfnExceptions.refuseReadOnly(props.path(property),
                    List.of("EnvironmentName", "EnvironmentArn", "CreatedAt"));
            refuseLogGroups(props.path(property));
        }
    }

    private static void refuseLogGroups(JsonNode environment) {
        LOG_GROUPS.forEach(path -> CfnExceptions.refuseReadOnly(environment.at(path), List.of("LogGroupArn")));
    }

    private static Map<String, String> tags(ObjectNode body) {
        Map<String, String> tags = new HashMap<>();
        for (JsonNode tag : body.path("Tags")) {
            tags.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value")));
        }
        return ReservedTags.stripReservedTags(tags);
    }

    /** What {@code call} answers, with the service's refusals told as CloudFormation tells them. */
    private static <T> T handled(String type, String identifier, Supplier<T> call) {
        try {
            return call.get();
        } catch (AwsException e) {
            throw switch (e.getErrorCode()) {
                case NOT_FOUND -> CfnExceptions.notFound(type, identifier);
                case "ConflictException" -> CfnExceptions.alreadyExists(type, identifier);
                default -> e;
            };
        }
    }

    // --------------------------------------------------------------- answers

    /** Writes the attributes of the entity the resource has. */
    private void describe(StackResource r) {
        Named named = Named.of(r.getPhysicalId());
        if (ENVIRONMENT.equals(r.getResourceType())) {
            Gen3Environment environment = gen3.getEnvironment(named.app(), named.environment(), named.region());
            r.getAttributes().put("EnvironmentArn", environment.arn());
            r.getAttributes().put("Type", environment.type());
            r.getAttributes().put("CreatedAt", dateTime(environment.createdAt()));
            describeAccessLogs(r, "", environment);
            return;
        }
        Gen3App app = gen3.getApp(named.app(), named.region());
        r.getAttributes().put("AppArn", app.arn());
        r.getAttributes().put("CreatedAt", dateTime(app.createdAt()));
        HELD.forEach((property, name) -> {
            Gen3Environment environment = app.environments().get(name);
            r.getAttributes().put(property + ".EnvironmentName", name);
            r.getAttributes().put(property + ".EnvironmentArn", environment.arn());
            r.getAttributes().put(property + ".CreatedAt", dateTime(environment.createdAt()));
            describeAccessLogs(r, property + ".", environment);
        });
    }

    /** The log group of an environment that delivers its access logs there. */
    private static void describeAccessLogs(StackResource r, String prefix, Gen3Environment environment) {
        JsonNode logs = environment.settings().at(LOG_GROUPS.getFirst());
        if ("ENABLED".equals(logs.path("Status").stringValue(null))) {
            r.getAttributes().put(prefix + ACCESS_LOG_GROUP, logs.get("LogGroupArn").stringValue());
        } else {
            r.getAttributes().remove(prefix + ACCESS_LOG_GROUP);
        }
    }

    private static String dateTime(double epochSeconds) {
        return Instant.ofEpochMilli(EpochSeconds.toMillis(epochSeconds)).toString();
    }

    // --------------------------------------------------------------- delete

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Optional<Named> found = Named.find(physicalId);
        if (found.isEmpty()) {
            return;
        }
        Named named = found.get();
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (APP.equals(resourceType)) {
                gen3.deleteApp(named.app(), named.region());
            } else {
                gen3.deleteEnvironment(named.app(), named.environment(), named.region());
            }
        }, NOT_FOUND);
    }

    // -------------------------------------------------------------- rollback

    private Object stored(String type, Named named) {
        return APP.equals(type) ? gen3.getApp(named.app(), named.region())
                : gen3.getEnvironment(named.app(), named.environment(), named.region());
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT);
    }

    /** With neither a replacement nor a snapshot the update failed before it changed anything. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            restoreSnapshot(resource);
        }
        return true;
    }

    /** The snapshot is spent only once it was written back, so that a restore that fails can be tried again. */
    private void restoreSnapshot(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        Named named = Named.of(resource.getPhysicalId());
        try {
            if (APP.equals(resource.getResourceType())) {
                gen3.restore(MAPPER.treeToValue(snapshot, Gen3App.class), named.region());
            } else {
                gen3.restore(named.app(), MAPPER.treeToValue(snapshot, Gen3Environment.class), named.region());
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Amplify Gen 3 update snapshot for "
                    + resource.getLogicalId(), e);
        }
        MovedTags.restore(resource, this::tagCalls);
        resource.getAttributes().remove(SNAPSHOT);
    }

    /** What an ARN names: {@code app/<app>}, followed by {@code /environment/<environment>} for an environment. */
    private record Named(String region, String app, String environment) {

        private static final Pattern RESOURCE = Pattern.compile("app/([^/]+)(?:/environment/([^/]+))?");

        private static Named of(String arn) {
            return find(arn).orElseThrow(() ->
                    new IllegalStateException(arn + " is not the ARN of an Amplify Gen 3 app or environment"));
        }

        /** Empty for a physical id that is no ARN of the service, which names nothing. */
        private static Optional<Named> find(String arn) {
            if (!AwsArnUtils.isArnFor(arn, "amplifygen3")) {
                return Optional.empty();
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            Matcher resource = RESOURCE.matcher(parsed.resource());
            return resource.matches()
                    ? Optional.of(new Named(parsed.region(), resource.group(1), resource.group(2))) : Optional.empty();
        }
    }
}
