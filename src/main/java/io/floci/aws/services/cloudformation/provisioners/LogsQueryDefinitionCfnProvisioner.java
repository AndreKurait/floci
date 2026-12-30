package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsQueryDefinitionService;
import io.floci.aws.services.cloudwatch.logs.model.QueryDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * Provisions {@code AWS::Logs::QueryDefinition} through PutQueryDefinition. {@code Ref} is the ID CloudWatch Logs gives
 * it. Every property changes in place: the request carries all of them, so one the template drops is gone.
 */
@ApplicationScoped
public class LogsQueryDefinitionCfnProvisioner implements CfnSnapshotUndo {

    private static final String SNAPSHOT_ATTR = "__FlociLogsQueryDefinitionUpdateSnapshot";
    private static final String TYPE = "AWS::Logs::QueryDefinition";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsQueryDefinitionService definitions;

    public LogsQueryDefinitionCfnProvisioner(CloudWatchLogsQueryDefinitionService definitions) {
        this.definitions = definitions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        ObjectNode request = request(props, ctx);
        QueryDefinition prior = null;
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())) {
            prior = definitions.findQueryDefinition(ctx.priorPhysicalId(), ctx.region())
                    .orElseThrow(() -> CfnExceptions.notFound(TYPE, ctx.priorPhysicalId()));
            request.put("queryDefinitionId", ctx.priorPhysicalId());
        }
        String id = definitions.putQueryDefinition(request, ctx.region());
        r.setPhysicalId(id);
        r.getAttributes().put("QueryDefinitionId", id);
        if (prior != null) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            snapshot.set("definition", MAPPER.valueToTree(prior));
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
    }

    /** The properties of the template as the members of a PutQueryDefinition request. */
    private static ObjectNode request(JsonNode props, ProvisionContext ctx) {
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        return (ObjectNode) CfnPropertyTypes.withApiNames(TYPE, given);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("query definition", physicalId,
                () -> definitions.deleteQueryDefinition(physicalId, region), "ResourceNotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        try {
            definitions.restoreQueryDefinition(
                    MAPPER.treeToValue(snapshot.path("definition"), QueryDefinition.class),
                    CfnRollback.snapshotText(snapshot, "region"));
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable query definition snapshot on " + resource.getLogicalId(), e);
        }
    }
}
