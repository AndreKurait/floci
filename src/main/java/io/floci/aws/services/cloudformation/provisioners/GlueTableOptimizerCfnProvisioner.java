package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.TableOptimizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Glue::TableOptimizer}. The physical ID is the type's primary identifier,
 * {@code TableName|DatabaseName|Type|CatalogId}, since AWS's page does not say what {@code Ref} returns.
 */
@ApplicationScoped
public class GlueTableOptimizerCfnProvisioner extends GlueCfnLifecycle {

    private static final String TYPE = "AWS::Glue::TableOptimizer";
    private static final String CONFIGURATION = "TableOptimizerConfiguration";
    private static final String SEPARATOR = "|";
    private static final int TABLE_PART = 0;
    private static final int DATABASE_PART = 1;
    private static final int TYPE_PART = 2;
    private static final int CATALOG_PART = 3;

    @Inject
    public GlueTableOptimizerCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        super(glue, handler);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        JsonNode values = values(r, props, ctx);
        String id = String.join(SEPARATOR, part(text(values, "TableName"), SEPARATOR),
                part(text(values, "DatabaseName"), SEPARATOR), part(text(values, "Type"), SEPARATOR),
                text(values, "CatalogId"));
        boolean kept = ctx.isUpdate() && !stub && id.equals(ctx.priorPhysicalId());
        if (kept && ctx.changes(TYPE, props).requiresReplacement()) {
            throw CfnExceptions.customNamedReplacement(id);
        }
        String digest = SettledValues.digest(props, ctx);
        if (kept && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        ObjectNode request = take(values, "CatalogId", "DatabaseName", "TableName", "Type");
        request.set(CONFIGURATION, ApiShapeConverter.convert(structure(values, CONFIGURATION),
                ApiShapeConverter.OMIT_NULL_PROPERTIES));
        if (kept) {
            change(r, null, Map.of(), ctx, () -> call("UpdateTableOptimizer", request, ctx.region()));
        } else {
            ctx.requireCreate(r, props);
            create(TYPE, id, request, ctx.region());
            r.setPhysicalId(id);
        }
        settle(r, Map.of(), digest);
    }

    private static String[] parts(String physicalId) {
        return physicalId.split("\\|", CATALOG_PART + 1);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        String[] parts = parts(physicalId);
        return glue.getTableOptimizer(parts[DATABASE_PART], parts[TABLE_PART], parts[TYPE_PART]);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        glue.restore(MAPPER.convertValue(held, TableOptimizer.class), region);
    }

    @Override
    ObjectNode deletion(String resourceType, String physicalId) {
        String[] parts = parts(physicalId);
        return MAPPER.createObjectNode().put("CatalogId", parts[CATALOG_PART])
                .put("DatabaseName", parts[DATABASE_PART]).put("TableName", parts[TABLE_PART])
                .put("Type", parts[TYPE_PART]);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
