package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/** CodeDeploy applications and configurations, with the legacy group entry point retained for rollback compatibility. */
@ApplicationScoped
public class CodeDeployCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CodeDeploy::Application";
    private static final String APPLICATION = "AWS::CodeDeploy::Application";
    private static final String GROUP = "AWS::CodeDeploy::DeploymentGroup";
    private static final String CONFIG = "AWS::CodeDeploy::DeploymentConfig";
    private static final int CONFIG_NAME_MAX_LENGTH = 100;
    private static final String UNCHANGED_CONFIG_ATTR = "__FlociCodeDeployUnchangedConfiguration";
    private static final String APPLICATION_ATTR = CfnRollback.USES_ATTR_PREFIX + "CodeDeployApplication";
    private static final String PLATFORM_ATTR = CfnRollback.USES_ATTR_PREFIX + "CodeDeployPlatform";
    private static final String CONFIGURATION_ATTR = CfnRollback.USES_ATTR_PREFIX + "CodeDeployConfiguration";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> FIELDS = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> TAGS = new TypeReference<>() {};
    private static final List<String> GROUP_FIELDS = List.of(
            "AlarmConfiguration", "AutoRollbackConfiguration", "AutoScalingGroups",
            "BlueGreenDeploymentConfiguration", "DeploymentQueue", "DeploymentStyle", "ECSServices", "Ec2TagFilters",
            "Ec2TagSet", "LoadBalancerInfo", "OnPremisesInstanceTagFilters", "OnPremisesTagSet",
            "OutdatedInstancesStrategy", "TerminationHookEnabled", "TriggerConfigurations");
    private static final Set<String> BOOLEAN_FIELDS = Set.of(
            "Enabled", "IgnorePollAlarmFailure", "TerminationHookEnabled");
    private static final Set<String> INTEGER_FIELDS = Set.of("WaitTimeInMinutes", "TerminationWaitTimeInMinutes");
    private static final Map<String, Set<String>> CONFIG_MEMBERS = Map.of(
            "MinimumHealthyHosts", Set.of("Type", "Value"),
            "MinimumHealthyHostsPerZone", Set.of("Type", "Value"),
            "TrafficRoutingConfig", Set.of("Type", "TimeBasedCanary", "TimeBasedLinear"),
            "TimeBasedCanary", Set.of("CanaryInterval", "CanaryPercentage"),
            "TimeBasedLinear", Set.of("LinearInterval", "LinearPercentage"),
            "ZonalConfig", Set.of("FirstZoneMonitorDurationInSeconds", "MonitorDurationInSeconds",
                    "MinimumHealthyHostsPerZone"));
    private static final Map<String, Set<String>> CONFIG_REQUIRED = Map.of(
            "MinimumHealthyHosts", Set.of("Type", "Value"),
            "MinimumHealthyHostsPerZone", Set.of("Type", "Value"),
            "TrafficRoutingConfig", Set.of("Type"),
            "TimeBasedCanary", Set.of("CanaryInterval", "CanaryPercentage"),
            "TimeBasedLinear", Set.of("LinearInterval", "LinearPercentage"));
    private static final Set<String> CONFIG_INTEGER_FIELDS = Set.of(
            "Value", "CanaryInterval", "CanaryPercentage", "LinearInterval", "LinearPercentage");
    private static final Set<String> CONFIG_LONG_FIELDS = Set.of(
            "FirstZoneMonitorDurationInSeconds", "MonitorDurationInSeconds");

    private final CodeDeployService codeDeployService;

    @Inject
    public CodeDeployCfnProvisioner(CodeDeployService codeDeployService) {
        this.codeDeployService = codeDeployService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(APPLICATION, CONFIG);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (type, id, region) -> delete(resource, type, id, region));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR);
        resource.getAttributes().remove(CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
        if (GROUP.equals(resource.getResourceType())) {
            Set<String> retained = new HashSet<>(ReplacementCleanup.owedPhysicalIds(resource));
            retained.add(resource.getPhysicalId());
            ObjectNode saved = applications(resource);
            saved.retain(retained);
            resource.getAttributes().put(CfnRollback.CODEDEPLOY_GROUP_APPLICATIONS_ATTR, saved.toString());
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (APPLICATION.equals(resource.getResourceType())) {
            if (ReplacementCleanup.rollback(resource, (type, id, region) -> delete(resource, type, id, region))) {
                return true;
            }
            JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
            if (snapshot == null) {
                return false;
            }
            if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                    (createdId, region) -> delete(resource, APPLICATION, createdId, region))) {
                return true;
            }
            restoreTags(snapshot);
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
            return true;
        }
        if (!ReplacementCleanup.rollback(resource, (type, id, region) -> delete(resource, type, id, region))) {
            if (CONFIG.equals(resource.getResourceType())) {
                return resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR) != null;
            }
            restore(resource);
        }
        return true;
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return switch (resourceType) {
            case APPLICATION -> properties.identifying(
                    id -> codeDeployService.getApplication(region, id.getFirst()) != null);
            case CONFIG -> properties.identifying(
                    id -> codeDeployService.getDeploymentConfig(region, id.getFirst()) != null);
            default -> Optional.empty();
        };
    }

    @Override
    public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        JsonNode props = properties == null ? MAPPER.createObjectNode()
                : ctx.engine().resolveNodeOmittingNoValue(properties);
        resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR);
        resource.getAttributes().remove(CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        switch (resource.getResourceType()) {
            case APPLICATION -> application(resource, props, ctx);
            case GROUP -> group(resource, props, ctx);
            case CONFIG -> configuration(resource, properties, ctx);
            default -> throw new IllegalArgumentException("Unsupported CodeDeploy type " + resource.getResourceType());
        }
    }

    private void configuration(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = props == null ? MAPPER.createObjectNode() : ctx.engine().resolveNodeOmittingNoValue(props);
        String explicitName = ctx.resolveOptionalWritten(resolved, "DeploymentConfigName");
        if (explicitName != null && (explicitName.isBlank() || explicitName.length() > CONFIG_NAME_MAX_LENGTH)) {
            throw invalid("DeploymentConfigName must be nonblank and at most 100 characters");
        }
        String platform = ctx.resolveOrDefault(resolved, "ComputePlatform", "Server");
        Map<String, Object> hosts = configurationObject(resolved, "MinimumHealthyHosts", "#");
        Map<String, Object> traffic = configurationObject(resolved, "TrafficRoutingConfig", "#");
        Map<String, Object> zones = configurationObject(resolved, "ZonalConfig", "#");
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        String name = ctx.changes(CONFIG, props, explicitName, resource.getLogicalId(), CONFIG_NAME_MAX_LENGTH,
                false, UnaryOperator.identity(), stub).name();
        if (ctx.reusesPriorEntity(name) && !stub) {
            codeDeployService.getDeploymentConfig(ctx.region(), name);
            resource.getAttributes().put(UNCHANGED_CONFIG_ATTR, "true");
            return;
        }
        ctx.requireCreate(resource, props);
        codeDeployService.createDeploymentConfig(ctx.region(), name, hosts, platform, traffic, zones);
        resource.setPhysicalId(name);
        if (stub) {
            resource.getAttributes().remove("Arn");
        }
    }

    /** CodeDeploy uses lower-camel member names and 64-bit integers for zone monitoring durations. */
    private static Map<String, Object> configurationObject(JsonNode parent, String property, String parentPath) {
        JsonNode value = parent.get(property);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isObject()) {
            throw invalid(property + " must be an object");
        }
        String path = parentPath + "/" + property;
        for (String required : CONFIG_REQUIRED.getOrDefault(property, Set.of())) {
            if (!value.hasNonNull(required)) {
                throw CfnPropertyTypes.modelValidation(path + ": required key [" + required + "] not found)");
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            String key = member.getKey();
            if (!CONFIG_MEMBERS.get(property).contains(key)) {
                throw invalid(property + " does not support " + key);
            }
            if (!member.getValue().isNull()) {
                String apiName = Character.toLowerCase(key.charAt(0)) + key.substring(1);
                Object apiValue = CONFIG_MEMBERS.containsKey(key)
                        ? configurationObject(value, key, path) : configurationValue(member.getValue(), key);
                result.put(apiName, apiValue);
            }
        }
        return result;
    }

    private static Object configurationValue(JsonNode value, String property) {
        if (value.isContainer() || value.isNull()) {
            throw invalid(property + " must be a scalar");
        }
        try {
            if (CONFIG_INTEGER_FIELDS.contains(property)) {
                return Integer.parseInt(JsonNodes.asText(value));
            }
            if (CONFIG_LONG_FIELDS.contains(property)) {
                return Long.parseLong(JsonNodes.asText(value));
            }
        } catch (NumberFormatException invalidNumber) {
            throw invalid(property + " must be a valid integer");
        }
        return JsonNodes.asText(value);
    }

    private void application(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String explicitName = ctx.resolveOptionalWritten(props, "ApplicationName");
        boolean hasExplicitName = explicitName != null;
        String priorPhysicalId = ctx.priorPhysicalId();

        // ApplicationName and ComputePlatform are create-only; only tags update in place.
        boolean replaces = ctx.isUpdate() && ctx.changes(APPLICATION, props).requiresReplacement();
        if (replaces && hasExplicitName && explicitName.equals(priorPhysicalId)) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        }
        String name;
        if (hasExplicitName) {
            name = explicitName;
        } else if (ctx.isUpdate() && !replaces) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), APPLICATION_NAME_MAX_LENGTH, false);
        }

        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A stack from before this type had a provisioner, or deployed while CodeDeploy was disabled,
        // holds the dispatcher's stub, which names no application: taking over its id is a create.
        boolean stub = CfnResourceDispatcher.isStub(priorPhysicalId, attributesBefore);
        r.setPhysicalId(name);
        boolean reuses = ctx.reusesPriorEntity(name) && !stub;
        if (reuses && applicationExists(ctx.region(), name)) {
            updateTagsInPlace(r, ctx, name, tags);
        } else {
            ctx.requireCreate(r, props);
            codeDeployService.createApplication(ctx.region(), name,
                    ctx.resolveOptionalWritten(props, "ComputePlatform"), toTagList(tags));
            if (reuses) {
                // The application the update started from is gone, so this one is the update's to undo.
                CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
            }
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        if (stub) {
            // The type has no Arn attribute; a rollback puts the stub's back from the cleanup record.
            r.getAttributes().remove("Arn");
        }
    }

    private void group(StackResource resource, JsonNode props, ProvisionContext ctx) {
        for (String property : List.of("Deployment", "Ec2DeploymentOptions")) {
            if (props.hasNonNull(property)) {
                throw invalid(property + " requires deployment execution that this CloudFormation handler does not support");
            }
        }
        rejectCombination(props, "Ec2TagFilters", "Ec2TagSet");
        rejectCombination(props, "OnPremisesInstanceTagFilters", "OnPremisesTagSet");
        String application = required(props, "ApplicationName", ctx);
        String role = required(props, "ServiceRoleArn", ctx);
        String config = ctx.resolveOptional(props, "DeploymentConfigName");
        if (config == null && ctx.previouslyDeclared("DeploymentConfigName")) {
            config = "CodeDeployDefault.OneAtATime";
        }
        boolean applicationChanged = existing(resource, ctx)
                && !application.equals(resource.getAttributes().get(APPLICATION_ATTR));
        String name = name(resource, props, "DeploymentGroupName", applicationChanged, ctx);
        String arn = codeDeployService.deploymentGroupArn(ctx.region(), application, name);
        Map<String, Object> fields = groupFields(props, ctx);
        if (existing(resource, ctx) && ctx.reusesPriorEntity(name)) {
            DeploymentGroup current = codeDeployService.getDeploymentGroup(ctx.region(), application, name);
            snapshot(resource, ctx.region(), arn, current);
            String desiredConfig = config;
            CfnRollback.guarded(resource, ctx, false, () -> {}, () -> restore(resource), () -> {
                codeDeployService.updateDeploymentGroup(ctx.region(), application, name, null, desiredConfig, role,
                        fields);
                MovedTags.move(resource, props, ctx, arn, this::tagCalls);
            });
        } else {
            ctx.requireCreate(resource, props);
            codeDeployService.createDeploymentGroup(ctx.region(), application, name, config, role, fields, List.of());
            resource.setPhysicalId(name);
            resource.getAttributes().put(APPLICATION_ATTR, application);
            rememberApplication(resource, name, application);
            CfnRollback.guarded(resource, ctx, true, () -> delete(resource, ctx.region()), () -> {},
                    () -> CfnRollback.tagDesired(ctx.resolveTags(props, "Tags"), tagCalls(arn, ctx.region()).tag()));
        }
    }

    private static boolean existing(StackResource resource, ProvisionContext ctx) {
        return ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
    }

    private static String name(StackResource resource, JsonNode props, String property,
                               boolean identityChanged, ProvisionContext ctx) {
        String explicit = ctx.resolveOptional(props, property);
        if (explicit != null && !explicit.matches("[A-Za-z0-9+=,.@_-]{1,100}")) {
            throw invalid(property + " must be a valid CodeDeploy name of 1 to 100 characters");
        }
        if (!existing(resource, ctx)) {
            return explicit == null ? ctx.generatePhysicalName(resource.getLogicalId(), 100, false) : explicit;
        }
        String name = ctx.stablePhysicalName(explicit, resource.getLogicalId(), 100, false);
        boolean removedName = explicit == null && ctx.previouslyDeclared(property);
        if (removedName || (identityChanged && ctx.reusesPriorEntity(name))) {
            if (explicit != null) {
                throw invalid("Replacing this resource requires a new " + property);
            }
            return ctx.generatePhysicalName(resource.getLogicalId(), 100, false);
        }
        return name;
    }

    private static String required(JsonNode props, String property, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, property);
        if (value == null || value.isBlank()) {
            throw invalid(property + " is required");
        }
        return value;
    }

    private static void rejectCombination(JsonNode props, String first, String second) {
        if (props.hasNonNull(first) && props.hasNonNull(second)) {
            throw invalid(first + " and " + second + " cannot be combined");
        }
    }

    private static Map<String, Object> groupFields(JsonNode props, ProvisionContext ctx) {
        Map<String, Object> fields = new LinkedHashMap<>();
        Set<String> dropped = ctx.droppedProperties(props);
        for (String property : GROUP_FIELDS) {
            if (props.hasNonNull(property)) {
                fields.put(apiName(property), apiValue(property, props.get(property)));
            } else if (dropped.contains(property)) {
                fields.put(apiName(property), null);
            }
        }
        return fields;
    }

    /** Convert CFN's nested names and tag-set wrappers, preserving the API's capitalized tag fields. */
    private static Object apiValue(String property, JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (BOOLEAN_FIELDS.contains(property)) {
            if (!node.isBoolean() && !(node.isString()
                    && Set.of("true", "false").contains(JsonNodes.asText(node)))) {
                throw invalid(property + " must be a boolean");
            }
            return JsonNodes.asBoolean(node, false);
        }
        if (INTEGER_FIELDS.contains(property)) {
            try {
                return Integer.parseInt(JsonNodes.asText(node));
            } catch (NumberFormatException e) {
                throw invalid(property + " must be an integer");
            }
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>();
            for (JsonNode child : node) {
                String wrapper = switch (property) {
                    case "Ec2TagSetList" -> "Ec2TagGroup";
                    case "OnPremisesTagSetList" -> "OnPremisesTagGroup";
                    default -> null;
                };
                values.add(apiValue(wrapper == null ? property : wrapper,
                        wrapper == null ? child : child.path(wrapper)));
            }
            return values;
        }
        if (node.isObject()) {
            Map<String, Object> values = new LinkedHashMap<>();
            node.properties().forEach(entry ->
                    values.put(apiName(entry.getKey()), apiValue(entry.getKey(), entry.getValue())));
            return values;
        }
        return MAPPER.convertValue(node, Object.class);
    }

    private static String apiName(String name) {
        return switch (name) {
            case "Key", "Value", "Type" -> name;
            case "ECSServices" -> "ecsServices";
            default -> Character.toLowerCase(name.charAt(0)) + name.substring(1);
        };
    }

    private void snapshot(StackResource resource, String region, String arn, DeploymentGroup group) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("arn", arn);
        if (group != null) {
            snapshot.set("group", MAPPER.valueToTree(group));
        }
        resource.getAttributes().put(CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private void restore(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        JsonNode group = snapshot.get("group");
        if (group != null) {
            Map<String, Object> fields = MAPPER.convertValue(group, FIELDS);
            for (String property : GROUP_FIELDS) {
                fields.putIfAbsent(apiName(property), null);
            }
            codeDeployService.updateDeploymentGroup(JsonNodes.asText(snapshot.path("region")),
                    JsonNodes.asText(group.path("applicationName")),
                    JsonNodes.asText(group.path("deploymentGroupName")), null,
                    JsonNodes.asText(group.path("deploymentConfigName")),
                    JsonNodes.asText(group.path("serviceRoleArn")), fields);
        }
        if (snapshot.has("tags")) {
            // Floci once kept the tags here.
            MovedTags.Calls calls = tagCalls(JsonNodes.asText(snapshot.path("arn")), null);
            Map<String, String> held = calls.held().get();
            CfnRollback.reconcileTags(held, held.keySet(), MAPPER.convertValue(snapshot.path("tags"), TAGS),
                    calls.untag(), calls.tag());
        }
        MovedTags.restore(resource, this::tagCalls);
        resource.getAttributes().remove(UNCHANGED_CONFIG_ATTR);
        resource.getAttributes().remove(CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR);
    }

    private Map<String, String> tags(String arn) {
        return codeDeployService.listTagsForResource(arn).stream()
                .collect(Collectors.toMap(tag -> tag.get("Key"), tag -> tag.get("Value")));
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> tags(arn), keys -> codeDeployService.untagResource(arn, keys),
                tags -> codeDeployService.tagResource(arn, toTagList(tags)));
    }

    /**
     * Ref is only the group name. Keep its application separately through replacement cleanup,
     * including a failed replacement whose cleanup must be retried after prior attributes return.
     */
    private static ObjectNode applications(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, CfnRollback.CODEDEPLOY_GROUP_APPLICATIONS_ATTR);
        return saved == null ? MAPPER.createObjectNode() : (ObjectNode) saved;
    }

    private static void rememberApplication(StackResource resource, String group, String application) {
        ObjectNode saved = applications(resource);
        saved.put(group, application);
        resource.getAttributes().put(CfnRollback.CODEDEPLOY_GROUP_APPLICATIONS_ATTR, saved.toString());
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return;
        }
        delete(resource, resource.getResourceType(), resource.getPhysicalId(), region);
    }

    private void delete(StackResource resource, String type, String id, String region) {
        if (id == null || id.isBlank()) {
            return;
        }
        CfnDeletes.safeDelete(type, id, () -> {
            if (APPLICATION.equals(type)) {
                codeDeployService.deleteApplication(region, id);
            } else if (GROUP.equals(type)) {
                String application = JsonNodes.asText(applications(resource).path(id), null);
                if (application == null) {
                    throw new IllegalStateException("Missing application identity for CodeDeploy group " + id);
                }
                codeDeployService.deleteDeploymentGroup(region, application, id);
            } else if (CONFIG.equals(type)) {
                codeDeployService.deleteDeploymentConfig(region, id);
            } else {
                throw new IllegalArgumentException("Unsupported CodeDeploy resource type " + type);
            }
        }, "ApplicationDoesNotExistException", "DeploymentGroupDoesNotExistException",
                "DeploymentConfigDoesNotExistException");
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
        String snapshot = attempted.getAttributes().get(CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot != null && attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            previous.getAttributes().put(CfnRollback.CODEDEPLOY_UPDATE_SNAPSHOT_ATTR, snapshot);
        }
        ObjectNode saved = applications(previous);
        saved.setAll(applications(attempted));
        if (!saved.isEmpty()) {
            previous.getAttributes().put(CfnRollback.CODEDEPLOY_GROUP_APPLICATIONS_ATTR, saved.toString());
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }


    private static final int APPLICATION_NAME_MAX_LENGTH = 100;

    static final String SNAPSHOT_ATTR = "__FlociCodeDeployApplicationUpdateSnapshot";

    static final String TAG_KEYS_ATTR = "__FlociCodeDeployTagKeys";

    private void updateTagsInPlace(StackResource r, ProvisionContext ctx, String name, Map<String, String> desired) {
        String arn = codeDeployService.applicationArn(ctx.region(), name);
        Map<String, String> current = new HashMap<>();
        codeDeployService.listTagsForResource(arn).forEach(t -> current.put(t.get("Key"), t.get("Value")));
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", name);
        snapshot.put("region", ctx.region());
        Ec2Tags.snapshotOwned(snapshot, owned, desired, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreTags(snapshot),
                () -> reconcileTags(arn, MovedTags.dropped(owned, desired), ctx.givenTags(r, desired)));
    }

    private boolean applicationExists(String region, String name) {
        try {
            codeDeployService.getApplication(region, name);
            return true;
        } catch (AwsException e) {
            if ("ApplicationDoesNotExistException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /** Puts back the tags {@code snapshot} has. Fails for an application that was deleted since, and tags nothing. */
    private void restoreTags(JsonNode snapshot) {
        String region = JsonNodes.asText(snapshot.path("region"));
        String name = JsonNodes.asText(snapshot.path("name"));
        codeDeployService.getApplication(region, name);
        reconcileTags(codeDeployService.applicationArn(region, name), Ec2Tags.touchedKeys(snapshot),
                CfnRollback.snapshotTags(snapshot));
    }

    private void reconcileTags(String arn, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> codeDeployService.untagResource(arn, dropped),
                added -> codeDeployService.tagResource(arn, toTagList(added)));
    }

    private static List<Map<String, String>> toTagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(e -> Map.of("Key", e.getKey(), "Value", e.getValue())).toList();
    }
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("CodeDeploy application", physicalId,
                () -> codeDeployService.deleteApplication(region, physicalId), "ApplicationDoesNotExistException");
    }
}
