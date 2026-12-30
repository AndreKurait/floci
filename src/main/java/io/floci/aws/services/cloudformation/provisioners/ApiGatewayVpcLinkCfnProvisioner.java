package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.VpcLink;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code AWS::ApiGateway::VpcLink}. Its name, description and tags update in place; other targets replace it. */
@ApplicationScoped
public class ApiGatewayVpcLinkCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::ApiGateway::VpcLink";
    private static final String SNAPSHOT = CfnRollback.APIGW_DESCRIPTIVE_UPDATE_SNAPSHOT_ATTR;
    private static final String TAG_KEYS_ATTR = "__FlociApiGatewayVpcLinkTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ApiGatewayService apiGateway;

    @Inject
    public ApiGatewayVpcLinkCfnProvisioner(ApiGatewayService apiGateway) {
        this.apiGateway = apiGateway;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        String name = given.path("Name").stringValue();
        String description = given.path("Description").stringValue(null);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            updateInPlace(r, ctx, name, description, tags);
        } else {
            List<String> targets = new ArrayList<>();
            given.path("TargetArns").forEach(target -> targets.add(target.stringValue()));
            Map<String, Object> request = new HashMap<>(Map.of("name", name, "targetArns", targets, "tags", tags));
            request.put("description", description);
            r.setPhysicalId(apiGateway.createVpcLink(ctx.region(), request).getId());
        }
        r.getAttributes().put("VpcLinkId", r.getPhysicalId());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, String name, String description,
                               Map<String, String> tags) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        VpcLink before = apiGateway.getVpcLink(region, id);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id)
                .put("name", before.getName()).put("description", before.getDescription());
        Ec2Tags.snapshotOwned(snapshot, owned, tags, before.getTags(), r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            List<Map<String, String>> patches = new ArrayList<>(List.of(replacing("/name", name)));
            if (description != null) {
                patches.add(replacing("/description", description));
            }
            apiGateway.updateVpcLink(region, id, patches);
            reconcileTags(region, id, Ec2Tags.touched(owned, tags), tags);
        });
        r.setPhysicalId(id);
    }

    private static Map<String, String> replacing(String path, String value) {
        Map<String, String> patch = new HashMap<>(Map.of("op", "replace", "path", path));
        patch.put("value", value);
        return patch;
    }

    /** Writes only what differs: tagging a link refuses a reserved key, even one the link has from its creation. */
    private void reconcileTags(String region, String id, Set<String> touched, Map<String, String> desired) {
        Map<String, String> current = apiGateway.getVpcLink(region, id).getTags();
        List<String> dropped = touched.stream()
                .filter(key -> !desired.containsKey(key) && current.containsKey(key)).toList();
        Map<String, String> changed = new LinkedHashMap<>(desired);
        changed.entrySet().removeAll(current.entrySet());
        if (!dropped.isEmpty()) {
            apiGateway.untagVpcLink(region, id, dropped);
        }
        if (!changed.isEmpty()) {
            apiGateway.tagVpcLink(region, id, changed);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("API Gateway VPC link", physicalId, () -> apiGateway.deleteVpcLink(region, physicalId),
                "NotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = snapshot.path("region").stringValue();
        String id = snapshot.path("id").stringValue();
        apiGateway.updateVpcLink(region, id, List.of(
                replacing("/name", CfnRollback.snapshotText(snapshot, "name")),
                replacing("/description", CfnRollback.snapshotText(snapshot, "description"))));
        reconcileTags(region, id, Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
    }
}
