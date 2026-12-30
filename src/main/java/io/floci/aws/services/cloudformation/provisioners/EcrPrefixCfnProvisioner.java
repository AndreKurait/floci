package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions what a private registry holds for one repository prefix: {@code AWS::ECR::PullThroughCacheRule} and
 * {@code AWS::ECR::RepositoryCreationTemplate}, whose {@code Ref} is that prefix. Each makes the request of ECR's API
 * its properties stand for, which is checked as one made directly. Another prefix makes another rule or template.
 */
@ApplicationScoped
public class EcrPrefixCfnProvisioner implements CfnSnapshotUndo {

    static final String SNAPSHOT_ATTR = "__FlociEcrTemplateUpdateSnapshot";
    private static final String CACHE_RULE = "AWS::ECR::PullThroughCacheRule";
    private static final String TEMPLATE = "AWS::ECR::RepositoryCreationTemplate";
    private static final int CACHE_RULE_PREFIX_MAX_LENGTH = 30;
    private static final List<String> RULE_PROPERTIES = List.of("EcrRepositoryPrefix", "UpstreamRegistryUrl",
            "UpstreamRegistry", "UpstreamRepositoryPrefix", "CredentialArn", "CustomRoleArn");
    private static final List<String> TEMPLATE_PROPERTIES = List.of("Prefix", "AppliedFor", "Description",
            "EncryptionConfiguration", "ImageTagMutability", "RepositoryPolicy", "LifecyclePolicy", "CustomRoleArn");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** What an update of a template sends for a member to leave it as a create without the member does. */
    private static final ObjectNode TEMPLATE_DEFAULTS = (ObjectNode) MAPPER.readTree("""
            {"description": "", "encryptionConfiguration": {"encryptionType": "AES256"}, "resourceTags": [],
             "imageTagMutability": "MUTABLE", "repositoryPolicy": "", "lifecyclePolicy": "", "customRoleArn": ""}""");

    private final EcrJsonHandler ecr;
    private final EcrService service;

    @Inject
    public EcrPrefixCfnProvisioner(EcrJsonHandler ecr, EcrService service) {
        this.ecr = ecr;
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CACHE_RULE, TEMPLATE);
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
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
        switch (r.getResourceType()) {
            case CACHE_RULE -> cacheRule(r, props, ctx);
            case TEMPLATE -> creationTemplate(r, props, ctx);
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
    }

    /** A rule has no property that changes in place, so one that changes needs another prefix. */
    private void cacheRule(StackResource r, JsonNode props, ProvisionContext ctx) {
        ObjectNode request = members(CACHE_RULE, CfnPropertyTypes.readValidated(CACHE_RULE, props, ctx.engine()),
                RULE_PROPERTIES);
        String prefix = CfnRollback.snapshotText(request, "ecrRepositoryPrefix");
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes(CACHE_RULE, props, prefix, r.getLogicalId(), CACHE_RULE_PREFIX_MAX_LENGTH,
                true, UnaryOperator.identity(), stub);
        if (!ctx.isUpdate() || stub || change.replaces()) {
            create(r, prefix, "CreatePullThroughCacheRule", "PullThroughCacheRuleAlreadyExistsException", request, ctx);
        }
    }

    /** A property the template drops goes back to its default. */
    private void creationTemplate(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode given = CfnPropertyTypes.readValidated(TEMPLATE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TEMPLATE).readOnly());
        ObjectNode request = members(TEMPLATE, given, TEMPLATE_PROPERTIES);
        if (given.has("ResourceTags")) {
            request.set("resourceTags", given.get("ResourceTags"));
        }
        if (given.has("ImageTagMutabilityExclusionFilters")) {
            ArrayNode filters = request.putArray("imageTagMutabilityExclusionFilters");
            given.get("ImageTagMutabilityExclusionFilters").forEach(filter -> filters.addObject()
                    .put("filterType", filter.get("ImageTagMutabilityExclusionFilterType").stringValue())
                    .put("filter", filter.get("ImageTagMutabilityExclusionFilterValue").stringValue()));
        }
        String prefix = request.get("prefix").stringValue();
        String region = ctx.region();
        JsonNode answer;
        if (prefix.equals(ctx.priorPhysicalId())) {
            for (String property : ctx.changes(TEMPLATE, props).dropped()) {
                String member = ApiShapeConverter.lowerFirst(property);
                if (TEMPLATE_DEFAULTS.has(member)) {
                    request.set(member, TEMPLATE_DEFAULTS.get(member));
                }
            }
            r.getAttributes().put(SNAPSHOT_ATTR, MAPPER.createObjectNode().put("region", region)
                    .set("request", held(prefix, region)).toString());
            answer = call("UpdateRepositoryCreationTemplate", request, region);
        } else {
            answer = create(r, prefix, "CreateRepositoryCreationTemplate", "TemplateAlreadyExistsException", request,
                    ctx);
        }
        JsonNode template = answer.path("repositoryCreationTemplate");
        r.getAttributes().put("CreatedAt", time(template.path("createdAt")));
        r.getAttributes().put("UpdatedAt", time(template.path("updatedAt")));
    }

    /** Those of {@code properties} that are {@code given}, as the members of the API's request. */
    private static ObjectNode members(String type, JsonNode given, List<String> properties) {
        ObjectNode members = (ObjectNode) CfnPropertyTypes.withApiNames(type, given);
        return members.retain(properties.stream().map(ApiShapeConverter::lowerFirst).toList());
    }

    private JsonNode create(StackResource r, String prefix, String action, String takenCode, ObjectNode request,
                            ProvisionContext ctx) {
        try {
            JsonNode answer = call(action, request, ctx.region());
            r.setPhysicalId(prefix);
            return answer;
        } catch (AwsException refused) {
            throw takenCode.equals(refused.getErrorCode())
                    ? CfnExceptions.alreadyExists(r.getResourceType(), prefix) : refused;
        }
    }

    /** The template of {@code prefix} as the request of the update that gives it what it has now. */
    private ObjectNode held(String prefix, String region) {
        ObjectNode named = MAPPER.createObjectNode();
        named.putArray("prefixes").add(prefix);
        JsonNode templates = call("DescribeRepositoryCreationTemplates", named, region)
                .path("repositoryCreationTemplates");
        if (templates.isEmpty()) {
            throw CfnExceptions.notFound(TEMPLATE, prefix);
        }
        ObjectNode request = TEMPLATE_DEFAULTS.deepCopy();
        request.setAll((ObjectNode) templates.get(0));
        return request.without(List.of("createdAt", "updatedAt"));
    }

    /** CloudFormation writes these times in milliseconds. */
    private static String time(JsonNode epochSeconds) {
        return new DateTimeFormatterBuilder().appendInstant(3).toFormatter()
                .format(Instant.ofEpochSecond(epochSeconds.longValue()));
    }

    private JsonNode call(String action, ObjectNode request, String region) {
        return (JsonNode) ecr.handle(action, request, region).getEntity();
    }

    /** A stack from before these types had a provisioner holds a stub, which made nothing. */
    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        if (TEMPLATE.equals(resourceType)) {
            CfnDeletes.safeDelete("ECR repository creation template", physicalId,
                    () -> call("DeleteRepositoryCreationTemplate", request.put("prefix", physicalId), region),
                    "TemplateNotFoundException");
        } else {
            CfnDeletes.safeDelete("ECR pull through cache rule", physicalId,
                    () -> call("DeletePullThroughCacheRule", request.put("ecrRepositoryPrefix", physicalId), region),
                    "PullThroughCacheRuleNotFoundException");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        call("UpdateRepositoryCreationTemplate", (ObjectNode) snapshot.path("request"),
                CfnRollback.snapshotText(snapshot, "region"));
    }
}
