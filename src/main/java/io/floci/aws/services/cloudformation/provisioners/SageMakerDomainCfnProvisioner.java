package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sagemaker.SageMakerDomainService;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** SageMaker Studio's domains, by their ID, and the user profiles in them, {@code <profile name>|<domain ID>}. */
@ApplicationScoped
public class SageMakerDomainCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String DOMAIN = "AWS::SageMaker::Domain";
    private static final String PROFILE = "AWS::SageMaker::UserProfile";
    private static final char SEPARATOR = '|';

    private final SageMakerDomainService studio;
    private final SageMakerKeyAccess keys;
    private final CfnOperationCaller operationCaller;

    @Inject
    public SageMakerDomainCfnProvisioner(SageMakerDomainService studio, SageMakerKeyAccess keys,
                                         CfnOperationCaller operationCaller) {
        this.studio = studio;
        this.keys = keys;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DOMAIN, PROFILE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case DOMAIN -> domain(r, values, tags, creates, ctx);
            case PROFILE -> profile(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void domain(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "DefaultUserSettings", "DefaultSpaceSettings", "VpcId", "SubnetIds",
                "AppNetworkAccessType", "AppSecurityGroupManagement", "HomeEfsFileSystemCreation", "TagPropagation");
        if (creates) {
            request.setAll(take(values, "DomainName", "AuthMode", "KmsKeyId", "DomainSettings"));
            request.set("Tags", list(tags));
            create(DOMAIN, text(values, "DomainName"), "ResourceInUse",
                    () -> r.setPhysicalId(text(studio.createDomain(request, region,
                            keys.by(operationCaller.caller(region), "CreateDomain")), "DomainId")));
        } else {
            ObjectNode settings = structure(values, "DomainSettings");
            rename(settings, "RStudioServerProDomainSettings", "RStudioServerProDomainSettingsForUpdate");
            request.put("DomainId", r.getPhysicalId()).set("DomainSettingsForUpdate", settings);
            change(r, domainArn(r, region), tags, ctx, () -> studio.updateDomain(request, region));
        }
        r.getAttributes().put("DomainArn", domainArn(r, region));
        r.getAttributes().put("DomainId", r.getPhysicalId());
    }

    private String domainArn(StackResource r, String region) {
        return text(studio.describeDomain(request(DOMAIN, r.getPhysicalId()), region), "DomainArn");
    }

    private void profile(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "DomainId", "UserProfileName", "UserSettings");
        if (creates) {
            request.setAll(take(values, "SingleSignOnUserIdentifier", "SingleSignOnUserValue"));
            request.set("Tags", list(tags));
            String id = text(values, "UserProfileName") + SEPARATOR + text(values, "DomainId");
            create(PROFILE, id, "ResourceInUse", () -> studio.createUserProfile(request, region));
            r.setPhysicalId(id);
        } else {
            change(r, profileArn(r, region), tags, ctx, () -> studio.updateUserProfile(request, region));
        }
        r.getAttributes().put("UserProfileArn", profileArn(r, region));
    }

    private String profileArn(StackResource r, String region) {
        return text(studio.describeUserProfile(request(PROFILE, r.getPhysicalId()), region), "UserProfileArn");
    }

    /** The request that names what {@code physicalId} is the ID of. */
    private static ObjectNode request(String resourceType, String physicalId) {
        ObjectNode request = MAPPER.createObjectNode();
        if (DOMAIN.equals(resourceType)) {
            return request.put("DomainId", physicalId);
        }
        int separator = physicalId.indexOf(SEPARATOR);
        return request.put("UserProfileName", physicalId.substring(0, separator))
                .put("DomainId", physicalId.substring(separator + 1));
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode named = request(resourceType, physicalId);
        return DOMAIN.equals(resourceType) ? studio.storedDomain(named, region) : studio.storedProfile(named, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (DOMAIN.equals(resourceType)) {
            studio.restoreDomain(held, region);
        } else {
            studio.restoreProfile(held, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return studio.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("Tags", list(tags));
        studio.addTags(request, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("TagKeys", MAPPER.valueToTree(keys));
        studio.deleteTags(request, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            ObjectNode named = request(resourceType, physicalId);
            if (DOMAIN.equals(resourceType)) {
                studio.deleteDomain(named, region);
            } else {
                studio.deleteUserProfile(named, region);
            }
        }, "ResourceNotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
