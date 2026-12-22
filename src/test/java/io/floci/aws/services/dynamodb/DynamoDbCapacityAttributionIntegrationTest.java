package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStatisticsResponse;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.PutRequest;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.configuration;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(45)
class DynamoDbCapacityAttributionIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("capacity-attribution-", "dynamodb-capacity-attribution-wire", false);
    private Instant start;

    @BeforeEach
    void createOwnedProvisionedTableAndIndex() {
        scope.open(null, false);
        start = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 60 * 60 - 60);
        createProvisionedTable(scope.table);
    }

    private void createProvisionedTable(String selected) {
        CreateTableRequest request = CreateTableRequest.builder().tableName(selected)
                .attributeDefinitions(attribute -> attribute.attributeName("pk").attributeType("S"),
                        attribute -> attribute.attributeName("sk").attributeType("S"),
                        attribute -> attribute.attributeName("gk").attributeType("S"),
                        attribute -> attribute.attributeName("lk").attributeType("S"))
                .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                        key -> key.attributeName("sk").keyType("RANGE"))
                .billingMode("PROVISIONED")
                .provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(3L))
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName(INDEX)
                        .keySchema(key -> key.attributeName("gk").keyType("HASH"))
                        .projection(projection -> projection.projectionType("ALL"))
                        .provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(3L))
                        .build())
                .localSecondaryIndexes(index -> index.indexName("local")
                        .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                                key -> key.attributeName("lk").keyType("RANGE"))
                        .projection(projection -> projection.projectionType("KEYS_ONLY")))
                .build();
        if (selected.equals(scope.table)) {
            scope.createTable(request);
        } else {
            scope.observations.put("otherTable", selected);
            scope.createOtherTable(request);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gsi-identical", "gsi-key-change", "gsi-key-removal", "missing-delete",
            "gsi-scan", "lsi-query", "lsi-scan", "lsi-query-fetch", "multi-batch-write", "multi-batch-get"})
    void tableIndexAndBatchAttributionRemainWithinTheRequestOwner(String operation) throws IOException {
        scope.observations.put("operation", operation);
        Map<String, Totals> expected = new LinkedHashMap<>();
        switch (operation) {
            case "gsi-identical", "gsi-key-change", "gsi-key-removal" -> {
                seed("one", 20, true);
                if ("gsi-identical".equals(operation)) {
                    scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("one", 20, true)));
                } else if ("gsi-key-change".equals(operation)) {
                    scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                            .updateExpression("SET gk = :next")
                            .expressionAttributeValues(Map.of(":next", value("next"))));
                } else {
                    scope.dynamo.updateItem(request -> request.tableName(scope.table).key(key("one"))
                            .updateExpression("REMOVE gk"));
                }
                expected.put(scope.table, new Totals(0, 2, 0, switch (operation) {
                    case "gsi-identical" -> 1;
                    case "gsi-key-change" -> 3;
                    default -> 2;
                }));
            }
            case "missing-delete" -> {
                scope.dynamo.deleteItem(request -> request.tableName(scope.table).key(key("absent")));
                expected.put(scope.table, new Totals(0, 1, 0, 0));
            }
            case "gsi-scan" -> {
                seed("one", 20, true);
                assertEquals(0, scope.dynamo.scan(request -> request.tableName(scope.table).indexName(INDEX)
                        .filterExpression("pk = :absent")
                        .expressionAttributeValues(Map.of(":absent", value("absent")))).count());
                expected.put(scope.table, new Totals(0, 1, 0.5, 1));
            }
            case "lsi-query", "lsi-scan", "lsi-query-fetch" -> {
                Map<String, AttributeValue> stored = item("one", 5000, true);
                stored.put("lk", value("order"));
                scope.dynamo.putItem(request -> request.tableName(scope.table).item(stored));
                if ("lsi-scan".equals(operation)) {
                    assertEquals(List.of(key("one")), scope.dynamo.scan(request -> request.tableName(scope.table)
                            .indexName("local").projectionExpression("pk, sk")).items());
                } else {
                    boolean fetch = "lsi-query-fetch".equals(operation);
                    assertEquals(List.of(fetch ? stored : key("one")),
                            scope.dynamo.query(request -> request.tableName(scope.table).indexName("local")
                                    .keyConditionExpression("pk = :owner")
                                    .expressionAttributeValues(Map.of(":owner", value("owned")))
                                    .select(fetch ? "ALL_ATTRIBUTES" : "SPECIFIC_ATTRIBUTES")
                                    .projectionExpression(fetch ? null : "pk, sk")).items());
                }
                expected.put(scope.table, new Totals("lsi-query-fetch".equals(operation) ? 1.5 : 0.5, 6, 0, 5));
            }
            case "multi-batch-write", "multi-batch-get" -> {
                String second = scope.table + "-other";
                createProvisionedTable(second);
                if ("multi-batch-write".equals(operation)) {
                    assertTrue(scope.dynamo.batchWriteItem(request -> request.requestItems(Map.of(
                            scope.table, List.of(write(item("one", 20, true))),
                            second, List.of(write(item("one", 5000, false))))))
                            .unprocessedItems().isEmpty());
                } else {
                    seed("one", 20, true);
                    scope.dynamo.putItem(request -> request.tableName(second).item(item("one", 5000, false)));
                    KeysAndAttributes selected = KeysAndAttributes.builder().keys(key("one"))
                            .consistentRead(true).projectionExpression("pk, sk").build();
                    assertEquals(Map.of(scope.table, List.of(key("one")), second, List.of(key("one"))),
                            scope.dynamo.batchGetItem(request -> request.requestItems(Map.of(
                                    scope.table, selected, second, selected))).responses());
                }
                boolean read = "multi-batch-get".equals(operation);
                expected.put(scope.table, new Totals(read ? 1 : 0, 1, 0, 1));
                expected.put(second, new Totals(read ? 2 : 0, 5, 0, 0));
            }
            default -> throw new IllegalArgumentException(operation);
        }
        scope.observations.put("measuredResponse", scope.wire.lastResponse());
        scope.observations.put("expected", expected);
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()));
        scope.otherTables().forEach((name, initial) ->
                assertEquals(configuration(initial), configuration(scope.describe(name))));
        expected.forEach(this::assertConsumption);
        try (CloudWatchClient otherAccount = scope.client(CloudWatchClient.builder(),
                Long.toString(Long.parseLong(scope.account) + 1), Region.US_EAST_1);
             CloudWatchClient otherRegion = scope.client(CloudWatchClient.builder(), scope.account, Region.US_WEST_2)) {
            for (String selected : expected.keySet()) {
                for (String metric : List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits")) {
                    for (boolean index : List.of(false, true)) {
                        assertTrue(statistics(otherAccount, selected, metric, index).datapoints().isEmpty());
                        assertTrue(statistics(otherRegion, selected, metric, index).datapoints().isEmpty());
                    }
                }
            }
        }
        for (String metric : List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits")) {
            assertTrue(scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB")
                    .metricName(metric).dimensions(
                            Dimension.builder().name("TableName").value(scope.table).build(),
                            Dimension.builder().name("LocalSecondaryIndexName").value("local").build())
                    .startTime(start).endTime(Instant.now().plusSeconds(60)).period(60).statisticsWithStrings("Sum"))
                    .datapoints().isEmpty(), "LSI consumption shares its table series");
        }
    }

    private static WriteRequest write(Map<String, AttributeValue> item) {
        return WriteRequest.builder().putRequest(PutRequest.builder().item(item).build()).build();
    }

    private void assertConsumption(String selected, Totals expected) {
        await().pollInSameThread().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
            Totals actual = new Totals(sum(selected, "ConsumedReadCapacityUnits", false),
                    sum(selected, "ConsumedWriteCapacityUnits", false), sum(selected, "ConsumedReadCapacityUnits", true),
                    sum(selected, "ConsumedWriteCapacityUnits", true));
            scope.observations.put("observed-" + selected, actual);
            assertEquals(expected, actual, "Each positive total must come from real SDK item requests");
        });
        assertTrue(scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB")
                .metricName("ConsumedWriteCapacityUnits").dimensions(Dimension.builder()
                        .name("GlobalSecondaryIndexName").value(INDEX).build())
                .startTime(start).endTime(Instant.now().plusSeconds(60)).period(60).statisticsWithStrings("Sum"))
                .datapoints().isEmpty(), "An index-name-only consumption series must not exist");
    }

    private double sum(String selected, String metric, boolean index) {
        return statistics(scope.metrics, selected, metric, index).datapoints().stream()
                .mapToDouble(point -> point.sum()).sum();
    }

    private GetMetricStatisticsResponse statistics(CloudWatchClient client, String selected, String metric, boolean index) {
        return client.getMetricStatistics(request -> request
                .namespace("AWS/DynamoDB").metricName(metric).dimensions(scope.dimensions(selected, index))
                .startTime(start).endTime(Instant.now().plusSeconds(60)).period(60).statisticsWithStrings("Sum"));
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
