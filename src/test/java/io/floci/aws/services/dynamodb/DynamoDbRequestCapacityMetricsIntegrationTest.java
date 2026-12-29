package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.dimension;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.key;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static software.amazon.awssdk.services.dynamodb.model.AttributeValue.fromS;

/** What item requests consume of a table and its global index, as CloudWatch has it. */
@QuarkusTest
@Timeout(45)
class DynamoDbRequestCapacityMetricsIntegrationTest {
    @RegisterExtension
    final DynamoDbOwnedScope scope = new DynamoDbOwnedScope("request-capacity-");

    @BeforeEach
    void createOwnedProvisionedTableAndIndex() {
        scope.createTable(request(scope.table));
    }

    private static CreateTableRequest request(String table) {
        ProvisionedThroughput units = DynamoDbOwnedScope.units(3, 3);
        return DynamoDbOwnedScope.indexedTable(table, units, units, "pk", "sk")
                .attributeDefinitions(DynamoDbOwnedScope.attributes("pk", "sk", "gk", "lk"))
                .localSecondaryIndexes(DynamoDbOwnedScope.localIndex("local")).build();
    }

    private static Stream<Arguments> ordinaryRequests() {
        return Stream.of("PutItem", "UpdateItem", "DeleteItem", "GetItem", "Query", "Scan",
                        "BatchWriteItem", "BatchGetItem")
                .flatMap(operation -> Stream.of("OMITTED", "NONE", "TOTAL", "INDEXES")
                        .map(mode -> Arguments.of(operation, mode)));
    }

    @ParameterizedTest
    @MethodSource("ordinaryRequests")
    void realRequestsPublishTheIndependentlyCalculatedTableAndIndexConsumption(String operation, String mode) {
        String returned = "OMITTED".equals(mode) ? null : mode;
        Totals expected = switch (operation) {
            case "PutItem" -> {
                scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("one", 20, true))
                        .returnConsumedCapacity(returned));
                yield new Totals(0, 1, 0, 1);
            }
            case "UpdateItem" -> {
                seed("one", 20);
                scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                        .updateExpression("SET payload = :replacement")
                        .expressionAttributeValues(Map.of(":replacement", fromS("b".repeat(100))))
                        .returnConsumedCapacity(returned));
                yield new Totals(0, 2, 0, 2);
            }
            case "DeleteItem" -> {
                seed("one", 20);
                scope.dynamo.deleteItem(request -> request.tableName(scope.table).key(key("one"))
                        .returnConsumedCapacity(returned));
                yield new Totals(0, 2, 0, 2);
            }
            case "GetItem" -> {
                seed("one", 5000);
                assertEquals(Map.of("pk", fromS("owned")), scope.dynamo.getItem(request -> request
                        .tableName(scope.table).key(key("one")).consistentRead(true).projectionExpression("pk")
                        .returnConsumedCapacity(returned)).item());
                yield new Totals(2, 5, 0, 5);
            }
            case "Query" -> {
                seed("one", 2300);
                seed("two", 2300);
                assertEquals(0, scope.dynamo.query(request -> request.tableName(scope.table).indexName(INDEX)
                        .keyConditionExpression("gk = :group").filterExpression("pk = :missing")
                        .expressionAttributeValues(Map.of(":group", fromS("group"), ":missing", fromS("absent")))
                        .returnConsumedCapacity(returned)).count());
                yield new Totals(0, 6, 1, 6);
            }
            case "Scan" -> {
                seed("one", 2300);
                seed("two", 2300);
                assertEquals(0, scope.dynamo.scan(request -> request.tableName(scope.table)
                        .filterExpression("pk = :missing")
                        .expressionAttributeValues(Map.of(":missing", fromS("absent")))
                        .returnConsumedCapacity(returned)).count());
                yield new Totals(1, 6, 0, 6);
            }
            case "BatchWriteItem" -> {
                List<WriteRequest> writes = List.of(write(item("one", 20, true)), write(item("two", 20, false)));
                assertTrue(scope.dynamo.batchWriteItem(request -> request.requestItems(Map.of(scope.table, writes))
                        .returnConsumedCapacity(returned)).unprocessedItems().isEmpty());
                yield new Totals(0, 2, 0, 1);
            }
            case "BatchGetItem" -> {
                seed("one", 5000);
                seed("two", 5000);
                KeysAndAttributes keys = KeysAndAttributes.builder().keys(key("one"), key("two"), key("missing"))
                        .consistentRead(true).projectionExpression("pk, sk").build();
                assertEquals(2, scope.dynamo.batchGetItem(request -> request.requestItems(Map.of(scope.table, keys))
                        .returnConsumedCapacity(returned)).responses().get(scope.table).size());
                yield new Totals(5, 10, 0, 10);
            }
            default -> throw new IllegalArgumentException(operation);
        };
        assertEquals("TOTAL".equals(mode) || "INDEXES".equals(mode), scope.wire.lastResponse().has("ConsumedCapacity"));
        assertConsumption(scope.table, expected);
        scope.assertTableUnchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PutItem", "UpdateItem", "DeleteItem"})
    void failedConditionalWritesAreMeteredFromTheStoredItemWithoutChangingItsPayload(String operation) {
        seed("one", 2500);
        AwsSdkErrors.assertAwsError("ConditionalCheckFailedException", 400, () -> {
            switch (operation) {
                case "PutItem" -> scope.dynamo.putItem(request -> request.tableName(scope.table)
                        .item(item("one", 1, true)).conditionExpression("attribute_not_exists(pk)")
                        .returnConsumedCapacity("INDEXES"));
                case "UpdateItem" -> scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                        .conditionExpression("attribute_not_exists(pk)").updateExpression("SET payload = :small")
                        .expressionAttributeValues(Map.of(":small", fromS("x"))).returnConsumedCapacity("INDEXES"));
                case "DeleteItem" -> scope.dynamo.deleteItem(request -> request.tableName(scope.table).key(key("one"))
                        .conditionExpression("attribute_not_exists(pk)").returnConsumedCapacity("INDEXES"));
                default -> throw new IllegalArgumentException(operation);
            }
        });
        JsonNode errorBody = scope.wire.lastResponse();
        assertFalse(errorBody.has("ConsumedCapacity") || errorBody.has("Item"));
        assertEquals(item("one", 2500, true),
                scope.dynamo.getItem(request -> request.tableName(scope.table).key(key("one"))).item());
        assertConsumption(scope.table, new Totals(0.5, 6, 0, 3));
        scope.assertTableUnchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = {"gsi-identical", "gsi-key-change", "gsi-key-removal", "missing-delete",
            "gsi-scan", "lsi-query", "lsi-scan", "lsi-query-fetch", "multi-batch-write", "multi-batch-get"})
    void tableIndexAndBatchAttributionRemainWithinTheRequestOwner(String operation) {
        String second = scope.table + "-other";
        TableDescription other = operation.startsWith("multi-") ? scope.createActive(request(second)) : null;
        Totals ofSecond = null;
        Totals expected = switch (operation) {
            case "gsi-identical" -> {
                seed("one", 20);
                seed("one", 20);
                yield new Totals(0, 2, 0, 1);
            }
            case "gsi-key-change" -> {
                seed("one", 20);
                scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                        .updateExpression("SET gk = :next").expressionAttributeValues(Map.of(":next", fromS("next"))));
                yield new Totals(0, 2, 0, 3);
            }
            case "gsi-key-removal" -> {
                seed("one", 20);
                scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                        .updateExpression("REMOVE gk"));
                yield new Totals(0, 2, 0, 2);
            }
            case "missing-delete" -> {
                scope.dynamo.deleteItem(request -> request.tableName(scope.table).key(key("absent")));
                yield new Totals(0, 1, 0, 0);
            }
            case "gsi-scan" -> {
                seed("one", 20);
                assertEquals(0, scope.dynamo.scan(request -> request.tableName(scope.table).indexName(INDEX)
                        .filterExpression("pk = :absent")
                        .expressionAttributeValues(Map.of(":absent", fromS("absent")))).count());
                yield new Totals(0, 1, 0.5, 1);
            }
            case "lsi-query", "lsi-scan", "lsi-query-fetch" -> {
                boolean fetch = "lsi-query-fetch".equals(operation);
                Map<String, AttributeValue> stored = item("one", 5000, true);
                stored.put("lk", fromS("order"));
                scope.dynamo.putItem(request -> request.tableName(scope.table).item(stored));
                assertEquals(List.of(fetch ? stored : key("one")), "lsi-scan".equals(operation)
                        ? scope.dynamo.scan(request -> request.tableName(scope.table)
                                .indexName("local").projectionExpression("pk, sk")).items()
                        : scope.dynamo.query(request -> request.tableName(scope.table).indexName("local")
                                .keyConditionExpression("pk = :owner")
                                .expressionAttributeValues(Map.of(":owner", fromS("owned")))
                                .select(fetch ? "ALL_ATTRIBUTES" : "SPECIFIC_ATTRIBUTES")
                                .projectionExpression(fetch ? null : "pk, sk")).items());
                yield new Totals(fetch ? 1.5 : 0.5, 6, 0, 5);
            }
            case "multi-batch-write" -> {
                assertTrue(scope.dynamo.batchWriteItem(request -> request.requestItems(Map.of(
                        scope.table, List.of(write(item("one", 20, true))),
                        second, List.of(write(item("one", 5000, false)))))).unprocessedItems().isEmpty());
                ofSecond = new Totals(0, 5, 0, 0);
                yield new Totals(0, 1, 0, 1);
            }
            case "multi-batch-get" -> {
                seed("one", 20);
                scope.dynamo.putItem(request -> request.tableName(second).item(item("one", 5000, false)));
                KeysAndAttributes selected = KeysAndAttributes.builder().keys(key("one"))
                        .consistentRead(true).projectionExpression("pk, sk").build();
                assertEquals(Map.of(scope.table, List.of(key("one")), second, List.of(key("one"))),
                        scope.dynamo.batchGetItem(request -> request.requestItems(Map.of(
                                scope.table, selected, second, selected))).responses());
                ofSecond = new Totals(2, 5, 0, 0);
                yield new Totals(1, 1, 0, 1);
            }
            default -> throw new IllegalArgumentException(operation);
        };
        scope.assertTableUnchanged();
        assertConsumption(scope.table, expected);
        assertNotPublishedElsewhere(scope.table);
        if (other != null) {
            assertEquals(DynamoDbOwnedScope.configuration(other),
                    DynamoDbOwnedScope.configuration(scope.describe(second)));
            assertConsumption(second, ofSecond);
            assertNotPublishedElsewhere(second);
        }
        for (String metric : List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits")) {
            assertEquals(List.of(), scope.sums(scope.metrics, metric, List.of(dimension("TableName", scope.table),
                    dimension("LocalSecondaryIndexName", "local"))), "LSI consumption shares its table series");
        }
    }

    private void assertNotPublishedElsewhere(String table) {
        try (CloudWatchClient otherAccount = AwsTestClients.create(CloudWatchClient.builder(),
                TestAccounts.randomId(), Region.US_EAST_1);
             CloudWatchClient otherRegion = AwsTestClients.create(CloudWatchClient.builder(),
                     scope.account, Region.US_WEST_2)) {
            for (CloudWatchClient client : List.of(otherAccount, otherRegion)) {
                for (String metric : List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits")) {
                    assertEquals(List.of(), scope.sums(client, metric, DynamoDbOwnedScope.dimensions(table, false)));
                    assertEquals(List.of(), scope.sums(client, metric, DynamoDbOwnedScope.dimensions(table, true)));
                }
            }
        }
    }

    private void assertConsumption(String table, Totals expected) {
        String read = "ConsumedReadCapacityUnits";
        String write = "ConsumedWriteCapacityUnits";
        List<Dimension> ofTable = DynamoDbOwnedScope.dimensions(table, false);
        List<Dimension> ofIndex = DynamoDbOwnedScope.dimensions(table, true);
        await().pollInSameThread().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(200)).untilAsserted(
                () -> assertEquals(expected, new Totals(scope.total(read, ofTable), scope.total(write, ofTable),
                                scope.total(read, ofIndex), scope.total(write, ofIndex)),
                        "Each positive total must come from real SDK item requests"));
        assertEquals(List.of(), scope.sums(scope.metrics, write, List.of(dimension("GlobalSecondaryIndexName", INDEX))),
                "An index-name-only consumption series must not exist");
    }

    private void seed(String sort, int payloadBytes) {
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(item(sort, payloadBytes, true)));
    }

    private static WriteRequest write(Map<String, AttributeValue> item) {
        return WriteRequest.builder().putRequest(put -> put.item(item)).build();
    }

    private static Map<String, AttributeValue> item(String sort, int payloadBytes, boolean indexed) {
        Map<String, AttributeValue> item = new HashMap<>(key(sort));
        item.put("payload", fromS("a".repeat(payloadBytes)));
        if (indexed) {
            item.put("gk", fromS("group"));
        }
        return item;
    }

    private record Totals(double tableRead, double tableWrite, double indexRead, double indexWrite) {}
}
