package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudfront.CloudFrontResourceType;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.FieldLevelEncryptionConfigCodec;
import io.floci.aws.services.cloudfront.model.CloudFrontOriginAccessIdentity;
import io.floci.aws.services.cloudfront.model.ContinuousDeploymentPolicy;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionConfig;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions what a CloudFront distribution names by its ID: origin access identities, continuous deployment policies,
 * and the configurations and profiles of field-level encryption. {@code Ref} is the ID of the first two, and the ARN
 * of the last two, the primary identifier of their schemas.
 */
@ApplicationScoped
public class CloudFrontConfigurationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String IDENTITY = "AWS::CloudFront::CloudFrontOriginAccessIdentity";
    private static final String DEPLOYMENT = "AWS::CloudFront::ContinuousDeploymentPolicy";
    private static final String ENCRYPTION = "AWS::CloudFront::FieldLevelEncryptionConfig";
    private static final String PROFILE = "AWS::CloudFront::FieldLevelEncryptionProfile";

    /** The name of each item in the API's lists of field-level encryption, by the list's. */
    private static final Map<String, String> ITEMS = Map.of("QueryArgProfiles", "QueryArgProfile",
            "ContentTypeProfiles", "ContentTypeProfile", "EncryptionEntities", "EncryptionEntity",
            "FieldPatterns", "FieldPattern");

    private final CloudFrontService cloudFront;

    @Inject
    public CloudFrontConfigurationCfnProvisioner(CloudFrontService cloudFront) {
        this.cloudFront = cloudFront;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(IDENTITY, DEPLOYMENT, ENCRYPTION, PROFILE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case IDENTITY -> identity(r, values, creates, ctx);
            case DEPLOYMENT -> deployment(r, values, creates, ctx);
            case ENCRYPTION -> encryption(r, values, creates, ctx);
            case PROFILE -> profile(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void identity(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        CloudFrontOriginAccessIdentity identity = new CloudFrontOriginAccessIdentity();
        identity.setComment(text(structure(values, "CloudFrontOriginAccessIdentityConfig"), "Comment"));
        if (creates) {
            identity.setCallerReference(UUID.randomUUID().toString());
            r.setPhysicalId(cloudFront.createCloudFrontOriginAccessIdentity(identity).getId());
        } else {
            CloudFrontOriginAccessIdentity held = cloudFront.getCloudFrontOriginAccessIdentity(r.getPhysicalId());
            identity.setCallerReference(held.getCallerReference());
            change(r, null, Map.of(), ctx, () -> write(identity, r.getPhysicalId()));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("S3CanonicalUserId", cloudFront.getCloudFrontOriginAccessIdentity(r.getPhysicalId())
                .getS3CanonicalUserId());
    }

    private void deployment(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        ObjectNode config = structure(values, "ContinuousDeploymentPolicyConfig");
        ContinuousDeploymentPolicy policy = new ContinuousDeploymentPolicy();
        policy.setEnabled(flag(config, "Enabled"));
        policy.setStagingDistributionDnsNames(texts(config, "StagingDistributionDnsNames"));
        ObjectNode traffic = config.hasNonNull("TrafficConfig") ? structure(config, "TrafficConfig")
                : take(config, "Type", "SingleHeaderPolicyConfig", "SingleWeightPolicyConfig");
        rename(traffic, "SingleHeaderPolicyConfig", "SingleHeaderConfig");
        rename(traffic, "SingleWeightPolicyConfig", "SingleWeightConfig");
        if (!traffic.isEmpty()) {
            policy.setTrafficConfig(MAPPER.convertValue(traffic, new TypeReference<Map<String, Object>>() { }));
        }
        if (creates) {
            r.setPhysicalId(cloudFront.createContinuousDeploymentPolicy(policy).getId());
        } else {
            change(r, null, Map.of(), ctx, () -> write(policy, r.getPhysicalId()));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("LastModifiedTime", cloudFront.getContinuousDeploymentPolicy(r.getPhysicalId())
                .getLastModifiedTime().toString());
    }

    private void encryption(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        FieldLevelEncryptionConfig config = FieldLevelEncryptionConfigCodec.parse(xml("FieldLevelEncryptionConfig",
                take(values, "CallerReference", "Comment", "ContentTypeProfileConfig", "QueryArgProfileConfig")));
        if (creates) {
            r.setPhysicalId(cloudFront.arn(CloudFrontResourceType.FIELD_LEVEL_ENCRYPTION_CONFIG.prefix()
                    + cloudFront.createFieldLevelEncryptionConfig(config).getId()));
        } else {
            change(r, null, Map.of(), ctx, () -> write(config, id(r.getPhysicalId())));
        }
        Instant modified = cloudFront.getFieldLevelEncryptionConfig(id(r.getPhysicalId())).getLastModifiedTime();
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("Id", id(r.getPhysicalId()));
        r.getAttributes().put("LastModifiedTime", modified.toString());
    }

    private void profile(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        FieldLevelEncryptionProfile profile = FieldLevelEncryptionConfigCodec.parseProfile(xml(
                "FieldLevelEncryptionProfileConfig", structure(values, "FieldLevelEncryptionProfileConfig")));
        if (creates) {
            r.setPhysicalId(cloudFront.arn(CloudFrontResourceType.FIELD_LEVEL_ENCRYPTION_PROFILE.prefix()
                    + cloudFront.createFieldLevelEncryptionProfile(profile).getId()));
        } else {
            change(r, null, Map.of(), ctx, () -> write(profile, id(r.getPhysicalId())));
        }
        Instant modified = cloudFront.getFieldLevelEncryptionProfile(id(r.getPhysicalId())).getLastModifiedTime();
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("Id", id(r.getPhysicalId()));
        r.getAttributes().put("LastModifiedTime", modified.toString());
    }

    private static String id(String arn) {
        return AwsArnUtils.afterLastSlash(arn);
    }

    /** The document of the API's request, so that a template is held to what a direct request is. */
    private static String xml(String root, JsonNode config) {
        XmlBuilder xml = new XmlBuilder();
        element(xml, root, config);
        return xml.build();
    }

    private static void element(XmlBuilder xml, String name, JsonNode value) {
        if (value.isObject()) {
            xml.start(name);
            value.properties().forEach(member -> element(xml, member.getKey(), member.getValue()));
            xml.end(name);
        } else if (value.isArray()) {
            xml.start(name).elem("Quantity", value.size()).start("Items");
            value.forEach(item -> element(xml, ITEMS.get(name), item));
            xml.end("Items").end(name);
        } else {
            xml.elem(name, JsonNodes.asText(value));
        }
    }

    private void write(CloudFrontOriginAccessIdentity identity, String id) {
        cloudFront.updateCloudFrontOriginAccessIdentity(id,
                cloudFront.getCloudFrontOriginAccessIdentity(id).getEtag(), identity);
    }

    private void write(ContinuousDeploymentPolicy policy, String id) {
        cloudFront.updateContinuousDeploymentPolicy(id, cloudFront.getContinuousDeploymentPolicy(id).getEtag(), policy);
    }

    private void write(FieldLevelEncryptionConfig config, String id) {
        cloudFront.updateFieldLevelEncryptionConfig(id, cloudFront.getFieldLevelEncryptionConfig(id).getEtag(), config);
    }

    private void write(FieldLevelEncryptionProfile profile, String id) {
        cloudFront.updateFieldLevelEncryptionProfile(id, cloudFront.getFieldLevelEncryptionProfile(id).getEtag(),
                profile);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String id = id(physicalId);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case IDENTITY -> cloudFront.deleteCloudFrontOriginAccessIdentity(id,
                        cloudFront.getCloudFrontOriginAccessIdentity(id).getEtag());
                case DEPLOYMENT -> cloudFront.deleteContinuousDeploymentPolicy(id,
                        cloudFront.getContinuousDeploymentPolicy(id).getEtag());
                case ENCRYPTION -> cloudFront.deleteFieldLevelEncryptionConfig(id,
                        cloudFront.getFieldLevelEncryptionConfig(id).getEtag());
                default -> cloudFront.deleteFieldLevelEncryptionProfile(id,
                        cloudFront.getFieldLevelEncryptionProfile(id).getEtag());
            }
        }, "NoSuchCloudFrontOriginAccessIdentity", "NoSuchContinuousDeploymentPolicy",
                "NoSuchFieldLevelEncryptionConfig", "NoSuchFieldLevelEncryptionProfile");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        String id = id(physicalId);
        return switch (resourceType) {
            case IDENTITY -> cloudFront.getCloudFrontOriginAccessIdentity(id);
            case DEPLOYMENT -> cloudFront.getContinuousDeploymentPolicy(id);
            case ENCRYPTION -> cloudFront.getFieldLevelEncryptionConfig(id);
            default -> cloudFront.getFieldLevelEncryptionProfile(id);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        String id = id(physicalId);
        switch (resourceType) {
            case IDENTITY -> write(MAPPER.convertValue(held, CloudFrontOriginAccessIdentity.class), id);
            case DEPLOYMENT -> write(MAPPER.convertValue(held, ContinuousDeploymentPolicy.class), id);
            case ENCRYPTION -> write(MAPPER.convertValue(held, FieldLevelEncryptionConfig.class), id);
            default -> write(MAPPER.convertValue(held, FieldLevelEncryptionProfile.class), id);
        }
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("These types have no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("These types have no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
