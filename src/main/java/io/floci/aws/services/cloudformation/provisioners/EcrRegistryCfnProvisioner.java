package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Provisions what an ECR registry holds besides its repositories: {@code AWS::ECR::ReplicationConfiguration},
 * {@code AWS::ECR::RegistryScanningConfiguration}, {@code AWS::ECR::RepositoryCreationTemplate},
 * {@code AWS::ECR::PullThroughCacheRule} and {@code AWS::ECR::PullTimeUpdateExclusion}. Each makes the request of ECR's
 * API its properties stand for, which is checked as one made directly.
 */
@ApplicationScoped
public class EcrRegistryCfnProvisioner implements CfnSnapshotUndo {

    private static final String REPLICATION = "AWS::ECR::ReplicationConfiguration";
    private static final String SCANNING = "AWS::ECR::RegistryScanningConfiguration";
    private static final String TEMPLATE = "AWS::ECR::RepositoryCreationTemplate";
    private static final String CACHE_RULE = "AWS::ECR::PullThroughCacheRule";
    private static final String EXCLUSION = "AWS::ECR::PullTimeUpdateExclusion";
    private static final String SNAPSHOT_ATTR = CfnRollback.ECR_REGISTRY_UPDATE_SNAPSHOT_ATTR;
    private static final String CREATE_UNDO = CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR;
    private static final int CACHE_RULE_PREFIX_MAX = 30;
    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(
            Map.of("Key", "Key", "Value", "Value", "ImageTagMutabilityExclusionFilterType", "filterType",
                    "ImageTagMutabilityExclusionFilterValue", "filter"), Set.of(), Set.of(), true);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** What an update of a template sends for a property to have it as a create without the property leaves it. */
    private static final JsonNode UNSET = MAPPER.readTree("""
            {"Description": "", "EncryptionConfiguration": {"encryptionType": "AES256"}, "ResourceTags": [],
             "ImageTagMutability": "MUTABLE", "RepositoryPolicy": "", "LifecyclePolicy": "", "CustomRoleArn": ""}""");

    private final EcrJsonHandler ecr;
    private final EcrService service;

    @Inject
    public EcrRegistryCfnProvisioner(EcrJsonHandler ecr, EcrService service) {
        this.ecr = ecr;
        this.service = service;
    }

    @Override
    public boolean serviceDisabled() {
        return service.isDisabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.ecr.enabled";
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REPLICATION, SCANNING, TEMPLATE, CACHE_RULE, EXCLUSION);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return switch (resourceType) {
            case TEMPLATE -> properties.identifying(id ->
                    !service.describeRepositoryCreationTemplates(id, null, null, region).items().isEmpty());
            case CACHE_RULE -> properties.identifying(id ->
                    !service.describePullThroughCacheRules(null, id, null, null, region).items().isEmpty());
            case EXCLUSION -> properties.identifying(id ->
                    service.pullTimeUpdateExclusionExists(id.getFirst(), region));
            default -> Optional.empty();
        };
    }

    /** A create sets the registry's one scanning configuration, but fails where there are replication rules already. */
    @Override
    public boolean writesOverExisting(String resourceType) {
        return SCANNING.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        r.getAttributes().remove(CREATE_UNDO);
        switch (r.getResourceType()) {
            case REPLICATION -> {
                put(r, props, ctx, () -> modeled(r, ctx, props, "ReplicationConfiguration"));
                publishRegistry(r, ctx);
            }
            case SCANNING -> {
                put(r, props, ctx, () -> modeled(r, ctx, props, "ScanType", "Rules"));
                publishRegistry(r, ctx);
            }
            case TEMPLATE -> {
                ObjectNode request = request(ctx, props, "Prefix", "AppliedFor", "CustomRoleArn", "Description",
                        "EncryptionConfiguration", "ImageTagMutability", "ImageTagMutabilityExclusionFilters",
                        "LifecyclePolicy", "RepositoryPolicy", "ResourceTags");
                JsonNode answer = put(r, props, ctx, () -> request);
                if (answer != null) {
                    JsonNode template = answer.path("repositoryCreationTemplate");
                    r.setPhysicalId(CfnRollback.snapshotText(request, "prefix"));
                    r.getAttributes().put("CreatedAt", time(template.path("createdAt")));
                    r.getAttributes().put("UpdatedAt", time(template.path("updatedAt")));
                }
            }
            case CACHE_RULE -> createCacheRule(r, props, ctx, request(ctx, props, "EcrRepositoryPrefix",
                    "UpstreamRegistryUrl", "UpstreamRegistry", "UpstreamRepositoryPrefix", "CredentialArn",
                    "CustomRoleArn"));
            case EXCLUSION -> exclude(r, props, ctx);
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
    }

    /** ECR's answer, or null when an update has nothing to change. */
    private JsonNode put(StackResource r, JsonNode props, ProvisionContext ctx, Supplier<ObjectNode> wanted) {
        String type = r.getResourceType();
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        boolean update = ctx.isUpdate() && !ctx.changes(type, props).requiresReplacement() && !stub;
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return null;
        }
        ObjectNode request = wanted.get();
        String region = ctx.region();
        if (REPLICATION.equals(type) && !stub && !ctx.takesFormerValues()) {
            requireRules(update, ctx);
        }
        if (!update && TEMPLATE.equals(type)) {
            JsonNode created = call("CreateRepositoryCreationTemplate", request, region);
            SettledValues.record(r, digest);
            return created;
        }
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("request", held(type, ctx.priorPhysicalId(), region));
        if (TEMPLATE.equals(type)) {
            UNSET.properties().stream().filter(property -> ctx.previouslyDeclared(property.getKey()))
                    .forEach(property -> request.putIfAbsent(ApiShapeConverter.lowerFirst(property.getKey()),
                            property.getValue()));
            if (ctx.leaves(type, props, "RepositoryPolicy")) {
                // It takes an action of its own, and the template keeps what the request says nothing of.
                request.remove("repositoryPolicy");
            }
        }
        JsonNode answer = call(update(type), request, region);
        r.getAttributes().put(ctx.isUpdate() ? SNAPSHOT_ATTR : CREATE_UNDO, snapshot.toString());
        SettledValues.record(r, digest);
        return answer;
    }

    /**
     * As in AWS's handler, a create of replication rules fails where the registry has some, and an update where it has
     * none. A stub made none, so its first update takes what the registry has.
     */
    private void requireRules(boolean update, ProvisionContext ctx) {
        if (update == held(REPLICATION, null, ctx.region()).path("replicationConfiguration").path("rules").isEmpty()) {
            throw update ? CfnExceptions.notFound(REPLICATION, ctx.accountId())
                    : CfnExceptions.alreadyExists(REPLICATION, ctx.accountId());
        }
    }

    private static void publishRegistry(StackResource r, ProvisionContext ctx) {
        r.setPhysicalId(ctx.accountId());
        r.getAttributes().put("RegistryId", ctx.accountId());
    }

    private void createCacheRule(StackResource r, JsonNode props, ProvisionContext ctx, ObjectNode request) {
        String prefix = CfnRollback.snapshotText(request, "ecrRepositoryPrefix");
        if (prefix == null) {
            throw new AwsException("ValidationError", CACHE_RULE + " requires EcrRepositoryPrefix.", 400);
        }
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        ProvisionContext.NamedChange name = ctx.changes(CACHE_RULE, props, prefix, r.getLogicalId(),
                CACHE_RULE_PREFIX_MAX, true, UnaryOperator.identity(), stub);
        if (ctx.isUpdate() && !stub && !name.replaces()) {
            return;
        }
        call("CreatePullThroughCacheRule", request, ctx.region());
        r.setPhysicalId(prefix);
    }

    private void exclude(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(EXCLUSION, props).requiresReplacement()) {
            return;
        }
        ObjectNode request = modeled(r, ctx, props, "PrincipalArn");
        ctx.requireCreate(r, props);
        String principal = CfnRollback.snapshotText(request, "principalArn");
        InPlaceCfnLifecycle.create(EXCLUSION, principal, "ExclusionAlreadyExistsException",
                () -> call("RegisterPullTimeUpdateExclusion", request, ctx.region()));
        r.setPhysicalId(principal);
    }

    private static String update(String type) {
        return switch (type) {
            case REPLICATION -> "PutReplicationConfiguration";
            case SCANNING -> "PutRegistryScanningConfiguration";
            default -> "UpdateRepositoryCreationTemplate";
        };
    }

    /** The {@link #update} request that gives the registry what it has now. */
    private ObjectNode held(String type, String id, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        switch (type) {
            case REPLICATION -> request.set("replicationConfiguration",
                    call("DescribeRegistry", MAPPER.createObjectNode(), region).path("replicationConfiguration"));
            case SCANNING -> request.setAll((ObjectNode) call("GetRegistryScanningConfiguration",
                    MAPPER.createObjectNode(), region).path("scanningConfiguration"));
            default -> {
                ObjectNode named = MAPPER.createObjectNode();
                named.putArray("prefixes").add(id);
                UNSET.properties().forEach(property ->
                        request.set(ApiShapeConverter.lowerFirst(property.getKey()), property.getValue()));
                call("DescribeRepositoryCreationTemplates", named, region).path("repositoryCreationTemplates").path(0)
                        .properties().forEach(member -> request.set(member.getKey(), member.getValue()));
                request.remove("createdAt");
                request.remove("updatedAt");
            }
        }
        return request;
    }

    private JsonNode call(String action, ObjectNode request, String region) {
        return (JsonNode) ecr.handle(action, request, region).getEntity();
    }

    /**
     * The request of a type whose handler checks its properties against the schema first. What the registry had before
     * is given back as it was. RegistryId is read-only. A stack whose template set it before it was refused can still be
     * updated, and has the account's registry as before.
     */
    private static ObjectNode modeled(StackResource r, ProvisionContext ctx, JsonNode props, String... properties) {
        if (ctx.takesFormerValues()) {
            return request(ctx, props, properties);
        }
        JsonNode resolved = CfnPropertyTypes.readValidated(r.getResourceType(), props, ctx.engine());
        if (!ctx.previouslyDeclared("RegistryId")) {
            CfnExceptions.refuseReadOnly(resolved, List.of("RegistryId"));
        }
        ObjectNode request = (ObjectNode) CfnPropertyTypes.withApiNames(r.getResourceType(), resolved);
        request.remove("registryId");
        return request;
    }

    private static ObjectNode request(ProvisionContext ctx, JsonNode props, String... properties) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String property : properties) {
            JsonNode value = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get(property));
            if (value != null && !value.isNull()) {
                request.set(ApiShapeConverter.lowerFirst(property),
                        typed(null, ApiShapeConverter.convert(value, API_NAMES)));
            }
        }
        return request;
    }

    /** A template may write text as a number, an account ID for one, and the one flag of these requests as text. */
    private static JsonNode typed(String member, JsonNode value) {
        if (value.isObject()) {
            ObjectNode result = MAPPER.createObjectNode();
            value.properties().forEach(entry -> result.set(entry.getKey(), typed(entry.getKey(), entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = MAPPER.createArrayNode();
            value.forEach(item -> result.add(typed(member, item)));
            return result;
        }
        String text = JsonNodes.asText(value);
        return "enabled".equals(member) && ("true".equals(text) || "false".equals(text))
                ? MAPPER.getNodeFactory().booleanNode("true".equals(text)) : MAPPER.getNodeFactory().stringNode(text);
    }

    private static String time(JsonNode epochSeconds) {
        return Instant.ofEpochSecond(epochSeconds.asLong()).toString();
    }

    /** What the create of a registry's settings found is back again. A delete that is no rollback resets them. */
    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        JsonNode found = CfnRollback.updateSnapshot(resource, CREATE_UNDO);
        if (found == null) {
            return false;
        }
        restore(resource, found);
        resource.getAttributes().remove(CREATE_UNDO);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        switch (resourceType) {
            case REPLICATION -> {
                request.putObject("replicationConfiguration").putArray("rules");
                call(update(REPLICATION), request, region);
            }
            case SCANNING -> {
                request.put("scanType", "BASIC").putArray("rules");
                call(update(SCANNING), request, region);
            }
            case TEMPLATE -> CfnDeletes.safeDelete("repository creation template", physicalId,
                    () -> call("DeleteRepositoryCreationTemplate", request.put("prefix", physicalId), region),
                    "TemplateNotFoundException");
            case EXCLUSION -> CfnDeletes.safeDelete("pull time update exclusion", physicalId,
                    () -> call("DeregisterPullTimeUpdateExclusion", request.put("principalArn", physicalId), region),
                    "ExclusionNotFoundException");
            default -> CfnDeletes.safeDelete("pull through cache rule", physicalId,
                    () -> call("DeletePullThroughCacheRule", request.put("ecrRepositoryPrefix", physicalId), region),
                    "PullThroughCacheRuleNotFoundException");
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> before.set("request", held(
                resource.getResourceType(), resource.getPhysicalId(), CfnRollback.snapshotText(before, "region"))));
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        // The first update of a stub wrote over what the registry had, so nothing is deleted once that is back.
        boolean tookOver = resource.getAttributes().containsKey(SNAPSHOT_ATTR);
        restoreSnapshot(resource);
        ReplacementCleanup.rollback(resource, tookOver ? (type, id, region) -> { } : this::delete);
        return true;
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        call(update(resource.getResourceType()), (ObjectNode) snapshot.path("request"),
                CfnRollback.snapshotText(snapshot, "region"));
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }
}
