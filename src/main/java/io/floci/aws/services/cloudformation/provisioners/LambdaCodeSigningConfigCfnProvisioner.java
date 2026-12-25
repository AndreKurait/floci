package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaCodeSigningConfigService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.CodeSigningConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::Lambda::CodeSigningConfig}. {@code Ref} is the config's ARN. Every property
 * updates in place, and an update applies the template's whole state, so a dropped description,
 * policy or tag returns to its default. A rolled-back update puts the prior settings and tags back.
 * Deleting a config a function still uses is refused, as Lambda's DeleteCodeSigningConfig refuses it.
 */
@ApplicationScoped
public class LambdaCodeSigningConfigCfnProvisioner implements CfnResourceProvisioner {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The tags an in-place update started from, kept apart from the config snapshot: tags live in their own store. */
    private static final String PRIOR_TAGS_ATTR = "__FlociCodeSigningConfigPriorTags";

    private final LambdaCodeSigningConfigService configs;
    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;

    @Inject
    public LambdaCodeSigningConfigCfnProvisioner(LambdaCodeSigningConfigService configs, LambdaService lambdaService,
                                                 RegionResolver regionResolver) {
        this.configs = configs;
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Lambda::CodeSigningConfig");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CfnRollback.CODE_SIGNING_CONFIG_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(PRIOR_TAGS_ATTR);
        JsonNode properties = props == null ? MAPPER.missingNode() : props;
        Map<String, String> tags = ctx.resolveTags(properties, "Tags");
        String description = Objects.requireNonNullElse(ctx.resolveOptional(properties, "Description"), "");
        CodeSigningConfig.AllowedPublishers publishers = new CodeSigningConfig.AllowedPublishers();
        publishers.setSigningProfileVersionArns(ctx.resolveStringList(
                ctx.engine().resolveNode(properties.path("AllowedPublishers")), "SigningProfileVersionArns"));
        CodeSigningConfig.CodeSigningPolicies policies = new CodeSigningConfig.CodeSigningPolicies();
        policies.setUntrustedArtifactOnDeployment(Objects.requireNonNullElse(ctx.resolveOptional(
                ctx.engine().resolveNode(properties.path("CodeSigningPolicies")), "UntrustedArtifactOnDeployment"),
                "Warn"));

        // A dispatcher stub from before this provisioner existed is not an ARN and names no config.
        String prior = ctx.priorPhysicalId();
        boolean updating = ctx.isUpdate() && AwsArnUtils.isArn(prior);
        if (!updating) {
            ctx.requireCreate(r, props);
        }
        CodeSigningConfig config = updating
                ? configs.withConfigLock(prior, () -> {
                    r.getAttributes().put(CfnRollback.CODE_SIGNING_CONFIG_UPDATE_SNAPSHOT_ATTR,
                            MAPPER.valueToTree(configs.get(ctx.region(), prior)).toString());
                    r.getAttributes().put(PRIOR_TAGS_ATTR,
                            MAPPER.valueToTree(listTags(prior)).toString());
                    CodeSigningConfig updated = ctx.changesTagsAlone(r) ? configs.get(ctx.region(), prior)
                            : configs.update(ctx.region(), prior, description, publishers, policies);
                    if (!ctx.leavesTags(r)) {
                        reconcileTags(prior, tags);
                    }
                    return updated;
                })
                : configs.create(ctx.region(), ctx.accountId(), description, publishers, policies, tags);
        r.setPhysicalId(config.getCodeSigningConfigArn());
        r.getAttributes().put("CodeSigningConfigArn", config.getCodeSigningConfigArn());
        r.getAttributes().put("CodeSigningConfigId", config.getCodeSigningConfigId());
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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    /** A stub migration deletes the config it created; an in-place update puts the prior settings back. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CODE_SIGNING_CONFIG_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        CodeSigningConfig prior = MAPPER.convertValue(snapshot, CodeSigningConfig.class);
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        configs.withConfigLock(arn, () -> configs.update(region, arn, prior.getDescription(),
                prior.getAllowedPublishers(), prior.getCodeSigningPolicies()));
        JsonNode priorTags = CfnRollback.updateSnapshot(resource, PRIOR_TAGS_ATTR);
        if (priorTags != null) {
            Map<String, String> restored = new LinkedHashMap<>();
            priorTags.properties().forEach(entry -> restored.put(entry.getKey(), entry.getValue().asString()));
            reconcileTags(arn, restored);
        }
        resource.getAttributes().remove(CfnRollback.CODE_SIGNING_CONFIG_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(PRIOR_TAGS_ATTR);
        return true;
    }

    private Map<String, String> listTags(String arn) {
        return configs.listTags(AwsArnUtils.parse(arn).accountId(), arn);
    }

    /**
     * Drives the config's tags to {@code desired}, which is what CloudFormation does on update: a key
     * the template drops is untagged, and a template with no {@code Tags} leaves the config untagged.
     */
    private void reconcileTags(String arn, Map<String, String> desired) {
        String accountId = AwsArnUtils.parse(arn).accountId();
        List<String> stale = ProvisionContext.staleTagKeys(configs.listTags(accountId, arn), desired);
        if (!stale.isEmpty()) {
            configs.untagResource(accountId, arn, stale);
        }
        if (!desired.isEmpty()) {
            configs.tagResource(accountId, arn, desired);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!AwsArnUtils.isArn(physicalId)) {
            return;
        }
        String accountId = regionResolver.getAccountId();
        CfnDeletes.safeDelete("Lambda code signing config", physicalId,
                () -> lambdaService.deleteCodeSigningConfig(region, accountId, physicalId),
                "ResourceNotFoundException");
    }
}
