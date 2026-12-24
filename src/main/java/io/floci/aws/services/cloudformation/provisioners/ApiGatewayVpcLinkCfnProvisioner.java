package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the VPC links of REST APIs. Other targets make another link, as {@code UpdateVpcLink} takes none. */
@ApplicationScoped
public class ApiGatewayVpcLinkCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String VPC_LINK = "AWS::ApiGateway::VpcLink";

    private final ApiGatewayService apiGateway;

    @Inject
    public ApiGatewayVpcLinkCfnProvisioner(ApiGatewayService apiGateway) {
        this.apiGateway = apiGateway;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(VPC_LINK);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(VPC_LINK, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        JsonNode values = values(r, props, ctx);
        String name = text(values, "Name");
        String description = text(values, "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            Map<String, Object> request = new HashMap<>();
            request.put("name", name);
            request.put("description", description);
            request.put("targetArns", texts(values, "TargetArns"));
            request.put("tags", tags);
            ctx.requireCreate(r, props);
            r.setPhysicalId(apiGateway.createVpcLink(region, request).getId());
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                List<Map<String, String>> patches = new ArrayList<>(List.of(replacing("/name", name)));
                if (description != null) {
                    patches.add(replacing("/description", description));
                }
                apiGateway.updateVpcLink(region, r.getPhysicalId(), patches);
            });
        }
        r.getAttributes().put("VpcLinkId", r.getPhysicalId());
        settle(r, tags, digest);
    }

    private static Map<String, String> replacing(String path, String value) {
        Map<String, String> patch = new HashMap<>(Map.of("op", "replace", "path", path));
        patch.put("value", value);
        return patch;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> apiGateway.deleteVpcLink(region, physicalId),
                "NotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return apiGateway.getVpcLink(region, physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        apiGateway.updateVpcLink(region, physicalId, List.of(replacing("/name", text(held, "name")),
                replacing("/description", text(held, "description"))));
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return apiGateway.getVpcLink(region, id).getTags();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        apiGateway.tagVpcLink(region, id, tags);
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        apiGateway.untagVpcLink(region, id, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
