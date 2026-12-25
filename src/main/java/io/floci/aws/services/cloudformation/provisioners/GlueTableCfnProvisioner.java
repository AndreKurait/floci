package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Glue::Table} and {@code AWS::Glue::Partition}. Both physical IDs are the type's primary
 * identifier, {@code CatalogId|DatabaseName|Name} and {@code CatalogId|DatabaseName|TableName|["value"]}, since a
 * delete is given nothing but the ID; a table's {@code Ref} is its name alone.
 */
@ApplicationScoped
public class GlueTableCfnProvisioner extends GlueCfnLifecycle {

    private static final String PARTITION = "AWS::Glue::Partition";
    private static final String TABLE = "AWS::Glue::Table";
    private static final String SEPARATOR = "|";
    private static final int DATABASE_PART = 1;
    private static final int TABLE_PART = 2;
    private static final int VALUES_PART = 3;
    private static final int NAME_MAX = 255;

    @Inject
    public GlueTableCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        super(glue, handler);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PARTITION, TABLE);
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(PARTITION, Set.of("IdentifierPartitionInputValues"));
    }

    @Override
    public String referenceValue(String physicalId) {
        String[] parts = parts(physicalId);
        return parts.length == TABLE_PART + 1 ? parts[TABLE_PART] : physicalId;
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case TABLE -> table(r, props, values, stub, ctx);
            case PARTITION -> partition(r, props, values, stub, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
    }

    private void table(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        ObjectNode input = structure(values, "TableInput");
        String name = text(values, "Name") == null ? text(input, "Name") : text(values, "Name");
        if (name == null) {
            boolean kept = ctx.isUpdate() && !stub && !ctx.changes(TABLE, props).requiresReplacement();
            name = kept ? referenceValue(ctx.priorPhysicalId())
                    : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, true);
        }
        ObjectNode request = take(values, "CatalogId", "DatabaseName");
        request.set("TableInput", input.put("Name", name));
        String id = String.join(SEPARATOR, text(values, "CatalogId"), part(text(values, "DatabaseName"), SEPARATOR),
                part(name, SEPARATOR));
        put(r, props, id, request, request, stub, ctx);
    }

    private void partition(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        ObjectNode input = structure(values, "PartitionInput");
        JsonNode partitionValues = input.path("Values");
        ObjectNode request = take(values, "CatalogId", "DatabaseName", "TableName");
        request.set("PartitionInput", input);
        ObjectNode update = request.deepCopy();
        update.set("PartitionValueList", partitionValues);
        String id = String.join(SEPARATOR, text(values, "CatalogId"), part(text(values, "DatabaseName"), SEPARATOR),
                part(text(values, "TableName"), SEPARATOR), partitionValues.toString());
        put(r, props, id, request, update, stub, ctx);
        r.getAttributes().put("IdentifierPartitionInputValues", partitionValues.toString());
    }

    private void put(StackResource r, JsonNode props, String id, ObjectNode create, ObjectNode update, boolean stub,
                     ProvisionContext ctx) {
        String type = r.getResourceType();
        boolean kept = ctx.isUpdate() && !stub && id.equals(ctx.priorPhysicalId());
        if (kept && ctx.changes(r.getResourceType(), props).requiresReplacement()) {
            throw CfnExceptions.customNamedReplacement(referenceValue(id));
        }
        String digest = SettledValues.digest(props, ctx);
        if (kept && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (kept) {
            change(r, null, Map.of(), ctx, () -> call("Update" + entity(type), update, ctx.region()));
        } else {
            ctx.requireCreate(r, props);
            create(type, id, create, Map.of(), ctx.region());
            r.setPhysicalId(id);
        }
        settle(r, Map.of(), digest);
    }

    private static String[] parts(String physicalId) {
        return physicalId.split("\\|", VALUES_PART + 1);
    }

    private static List<String> partitionValues(String[] parts) {
        List<String> values = new ArrayList<>();
        MAPPER.readTree(parts[VALUES_PART]).forEach(value -> values.add(value.asString()));
        return values;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        String[] parts = parts(physicalId);
        return TABLE.equals(resourceType) ? glue.getTable(parts[DATABASE_PART], parts[TABLE_PART])
                : glue.getPartition(parts[DATABASE_PART], parts[TABLE_PART], partitionValues(parts));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        Class<?> model = TABLE.equals(resourceType) ? Table.class : Partition.class;
        glue.restore(MAPPER.convertValue(held, model), region);
    }

    @Override
    ObjectNode deletion(String resourceType, String physicalId) {
        String[] parts = parts(physicalId);
        ObjectNode request = MAPPER.createObjectNode().put("DatabaseName", parts[DATABASE_PART]);
        if (TABLE.equals(resourceType)) {
            return request.put("Name", parts[TABLE_PART]);
        }
        request.put("TableName", parts[TABLE_PART]);
        partitionValues(parts).forEach(request.putArray("PartitionValues")::add);
        return request;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
