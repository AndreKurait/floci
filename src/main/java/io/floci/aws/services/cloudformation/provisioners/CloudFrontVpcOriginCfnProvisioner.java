package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.CloudFrontVpcOriginService;
import io.floci.aws.services.cloudfront.model.VpcOrigin;
import io.floci.aws.services.cloudfront.model.VpcOriginEndpointConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions the VPC origins of CloudFront. {@code Ref} is the ID, which an origin of a distribution names. */
@ApplicationScoped
public class CloudFrontVpcOriginCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::CloudFront::VpcOrigin";

    private final CloudFrontVpcOriginService vpcOrigins;
    private final CloudFrontService cloudFront;

    @Inject
    public CloudFrontVpcOriginCfnProvisioner(CloudFrontVpcOriginService vpcOrigins, CloudFrontService cloudFront) {
        this.vpcOrigins = vpcOrigins;
        this.cloudFront = cloudFront;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub;
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        VpcOriginEndpointConfig endpoint = endpoint(structure(values(r, props, ctx), "VpcOriginEndpointConfig"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            create(TYPE, endpoint.name(), "EntityAlreadyExists",
                    () -> r.setPhysicalId(vpcOrigins.create(endpoint, tags).id()));
        } else {
            change(r, cloudFront.getVpcOrigin(r.getPhysicalId()).arn(), tags, ctx,
                    () -> write(r.getPhysicalId(), endpoint));
        }
        VpcOrigin origin = cloudFront.getVpcOrigin(r.getPhysicalId());
        r.getAttributes().put("Id", origin.id());
        r.getAttributes().put("Arn", origin.arn());
        r.getAttributes().put("AccountId", origin.accountId());
        r.getAttributes().put("Status", origin.status());
        r.getAttributes().put("CreatedTime", origin.createdTime().toString());
        r.getAttributes().put("LastModifiedTime", origin.lastModifiedTime().toString());
        settle(r, tags, digest);
    }

    /** The configuration of the template, with what the type's schema gives a property left out. */
    private static VpcOriginEndpointConfig endpoint(JsonNode config) {
        List<String> protocols = texts(config, "OriginSSLProtocols");
        return new VpcOriginEndpointConfig(text(config, "Name"), text(config, "Arn"),
                Objects.requireNonNullElse(number(config, "HTTPPort"), 80),
                Objects.requireNonNullElse(number(config, "HTTPSPort"), 443),
                JsonNodes.asText(config.path("OriginProtocolPolicy"), "match-viewer"),
                protocols == null ? List.of("TLSv1", "SSLv3") : protocols,
                JsonNodes.asText(config.path("IpAddressType"), "ipv4"));
    }

    /** Leaves an origin alone that is as it should be: one that a distribution has cannot be updated. */
    private void write(String id, VpcOriginEndpointConfig endpoint) {
        VpcOrigin origin = cloudFront.getVpcOrigin(id);
        if (!endpoint.equals(origin.endpointConfig())) {
            vpcOrigins.update(id, origin.etag(), endpoint);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> vpcOrigins.delete(physicalId, cloudFront.getVpcOrigin(physicalId).etag()), "EntityNotFound");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return cloudFront.getVpcOrigin(physicalId).endpointConfig();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        write(physicalId, MAPPER.convertValue(held, VpcOriginEndpointConfig.class));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return cloudFront.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        cloudFront.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        cloudFront.untagResource(arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
