package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.iceberg.GlueIcebergStore.TableRequest;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Iceberg tables of Glue's own CreateTable and UpdateTable, whose {@code OpenTableFormatInput} and
 * {@code UpdateOpenTableFormatInput} say what a request of the Iceberg REST catalog says. Each becomes that request, so
 * {@link GlueIcebergCatalog} writes the table's metadata file and keeps its Glue table, which has the rest of the
 * {@code TableInput} too.
 */
@ApplicationScoped
public class GlueIcebergInputs {

    private static final RequestConstraintCheck SHAPES = RequestConstraintCheck.load("aws/glue-request-shapes.json",
            "Glue request shapes", RequestConstraintCheck.standardMessages("ValidationException"));
    private static final String CREATE = "OpenTableFormatInput";
    private static final String UPDATE = "UpdateOpenTableFormatInput";
    private static final String VERSION_PROPERTY = "format-version";
    private static final Set<String> VERSIONS = Set.of("1", "2", "3");
    /** Names, in an update that sets a current or default one, what the request added last. */
    private static final int LAST_ADDED = -1;
    private static final Pattern PRIMITIVE = Pattern.compile("boolean|int|long|float|double|date|time|timestamp"
            + "|timestamptz|timestamp_ns|timestamptz_ns|string|uuid|binary|unknown|variant|fixed\\[\\d+]"
            + "|decimal\\(\\s*\\d+\\s*,\\s*\\d+\\s*\\)|(geometry|geography)(\\(.*\\))?");
    private static final Pattern WORD_START = Pattern.compile("(?<!^)(?=[A-Z])");
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final GlueIcebergCatalog catalog;
    private final GlueService glue;

    @Inject
    public GlueIcebergInputs(GlueIcebergCatalog catalog, GlueService glue) {
        this.catalog = catalog;
        this.glue = glue;
    }

    /** CreateTable's {@code request} of {@code caller}, with an {@code IcebergInput}, for {@code table}. */
    public void create(String database, Table table, JsonNode request, Caller caller) {
        requireValid("CreateTable", CREATE, request);
        JsonNode input = request.get(CREATE).path("IcebergInput");
        if (!request.path("PartitionIndexes").isEmpty()) {
            throw invalid("Cannot create partition indexes on an Iceberg table");
        }
        glue.getDatabase(database);
        ObjectNode created = creation(table, input);
        try {
            catalog.createTable(store(table, null, false, caller), GlueIcebergCatalog.SINGLE_LEVEL_NAMESPACES, database,
                    created);
        } catch (IcebergRestException e) {
            throw translated(e);
        }
    }

    /**
     * UpdateTable's {@code request} of {@code caller}, with an {@code UpdateIcebergInput}, whose updates apply in
     * order. {@code table} is what its {@code TableInput} says, which replaces the table's where it has one.
     */
    public void update(String database, Table table, JsonNode request, Caller caller) {
        requireValid("UpdateTable", UPDATE, request);
        JsonNode input = request.get(UPDATE).path("UpdateIcebergInput");
        String versionId = JsonNodes.asText(request.path("VersionId"), null);
        boolean skipArchive = JsonNodes.asBoolean(request.path("SkipArchive"), false);
        glue.getTable(database, requireName(table));
        ObjectNode commit = JSON.objectNode();
        ArrayNode updates = commit.putArray("updates");
        for (JsonNode given : input.get("UpdateIcebergTableInput").get("Updates")) {
            ObjectNode update = update(given);
            String version = JsonNodes.asText(update.path("updates").path(VERSION_PROPERTY), null);
            if (version != null) {
                updates.addObject().put("action", "upgrade-format-version")
                        .put("format-version", requireVersion(version));
            }
            updates.add(update);
        }
        try {
            catalog.commitTable(store(request.hasNonNull("TableInput") ? table : null, versionId, skipArchive, caller),
                    GlueIcebergCatalog.SINGLE_LEVEL_NAMESPACES, null, database, table.getName(), commit);
        } catch (IcebergRestException e) {
            throw translated(e);
        }
    }

    private GlueIcebergStore store(Table input, String versionId, boolean skipArchive, Caller caller) {
        return new GlueIcebergStore(glue, new TableRequest(input, versionId, skipArchive), session(caller));
    }

    /** Whom the files are read and written as, where that is not the signer of the request being served. */
    private static Caller.Session session(Caller caller) {
        if (caller == null || caller instanceof Caller.Signer) {
            return null;
        }
        if (caller instanceof Caller.Session session) {
            return session;
        }
        throw new AwsException("AccessDeniedException", "The request names no caller.", 400);
    }

    /**
     * The catalog's CreateTableRequest for {@code input}, an {@code IcebergInput}: what its
     * {@code CreateIcebergTableInput} says, or without one the columns and the location of the table's storage
     * descriptor.
     */
    private static ObjectNode creation(Table table, JsonNode input) {
        String name = requireName(table);
        JsonNode given = input.path("CreateIcebergTableInput");
        ObjectNode request = given.isObject() ? described(name, given) : fromColumns(name, table);
        ObjectNode properties = request.withObject("properties");
        String version = JsonNodes.asText(input.path("Version"),
                JsonNodes.asText(properties.path(VERSION_PROPERTY), "2"));
        properties.put(VERSION_PROPERTY, requireVersion(version));
        return request;
    }

    private static String requireVersion(String version) {
        if (!VERSIONS.contains(version)) {
            throw invalid("Unsupported Iceberg table version: " + version);
        }
        return version;
    }

    private static ObjectNode described(String name, JsonNode given) {
        ObjectNode request = JSON.objectNode().put("name", name)
                .put("location", JsonNodes.asText(given.get("Location")));
        Set<Integer> ids = new HashSet<>();
        request.set("schema", schema(given.get("Schema"), ids));
        if (given.hasNonNull("PartitionSpec")) {
            request.set("partition-spec", withColumns(spec(given.get("PartitionSpec")), ids));
        }
        if (given.hasNonNull("WriteOrder")) {
            request.set("write-order", withColumns(order(given.get("WriteOrder")), ids));
        }
        if (given.hasNonNull("Properties")) {
            request.set("properties", given.get("Properties").deepCopy());
        }
        return request;
    }

    /**
     * The table of a request whose {@code TableInput} alone describes it. "Data Catalog doesn't support creating
     * partitions and adding Iceberg table properties"
     * (https://docs.aws.amazon.com/lake-formation/latest/dg/creating-iceberg-tables.html).
     */
    private static ObjectNode fromColumns(String name, Table table) {
        if (table.getPartitionKeys() != null && !table.getPartitionKeys().isEmpty()) {
            throw invalid("Cannot create partitions in an iceberg table");
        }
        StorageDescriptor descriptor = table.getStorageDescriptor() == null ? new StorageDescriptor()
                : table.getStorageDescriptor();
        try {
            return IcebergSchemas.createTableRequest(name,
                    descriptor.getColumns() == null ? List.of() : descriptor.getColumns(), List.of(),
                    descriptor.getLocation(), Map.of());
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
    }

    private static ObjectNode update(JsonNode given) {
        String action = JsonNodes.asText(given.path("Action"), null);
        if (action == null) {
            throw invalid("An update of an Iceberg table names its Action");
        }
        ObjectNode update = JSON.objectNode().put("action", action);
        switch (action) {
            case "add-schema" -> update.set("schema", schema(given.get("Schema"), new HashSet<>()));
            case "set-current-schema" -> update.put("schema-id", id(given.path("Schema"), "SchemaId"));
            case "add-spec" -> update.set("spec", spec(required(given, "PartitionSpec", action)));
            case "set-default-spec" -> update.put("spec-id", id(given.path("PartitionSpec"), "SpecId"));
            case "add-sort-order" -> update.set("sort-order", order(required(given, "SortOrder", action)));
            case "set-default-sort-order" -> update.put("sort-order-id", id(given.path("SortOrder"), "OrderId"));
            case "set-location" -> update.put("location",
                    IcebergGlueTables.stripTrailingSlash(JsonNodes.asText(given.get("Location"))));
            case "set-properties" -> update.set("updates", required(given, "Properties", action));
            case "remove-properties" -> {
                ArrayNode removals = update.putArray("removals");
                required(given, "Properties", action).propertyNames().forEach(removals::add);
            }
            default -> throw invalid("Unsupported update of an Iceberg table: " + action);
        }
        return update;
    }

    private static JsonNode required(JsonNode given, String member, String action) {
        if (!given.hasNonNull(member)) {
            throw invalid("The update " + action + " of an Iceberg table needs " + member);
        }
        return given.get(member);
    }

    private static int id(JsonNode given, String member) {
        return JsonNodes.asInt(given.path(member), LAST_ADDED);
    }

    /** Iceberg's form of {@code given}, an {@code IcebergSchema}, whose field ids go into {@code ids}. */
    private static ObjectNode schema(JsonNode given, Set<Integer> ids) {
        ObjectNode schema = take(given, "SchemaId", "IdentifierFieldIds").put("type", "struct");
        ArrayNode fields = schema.putArray("fields");
        for (JsonNode field : given.get("Fields")) {
            fields.add(take(field, "Id", "Name", "Type", "Required", "Doc", "InitialDefault", "WriteDefault"));
        }
        requireType(schema, ids);
        return schema;
    }

    private static ObjectNode spec(JsonNode given) {
        ObjectNode spec = take(given, "SpecId");
        ArrayNode fields = spec.putArray("fields");
        given.get("Fields").forEach(field -> fields.add(take(field, "SourceId", "FieldId", "Transform", "Name")));
        return spec;
    }

    private static ObjectNode order(JsonNode given) {
        ObjectNode order = take(given, "OrderId");
        ArrayNode fields = order.putArray("fields");
        given.get("Fields").forEach(field ->
                fields.add(take(field, "SourceId", "Transform", "Direction", "NullOrder")));
        return order;
    }

    /** The {@code members} {@code given} has, under Iceberg's names: {@code SchemaId} as {@code schema-id}. */
    private static ObjectNode take(JsonNode given, String... members) {
        ObjectNode taken = JSON.objectNode();
        for (String member : members) {
            if (given.hasNonNull(member)) {
                taken.set(WORD_START.matcher(member).replaceAll("-").toLowerCase(Locale.ROOT), given.get(member));
            }
        }
        return taken;
    }

    /** {@code given}, a partition spec or sort order, each of whose fields has to name one of the schema's by id. */
    private static ObjectNode withColumns(ObjectNode given, Set<Integer> ids) {
        for (JsonNode field : given.path("fields")) {
            int source = JsonNodes.asInt(field.path("source-id"), 0);
            if (!ids.contains(source)) {
                throw invalid("Cannot find source column " + source + " in the schema");
            }
        }
        return given;
    }

    /** Refuses a type Iceberg does not have, and a field id used twice: nothing could read such a metadata file. */
    private static void requireType(JsonNode type, Set<Integer> ids) {
        if (type.isString()) {
            if (!PRIMITIVE.matcher(JsonNodes.asText(type)).matches()) {
                throw invalid("Cannot parse type string to primitive: " + JsonNodes.asText(type));
            }
            return;
        }
        switch (JsonNodes.asText(type.path("type"), "")) {
            case "struct" -> type.path("fields").forEach(field -> {
                requireId(field.path("id"), ids);
                requireType(field.path("type"), ids);
            });
            case "list" -> {
                requireId(type.path("element-id"), ids);
                requireType(type.path("element"), ids);
            }
            case "map" -> {
                requireId(type.path("key-id"), ids);
                requireId(type.path("value-id"), ids);
                requireType(type.path("key"), ids);
                requireType(type.path("value"), ids);
            }
            default -> throw invalid("Cannot parse type from json: " + type);
        }
    }

    private static void requireId(JsonNode id, Set<Integer> ids) {
        if (!id.isIntegralNumber()) {
            throw invalid("A field of an Iceberg schema has no id");
        }
        if (!ids.add(id.asInt())) {
            throw invalid("Two fields of an Iceberg schema have the id " + id.asInt());
        }
    }

    private static void requireValid(String operation, String member, JsonNode request) {
        List<String> violations = SHAPES.violations(operation, List.of(member), request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static String requireName(Table table) {
        if (table.getName() == null || table.getName().isBlank()) {
            throw invalid("Table name is required");
        }
        return table.getName();
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }

    /** Glue's own error for the one the Iceberg REST catalog gives. */
    private static AwsException translated(IcebergRestException refused) {
        return switch (refused.type()) {
            case "AlreadyExistsException" -> new AwsException(refused.type(), "Table already exists.", 400);
            case "AccessDeniedException" -> new AwsException(refused.type(), refused.getMessage(), 400);
            case "CommitFailedException" -> new AwsException("ConcurrentModificationException",
                    "Update table failed due to concurrent modifications.", 400);
            case "NoSuchTableException", "NoSuchNamespaceException" ->
                    new AwsException("EntityNotFoundException", refused.getMessage(), 400);
            case "ServiceFailureException" -> new AwsException("InternalServiceException", refused.getMessage(), 500);
            default -> invalid(refused.getMessage());
        };
    }
}
