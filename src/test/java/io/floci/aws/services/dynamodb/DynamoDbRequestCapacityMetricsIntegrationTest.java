package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStatisticsResponse;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.PutRequest;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.configuration;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(45)
class DynamoDbRequestCapacityMetricsIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("request-capacity-", "dynamodb-request-capacity-wire", false);
    private Instant start;

    @BeforeEach
    void createOwnedProvisionedTableAndIndex() {
        scope.open(null, false);
        start = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 60 * 60 - 60);
        scope.createTable(CreateTableRequest.builder().tableName(scope.table)
                .attributeDefinitions(attribute -> attribute.attributeName("pk").attributeType("S"),
                        attribute -> attribute.attributeName("sk").attributeType("S"),
                        attribute -> attribute.attributeName("gk").attributeType("S"))
                .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                        key -> key.attributeName("sk").keyType("RANGE"))
                .billingMode("PROVISIONED")
                .provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(3L))
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName(INDEX)
                        .keySchema(key -> key.attributeName("gk").keyType("HASH"))
                        .projection(projection -> projection.projectionType("ALL"))
                        .provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(3L))
                        .build()).build());
    }

    private static Stream<Arguments> ordinaryRequests() {
        return Stream.of("PutItem", "UpdateItem", "DeleteItem", "GetItem", "Query", "Scan",
                        "BatchWriteItem", "BatchGetItem")
                .flatMap(operation -> Stream.of("OMITTED", "NONE", "TOTAL", "INDEXES")
                        .map(mode -> Arguments.of(operation, mode)));
    }

    @ParameterizedTest
    @MethodSource("ordinaryRequests")
    void realRequestsPublishTheIndependentlyCalculatedTableAndIndexConsumption(String operation, String mode)
            throws IOException {
        scope.observations.put("operation", operation);
        scope.observations.put("returnConsumedCapacity", mode);
        String returned = "OMITTED".equals(mode) ? null : mode;
        Totals expected = switch (operation) {
            case "PutItem" -> {
                scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("one", 20, true))
                        .returnConsumedCapacity(returned));
                yield new Totals(0, 1, 0, 1);
            }
            case "UpdateItem" -> {
                seed("one", 20, true);
                scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                        .updateExpression("SET payload = :replacement")
                        .expressionAttributeValues(Map.of(":replacement", value("b".repeat(100))))
                        .returnConsumedCapacity(returned));
                yield new Totals(0, 2, 0, 2);
            }
            case "DeleteItem" -> {
                seed("one", 20, true);
                scope.dynamo.deleteItem(request -> request.tableName(scope.table).key(key("one"))
                        .returnConsumedCapacity(returned));
                yield new Totals(0, 2, 0, 2);
            }
            case "GetItem" -> {
                seed("one", 5000, true);
                assertEquals(Map.of("pk", value("owned")), scope.dynamo.getItem(request -> request.tableName(scope.table)
                        .key(key("one")).consistentRead(true).projectionExpression("pk")
                        .returnConsumedCapacity(returned)).item());
                yield new Totals(2, 5, 0, 5);
            }
            case "Query" -> {
                seed("one", 2300, true);
                seed("two", 2300, true);
                assertEquals(0, scope.dynamo.query(request -> request.tableName(scope.table).indexName(INDEX)
                        .keyConditionExpression("gk = :group").filterExpression("pk = :missing")
                        .expressionAttributeValues(Map.of(":group", value("group"), ":missing", value("absent")))
                        .returnConsumedCapacity(returned)).count());
                yield new Totals(0, 6, 1, 6);
            }
            case "Scan" -> {
                seed("one", 2300, true);
                seed("two", 2300, true);
                assertEquals(0, scope.dynamo.scan(request -> request.tableName(scope.table).filterExpression("pk = :missing")
                        .expressionAttributeValues(Map.of(":missing", value("absent")))
                        .returnConsumedCapacity(returned)).count());
                yield new Totals(1, 6, 0, 6);
            }
            case "BatchWriteItem" -> {
                List<WriteRequest> writes = List.of(
                        WriteRequest.builder().putRequest(PutRequest.builder().item(item("one", 20, true)).build()).build(),
                        WriteRequest.builder().putRequest(PutRequest.builder().item(item("two", 20, false)).build()).build());
                assertTrue(scope.dynamo.batchWriteItem(request -> request.requestItems(Map.of(scope.table, writes))
                        .returnConsumedCapacity(returned)).unprocessedItems().isEmpty());
                yield new Totals(0, 2, 0, 1);
            }
            case "BatchGetItem" -> {
                seed("one", 5000, true);
                seed("two", 5000, true);
                KeysAndAttributes keys = KeysAndAttributes.builder().keys(key("one"), key("two"), key("missing"))
                        .consistentRead(true).projectionExpression("pk, sk").build();
                assertEquals(2, scope.dynamo.batchGetItem(request -> request.requestItems(Map.of(scope.table, keys))
                        .returnConsumedCapacity(returned)).responses().get(scope.table).size());
                yield new Totals(5, 10, 0, 10);
            }
            default -> throw new IllegalArgumentException(operation);
        };
        JsonNode requestResponse = scope.wire.lastResponse();
        scope.observations.put("measuredResponse", requestResponse);
        scope.observations.put("expected", expected);
        assertEquals(!"OMITTED".equals(mode) && !"NONE".equals(mode), requestResponse.has("ConsumedCapacity"));
        assertConsumption(expected);
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()),
                "Request metering must not change table configuration");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PutItem", "UpdateItem", "DeleteItem"})
    void failedConditionalWritesAreMeteredFromTheStoredItemWithoutChangingItsPayload(String operation)
            throws IOException {
        scope.observations.put("operation", operation + "-conditional-refusal");
        Map<String, AttributeValue> stored = item("one", 2500, true);
        seed("one", 2500, true);
        ConditionalCheckFailedException refusal = assertThrows(ConditionalCheckFailedException.class, () -> {
            switch (operation) {
                case "PutItem" -> scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("one", 1, true))
                        .conditionExpression("attribute_not_exists(pk)").returnConsumedCapacity("INDEXES"));
                case "UpdateItem" -> scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                        .conditionExpression("attribute_not_exists(pk)").updateExpression("SET payload = :small")
                        .expressionAttributeValues(Map.of(":small", value("x"))).returnConsumedCapacity("INDEXES"));
                case "DeleteItem" -> scope.dynamo.deleteItem(request -> request.tableName(scope.table).key(key("one"))
                        .conditionExpression("attribute_not_exists(pk)").returnConsumedCapacity("INDEXES"));
                default -> throw new IllegalArgumentException(operation);
            }
        });
        JsonNode errorBody = scope.wire.lastResponse();
        scope.observations.put("refusal", errorBody);
        assertAll(() -> assertEquals(400, refusal.statusCode()),
                () -> assertEquals("ConditionalCheckFailedException", refusal.awsErrorDetails().errorCode()),
                () -> assertFalse(errorBody.has("ConsumedCapacity")),
                () -> assertFalse(errorBody.has("Item")));
        assertEquals(stored, scope.dynamo.getItem(request -> request.tableName(scope.table).key(key("one"))).item());
        Totals expected = new Totals(0.5, 6, 0, 3);
        scope.observations.put("expected", expected);
        assertConsumption(expected);
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()));
    }

    private void assertConsumption(Totals expected) {
        await().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
            Totals actual = new Totals(sum("ConsumedReadCapacityUnits", false),
                    sum("ConsumedWriteCapacityUnits", false), sum("ConsumedReadCapacityUnits", true),
                    sum("ConsumedWriteCapacityUnits", true));
            scope.observations.put("observed", actual);
            assertEquals(expected, actual, "Each positive total must come from real SDK item requests");
        });
        assertTrue(scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB")
                .metricName("ConsumedWriteCapacityUnits").dimensions(Dimension.builder()
                        .name("GlobalSecondaryIndexName").value(INDEX).build())
                .startTime(start).endTime(Instant.now().plusSeconds(60)).period(60).statisticsWithStrings("Sum"))
                .datapoints().isEmpty(), "An index-name-only consumption series must not exist");
    }

    private double sum(String metric, boolean index) {
        GetMetricStatisticsResponse response = scope.metrics.getMetricStatistics(request -> request
                .namespace("AWS/DynamoDB").metricName(metric).dimensions(scope.dimensions(index))
                .startTime(start).endTime(Instant.now().plusSeconds(60)).period(60).statisticsWithStrings("Sum"));
        return response.datapoints().stream().mapToDouble(point -> point.sum()).sum();
    }

    private void seed(String sort, int payloadBytes, boolean indexed) {
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(item(sort, payloadBytes, indexed)));
    }

    private static Map<String, AttributeValue> key(String sort) {
        return Map.of("pk", value("owned"), "sk", value(sort));
    }

    private static Map<String, AttributeValue> item(String sort, int payloadBytes, boolean indexed) {
        Map<String, AttributeValue> item = new LinkedHashMap<>(key(sort));
        item.put("payload", value("a".repeat(payloadBytes)));
        if (indexed) {
            item.put("gk", value("group"));
        }
        return item;
    }

    private static AttributeValue value(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private record Totals(double tableRead, double tableWrite, double indexRead, double indexWrite) {}

    @AfterEach
    void removeOwnedTablesThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
