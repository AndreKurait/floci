package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.InPlaceCfnLifecycle.MAPPER;

/** What an update of an {@code AWS::Glue::Table} that is an Iceberg table asks of UpdateTable. */
final class GlueIcebergChanges {

    private static final String METADATA_LOCATION = "metadata_location";
    private static final List<String> POINTER = List.of("table_type", METADATA_LOCATION, "previous_metadata_location");

    private GlueIcebergChanges() {
    }

    /**
     * The updates that make {@code held} what {@code iceberg} says, an {@code IcebergInput} in the API's names.
     * {@code before} is the previous template's {@code OpenTableFormatInput}, which had what this one no longer has.
     * What the table already is changes nothing.
     */
    static ArrayNode updates(JsonNode iceberg, JsonNode before, Table held) {
        ArrayNode updates = MAPPER.createArrayNode();
        JsonNode table = iceberg.path("CreateIcebergTableInput");
        JsonNode previous = before.path("IcebergInput").path("IcebergTableInput");
        // Every update names a schema and a location, whatever it changes.
        ObjectNode every = MAPPER.createObjectNode().put("Location", held.getStorageDescriptor().getLocation());
        every.putObject("Schema").putArray("Fields");
        if (table.isObject()) {
            every.put("Location", table.path("Location").asString());
            // Without its id: the table gives a new schema the next one.
            ObjectNode schema = (ObjectNode) table.get("Schema").deepCopy();
            schema.remove("SchemaId");
            every.set("Schema", schema);
        }
        if (iceberg.hasNonNull("Version")) {
            add(updates, "set-properties", every).putObject("Properties").set("format-version", iceberg.get("Version"));
        }
        if (!table.isObject()) {
            return updates;
        }
        add(updates, "add-schema", every);
        add(updates, "set-current-schema", every);
        if (table.has("PartitionSpec") || previous.has("PartitionSpec")) {
            add(updates, "add-spec", every).set("PartitionSpec", orNoFields(table.path("PartitionSpec"), "SpecId"));
            add(updates, "set-default-spec", every);
        }
        if (table.has("WriteOrder") || previous.has("WriteOrder")) {
            add(updates, "add-sort-order", every).set("SortOrder", orNoFields(table.path("WriteOrder"), "OrderId"));
            add(updates, "set-default-sort-order", every);
        }
        add(updates, "set-location", every);
        ObjectNode dropped = MAPPER.createObjectNode();
        previous.path("Properties").propertyNames().forEach(name -> dropped.put(name, ""));
        dropped.remove(table.path("Properties").propertyNames());
        if (!dropped.isEmpty()) {
            add(updates, "remove-properties", every).set("Properties", dropped);
        }
        if (!table.path("Properties").isEmpty()) {
            add(updates, "set-properties", every).set("Properties", table.get("Properties"));
        }
        return updates;
    }

    private static ObjectNode add(ArrayNode updates, String action, ObjectNode every) {
        return updates.addObject().put("Action", action).setAll(every);
    }

    /** {@code given}, or the spec that partitions by nothing and the order that sorts by nothing. */
    private static JsonNode orNoFields(JsonNode given, String id) {
        if (given.isObject()) {
            return given;
        }
        ObjectNode none = MAPPER.createObjectNode().put(id, 0);
        none.putArray("Fields");
        return none;
    }

    /** Whether a template's {@code tableInput} says itself which metadata file is the table's. */
    static boolean namesMetadata(JsonNode tableInput) {
        return tableInput.path("Parameters").has(METADATA_LOCATION);
    }

    /** Gives {@code input}, a {@code TableInput}, what makes {@code held} an Iceberg table and it does not say. */
    static void keep(Table held, ObjectNode input) {
        ObjectNode parameters = input.withObject("Parameters");
        Map<String, String> pointer = held.getParameters();
        POINTER.stream().filter(pointer::containsKey).forEach(name -> parameters.put(name, pointer.get(name)));
        if (!input.hasNonNull("TableType")) {
            input.put("TableType", held.getTableType());
        }
        ObjectNode descriptor = input.withObject("StorageDescriptor");
        StorageDescriptor current = held.getStorageDescriptor();
        if (!descriptor.hasNonNull("Columns")) {
            descriptor.set("Columns", MAPPER.valueToTree(current.getColumns()));
        }
        if (!descriptor.hasNonNull("Location")) {
            descriptor.put("Location", current.getLocation());
        }
    }
}
