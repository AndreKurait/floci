package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.CapacityUnits;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * The part of a table that UpdateTable changes in several calls: its global secondary and vector indexes, with the
 * attributes they use, and its billing mode with the capacity. A stack update brings a table to the template's shape, and a
 * rollback back to the one in the snapshot.
 */
final class DynamoDbCfnTableShape {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<List<GlobalSecondaryIndex>> INDEXES = new TypeReference<>() { };
    private static final TypeReference<List<AttributeDefinition>> ATTRIBUTES = new TypeReference<>() { };
    private static final TypeReference<List<VectorIndex>> VECTOR_INDEXES = new TypeReference<>() { };
    private static final String ON_DEMAND = "PAY_PER_REQUEST";
    /** What CreateTable gives a provisioned table that names no capacity. */
    private static final CapacityUnits DEFAULT_CAPACITY = new CapacityUnits(5, 5);
    private static final int ACTIVE_ATTEMPTS = 600;
    private static final long ACTIVE_POLL_MILLIS = 100;

    /** {@code onDemand} is null where the table keeps its billing mode, {@code capacity} for an on-demand table. */
    record Shape(Boolean onDemand, CapacityUnits capacity, List<AttributeDefinition> attributes,
                 List<GlobalSecondaryIndex> indexes, List<VectorIndex> vectorIndexes) { }

    private final DynamoDbFacade dynamoDb;
    private final BiConsumer<Scope, ObjectNode> updateTable;

    DynamoDbCfnTableShape(DynamoDbFacade dynamoDb, BiConsumer<Scope, ObjectNode> updateTable) {
        this.dynamoDb = dynamoDb;
        this.updateTable = updateTable;
    }

    /**
     * Refuses what CloudFormation's handler refuses before it changes anything: more than one index created or deleted
     * by one update, a vector index among them, and an index of the same name with other keys or another projection.
     * A vector index the previous template declared and the table lacks is one an older Floci ignored: any number of
     * those is made up for.
     */
    static void requireIndexChangeAllowed(TableDefinition table, List<GlobalSecondaryIndex> declared,
                                          List<VectorIndex> declaredVectors, Set<String> previouslyDeclared) {
        List<VectorIndex> vectors = table.getVectorIndexes();
        long changes = declared.stream().filter(index -> table.findGsi(index.getIndexName()).isEmpty()).count()
                + table.getGlobalSecondaryIndexes().stream().map(GlobalSecondaryIndex::getIndexName)
                        .filter(name -> previouslyDeclared.contains(name) && named(declared, name) == null).count()
                + declaredVectors.stream().map(VectorIndex::getIndexName).filter(name ->
                        !previouslyDeclared.contains(name) && !DynamoDbCfnVectorIndexes.names(vectors, name)).count()
                + vectors.stream().map(VectorIndex::getIndexName).filter(name -> previouslyDeclared.contains(name)
                        && !DynamoDbCfnVectorIndexes.names(declaredVectors, name)).count();
        DynamoDbCfnVectorIndexes.requireUnchanged(table, declaredVectors);
        for (GlobalSecondaryIndex index : declared) {
            GlobalSecondaryIndex current = table.findGsi(index.getIndexName()).orElse(null);
            if (current != null && current.getKeySchema() != null && !sameKeysAndProjection(index, current)) {
                throw new AwsException("InvalidRequest", "Cannot update GSI's properties other than Provisioned "
                        + "Throughput and Contributor Insights Specification. You can create a new GSI with a different "
                        + "name.", 400);
            }
        }
        if (changes > 1) {
            throw new AwsException("InvalidRequest",
                    "Cannot perform more than one GSI creation or deletion in a single update", 400);
        }
    }

    /**
     * Deletes the indexes the shape lacks and {@code removable} accepts, changes the billing mode, and creates the
     * missing indexes. Each step is an UpdateTable of its own, as DynamoDB takes only one of them in a call.
     */
    TableDefinition moveTo(Scope scope, String tableName, TableDefinition table, Shape shape,
                           Predicate<String> removable) {
        TableDefinition moved = table;
        for (GlobalSecondaryIndex index : List.copyOf(table.getGlobalSecondaryIndexes())) {
            String name = index.getIndexName();
            if (removable.test(name) && named(shape.indexes(), name) == null) {
                ObjectNode request = MAPPER.createObjectNode();
                request.putArray("GlobalSecondaryIndexUpdates").addObject().putObject("Delete").put("IndexName", name);
                moved = update(scope, tableName, request);
            }
        }
        for (VectorIndex index : List.copyOf(table.getVectorIndexes())) {
            String name = index.getIndexName();
            if (removable.test(name) && !DynamoDbCfnVectorIndexes.names(shape.vectorIndexes(), name)) {
                ObjectNode request = MAPPER.createObjectNode();
                request.putArray("VectorIndexUpdates").addObject().putObject("Delete").put("IndexName", name);
                moved = update(scope, tableName, request);
            }
        }
        boolean onDemand = ON_DEMAND.equals(moved.getBillingMode());
        if (shape.onDemand() != null && shape.onDemand() != onDemand) {
            onDemand = shape.onDemand();
            moved = update(scope, tableName, billingModeRequest(moved, shape));
        }
        for (GlobalSecondaryIndex index : shape.indexes()) {
            if (moved.findGsi(index.getIndexName()).isEmpty()) {
                moved = update(scope, tableName, createRequest(index, shape, onDemand));
            }
        }
        for (VectorIndex index : shape.vectorIndexes()) {
            if (!DynamoDbCfnVectorIndexes.names(moved.getVectorIndexes(), index.getIndexName())) {
                ObjectNode request = MAPPER.createObjectNode();
                addAttributes(request, shape);
                request.putArray("VectorIndexUpdates").addObject()
                        .set("Create", DynamoDbCfnVectorIndexes.describe(index));
                moved = update(scope, tableName, request);
            }
        }
        return moved;
    }

    /** The shape of a table before an update, for {@link #fromSnapshot}. */
    static ObjectNode snapshot(TableDefinition table) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        boolean onDemand = ON_DEMAND.equals(table.getBillingMode());
        snapshot.put("onDemand", onDemand);
        ProvisionedThroughput throughput = table.getProvisionedThroughput();
        if (!onDemand && throughput != null) {
            snapshot.set("capacity", capacity(units(throughput)));
        }
        snapshot.set("attributes", MAPPER.valueToTree(table.getAttributeDefinitions()));
        snapshot.set("indexes", MAPPER.valueToTree(table.getGlobalSecondaryIndexes()));
        snapshot.set("vectorIndexes", MAPPER.valueToTree(table.getVectorIndexes()));
        return snapshot;
    }

    static Shape fromSnapshot(JsonNode snapshot) {
        JsonNode capacity = snapshot.path("capacity");
        List<GlobalSecondaryIndex> indexes = MAPPER.convertValue(snapshot.path("indexes"), INDEXES);
        indexes.forEach(index -> index.setKeySchema(hashFirst(index.getKeySchema())));
        return new Shape(snapshot.path("onDemand").asBoolean(false),
                capacity.isObject() ? new CapacityUnits(capacity.path("ReadCapacityUnits").asLong(),
                        capacity.path("WriteCapacityUnits").asLong()) : null,
                MAPPER.convertValue(snapshot.path("attributes"), ATTRIBUTES),
                indexes, snapshot.has("vectorIndexes")
                ? MAPPER.convertValue(snapshot.get("vectorIndexes"), VECTOR_INDEXES) : List.of());
    }

    /** Every index the table has may be needed, so one that the shape does not name gets the table's capacity. */
    private static ObjectNode billingModeRequest(TableDefinition table, Shape shape) {
        ObjectNode request = MAPPER.createObjectNode();
        if (shape.onDemand()) {
            return request.put("BillingMode", ON_DEMAND);
        }
        CapacityUnits tableCapacity = Objects.requireNonNullElse(shape.capacity(), DEFAULT_CAPACITY);
        request.put("BillingMode", "PROVISIONED").set("ProvisionedThroughput", capacity(tableCapacity));
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            GlobalSecondaryIndex declared = named(shape.indexes(), index.getIndexName());
            request.withArray("GlobalSecondaryIndexUpdates").addObject().putObject("Update")
                    .put("IndexName", index.getIndexName())
                    .set("ProvisionedThroughput", capacity(declared == null ? tableCapacity
                            : indexCapacity(declared, tableCapacity)));
        }
        return request;
    }

    /** A new table of this shape as CreateTable and the {@code TableCreationParameters} of ImportTable give it. */
    static ObjectNode creationParameters(String tableName, List<KeySchemaElement> keys, Shape shape) {
        ObjectNode parameters = MAPPER.createObjectNode().put("TableName", tableName)
                .put("BillingMode", shape.onDemand() ? ON_DEMAND : "PROVISIONED");
        addAttributes(parameters, shape);
        addKeys(parameters, keys);
        if (!shape.onDemand()) {
            parameters.set("ProvisionedThroughput",
                    capacity(Objects.requireNonNullElse(shape.capacity(), DEFAULT_CAPACITY)));
        }
        shape.indexes().forEach(index -> describe(index, shape, shape.onDemand(),
                parameters.withArray("GlobalSecondaryIndexes").addObject()));
        shape.vectorIndexes().forEach(index -> parameters.withArray("VectorIndexes")
                .add(DynamoDbCfnVectorIndexes.describe(index)));
        return parameters;
    }

    /** {@link #creationParameters} with the local secondary indexes, which ImportTable does not take. */
    static ObjectNode createTableRequest(String tableName, List<KeySchemaElement> keys, Shape shape,
                                         List<LocalSecondaryIndex> localIndexes) {
        ObjectNode request = creationParameters(tableName, keys, shape);
        for (LocalSecondaryIndex index : localIndexes) {
            ObjectNode node = request.withArray("LocalSecondaryIndexes").addObject()
                    .put("IndexName", index.getIndexName());
            addKeys(node, index.getKeySchema());
            addProjection(node, Objects.requireNonNullElse(index.getProjectionType(), "ALL"),
                    index.getNonKeyAttributes());
        }
        return request;
    }

    private static void addProjection(ObjectNode index, String type, List<String> nonKeyAttributes) {
        ObjectNode projection = index.putObject("Projection").put("ProjectionType", type);
        if (nonKeyAttributes != null) {
            nonKeyAttributes.forEach(name -> projection.withArray("NonKeyAttributes").add(name));
        }
    }

    private static ObjectNode createRequest(GlobalSecondaryIndex index, Shape shape, boolean onDemand) {
        ObjectNode request = MAPPER.createObjectNode();
        addAttributes(request, shape);
        describe(index, shape, onDemand,
                request.putArray("GlobalSecondaryIndexUpdates").addObject().putObject("Create"));
        return request;
    }

    private static void addAttributes(ObjectNode request, Shape shape) {
        shape.attributes().forEach(attribute -> request.withArray("AttributeDefinitions").addObject()
                .put("AttributeName", attribute.getAttributeName()).put("AttributeType", attribute.getAttributeType()));
    }

    private static void addKeys(ObjectNode owner, List<KeySchemaElement> keys) {
        keys.forEach(key -> owner.withArray("KeySchema").addObject()
                .put("AttributeName", key.getAttributeName()).put("KeyType", key.getKeyType()));
    }

    private static void describe(GlobalSecondaryIndex index, Shape shape, boolean onDemand, ObjectNode create) {
        create.put("IndexName", index.getIndexName());
        addKeys(create, index.getKeySchema());
        addProjection(create, projectionType(index), index.getNonKeyAttributes());
        if (!onDemand) {
            create.set("ProvisionedThroughput", capacity(indexCapacity(index,
                    Objects.requireNonNullElse(shape.capacity(), DEFAULT_CAPACITY))));
        }
        if (index.getWarmReadUnitsPerSecond() != null || index.getWarmWriteUnitsPerSecond() != null) {
            create.putObject("WarmThroughput").put("ReadUnitsPerSecond", index.getWarmReadUnitsPerSecond())
                    .put("WriteUnitsPerSecond", index.getWarmWriteUnitsPerSecond());
        }
    }

    /** Sends one UpdateTable and waits until the table and its indexes take the next one. */
    TableDefinition update(Scope scope, String tableName, ObjectNode request) {
        updateTable.accept(scope, request.put("TableName", tableName));
        return awaitActive(scope, tableName);
    }

    TableDefinition awaitActive(Scope scope, String tableName) {
        for (int attempt = 0; attempt < ACTIVE_ATTEMPTS; attempt++) {
            TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
            if (active(table.getTableStatus()) && table.getGlobalSecondaryIndexes().stream()
                    .allMatch(index -> active(index.getIndexStatus()))
                    && table.getVectorIndexes().stream().allMatch(index -> active(index.getIndexStatus()))) {
                return table;
            }
            try {
                Thread.sleep(ACTIVE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AwsException("NotStabilized", "DynamoDB table " + tableName + " did not become active.", 400);
    }

    private static boolean active(String status) {
        return status == null || "ACTIVE".equals(status);
    }

    private static boolean sameKeysAndProjection(GlobalSecondaryIndex one, GlobalSecondaryIndex other) {
        return keys(one.getKeySchema()).equals(keys(other.getKeySchema()))
                && projectionType(one).equals(projectionType(other))
                && Set.copyOf(Objects.requireNonNullElse(one.getNonKeyAttributes(), List.of()))
                        .equals(Set.copyOf(Objects.requireNonNullElse(other.getNonKeyAttributes(), List.of())));
    }

    private static List<String> keys(List<KeySchemaElement> keySchema) {
        return hashFirst(keySchema).stream().map(key -> key.getKeyType() + " " + key.getAttributeName()).toList();
    }

    /**
     * The keys in the order that a request has to give them in. An index made before Floci checked it may have them in
     * another one.
     */
    private static List<KeySchemaElement> hashFirst(List<KeySchemaElement> keySchema) {
        return keySchema.stream().sorted(Comparator.comparing(key -> !"HASH".equals(key.getKeyType()))).toList();
    }

    private static String projectionType(GlobalSecondaryIndex index) {
        return Objects.requireNonNullElse(index.getProjectionType(), "ALL");
    }

    private static GlobalSecondaryIndex named(List<GlobalSecondaryIndex> indexes, String name) {
        return indexes.stream().filter(index -> name.equals(index.getIndexName())).findFirst().orElse(null);
    }

    /** An index of an on-demand table holds no capacity of its own. */
    private static CapacityUnits indexCapacity(GlobalSecondaryIndex index, CapacityUnits tableCapacity) {
        ProvisionedThroughput throughput = index.getProvisionedThroughput();
        return throughput == null || throughput.getReadCapacityUnits() < 1 || throughput.getWriteCapacityUnits() < 1
                ? tableCapacity : units(throughput);
    }

    private static CapacityUnits units(ProvisionedThroughput throughput) {
        return new CapacityUnits(throughput.getReadCapacityUnits(), throughput.getWriteCapacityUnits());
    }

    private static ObjectNode capacity(CapacityUnits units) {
        return MAPPER.createObjectNode().put("ReadCapacityUnits", units.readCapacityUnits())
                .put("WriteCapacityUnits", units.writeCapacityUnits());
    }
}
