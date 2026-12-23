package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsQueryDefinitionService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsRequestShapes;
import io.floci.aws.services.cloudwatch.logs.model.QueryDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::Logs::QueryDefinition}. Every property updates in place, and a dropped one goes back to its
 * default: {@code PutQueryDefinition} leaves out what its request leaves out.
 */
@ApplicationScoped
public class LogsQueryDefinitionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Logs::QueryDefinition";
    private static final String SNAPSHOT_ATTR = "__FlociLogsQueryDefinitionUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsQueryDefinitionService definitions;

    @Inject
    public LogsQueryDefinitionCfnProvisioner(CloudWatchLogsQueryDefinitionService definitions) {
        this.definitions = definitions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        ObjectNode request = request(props, ctx);
        ObjectNode snapshot = null;
        if (update) {
            request.put("queryDefinitionId", ctx.priorPhysicalId());
            ObjectNode held = MAPPER.valueToTree(definitions.getQueryDefinition(ctx.priorPhysicalId(), region));
            // A request with the client token of an earlier one is answered as that one was, and writes nothing.
            held.remove("clientToken");
            snapshot = MAPPER.createObjectNode().put("region", region);
            snapshot.set("definition", held);
        }
        CloudWatchLogsRequestShapes.check("PutQueryDefinition", request);
        String id = definitions.putQueryDefinition(definition(request), region);
        if (update) {
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
        r.setPhysicalId(id);
        r.getAttributes().put("QueryDefinitionId", id);
        SettledValues.record(r, digest);
    }

    /** The {@code PutQueryDefinition} request these properties make, without what they leave out. */
    private static ObjectNode request(JsonNode props, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "name", ctx.resolveOptional(props, "Name"));
        put(request, "queryString", ctx.resolveOptional(props, "QueryString"));
        put(request, "queryLanguage", ctx.resolveOptional(props, "QueryLanguage"));
        List<String> groups = ctx.resolveStringList(props, "LogGroupNames");
        if (!groups.isEmpty()) {
            groups.forEach(request.putArray("logGroupNames")::add);
        }
        JsonNode parameters = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get("Parameters"));
        if (parameters != null && !parameters.isEmpty()) {
            ArrayNode list = request.putArray("parameters");
            for (JsonNode parameter : parameters) {
                ObjectNode member = list.addObject();
                put(member, "name", CfnRollback.snapshotText(parameter, "Name"));
                put(member, "defaultValue", CfnRollback.snapshotText(parameter, "DefaultValue"));
                put(member, "description", CfnRollback.snapshotText(parameter, "Description"));
            }
        }
        return request;
    }

    private static void put(ObjectNode target, String member, String value) {
        if (value != null) {
            target.put(member, value);
        }
    }

    private static QueryDefinition definition(ObjectNode request) {
        return MAPPER.treeToValue(request.put("lastModified", 0L), QueryDefinition.class);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("query definition", physicalId,
                () -> definitions.deleteQueryDefinition(physicalId, region), "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode before = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (before != null) {
            definitions.putQueryDefinition(definition((ObjectNode) before.path("definition")),
                    CfnRollback.snapshotText(before, "region"));
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
