package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Condition;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.configuration;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(45)
class DynamoDbLsiEvaluatedFetchIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("lsi-evaluated-fetch-", "dynamodb-lsi-evaluated-fetch-wire", false);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final List<Map<String, AttributeValue>> originalItems =
            List.of(item("first", "keep"), item("second", "drop"));
    private Instant start;

    static Stream<Arguments> cases() {
        return Stream.of("Query", "Scan").flatMap(operation -> Stream.of(false, true).flatMap(consistent ->
                Stream.of("all", "all-filter-keep", "all-filter-none", "legacy-filter-keep", "projection-filter-keep")
                        .map(mode -> Arguments.of(operation, consistent, mode))));
    }

    @BeforeEach
    void createOwnedTableWithTwoLargeItemsAndAnIncludeIndex() {
        scope.open(null, false);
        start = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 60 * 60 - 60);
        scope.createTable(CreateTableRequest.builder().tableName(scope.table).billingMode("PROVISIONED")
                .attributeDefinitions(attribute -> attribute.attributeName("pk").attributeType("S"),
                        attribute -> attribute.attributeName("sk").attributeType("S"),
                        attribute -> attribute.attributeName("lk").attributeType("S"))
                .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                        key -> key.attributeName("sk").keyType("RANGE"))
                .provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(3L))
                .localSecondaryIndexes(index -> index.indexName("included")
                        .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                                key -> key.attributeName("lk").keyType("RANGE"))
                        .projection(projection -> projection.projectionType("INCLUDE").nonKeyAttributes("flag"))).build());
        originalItems.forEach(item -> scope.dynamo.putItem(request -> request.tableName(scope.table).item(item)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void everyEvaluatedBaseItemIsChargedBeforeFiltering(String operation, boolean consistent, String mode)
            throws IOException {
        scope.observations.put("operation", operation);
        scope.observations.put("consistent", consistent);
        scope.observations.put("mode", mode);
        boolean legacy = mode.startsWith("legacy");
        boolean filtered = mode.contains("filter");
        boolean projected = mode.startsWith("projection");
        String expectedFlag = mode.endsWith("none") ? "absent" : "keep";
        List<Map<String, AttributeValue>> returned;
        int count;
        int scanned;
        if ("Query".equals(operation)) {
            QueryRequest.Builder request = QueryRequest.builder().tableName(scope.table).indexName("included")
                    .consistentRead(consistent).returnConsumedCapacity("INDEXES");
            if (legacy) {
                request.keyConditions(Map.of("pk", condition("owned"))).queryFilter(Map.of("flag", condition("keep")));
            } else {
                Map<String, AttributeValue> values = new LinkedHashMap<>(Map.of(":owner", value("owned")));
                request.keyConditionExpression("pk = :owner");
                if (filtered) {
                    values.put(":filter", value(expectedFlag));
                    request.filterExpression("#flag = :filter").expressionAttributeNames(Map.of("#flag", "flag"));
                }
                request.expressionAttributeValues(values);
            }
            if (projected) {
                request.projectionExpression("pk, payload");
            } else {
                request.select("ALL_ATTRIBUTES");
            }
            QueryResponse response = scope.dynamo.query(request.build());
            returned = response.items();
            count = response.count();
            scanned = response.scannedCount();
            assertTrue(response.lastEvaluatedKey().isEmpty());
        } else {
            ScanRequest.Builder request = ScanRequest.builder().tableName(scope.table).indexName("included")
                    .consistentRead(consistent).returnConsumedCapacity("INDEXES");
            if (legacy) {
                request.scanFilter(Map.of("flag", condition("keep")));
            } else if (filtered) {
                request.filterExpression("#flag = :filter").expressionAttributeNames(Map.of("#flag", "flag"))
                        .expressionAttributeValues(Map.of(":filter", value(expectedFlag)));
            }
            if (projected) {
                request.projectionExpression("pk, payload");
            } else {
                request.select("ALL_ATTRIBUTES");
            }
            ScanResponse response = scope.dynamo.scan(request.build());
            returned = response.items();
            count = response.count();
            scanned = response.scannedCount();
            assertTrue(response.lastEvaluatedKey().isEmpty());
        }
        JsonNode measured = scope.wire.lastResponse();
        scope.observations.put("measuredResponse", measured);
        // Independent strong GetItem readbacks each cost 2 RCU for a known 5 KB item.
        List<Map<String, AttributeValue>> readback = originalItems.stream().map(item -> scope.dynamo.getItem(request ->
                request.tableName(scope.table).consistentRead(true).key(key(item.get("sk").s()))).item()).toList();
        TableDescription after = scope.describe();
        int expectedCount = mode.endsWith("none") ? 0 : filtered ? 1 : 2;
        List<Map<String, AttributeValue>> expectedItems = originalItems.subList(0, expectedCount);
        if (projected) {
            expectedItems = expectedItems.stream()
                    .map(item -> Map.of("pk", item.get("pk"), "payload", item.get("payload"))).toList();
        }
        List<Map<String, AttributeValue>> selectedItems = expectedItems;
        double indexUnits = consistent ? 1 : 0.5;
        double fetchedUnits = consistent ? 4 : 2;
        double measuredUnits = indexUnits + fetchedUnits;
        double expectedReadSum = measuredUnits + 4;
        JsonNode expectedCapacity = MAPPER.valueToTree(Map.of("TableName", scope.table, "CapacityUnits", measuredUnits,
                "Table", Map.of("CapacityUnits", fetchedUnits),
                "LocalSecondaryIndexes", Map.of("included", Map.of("CapacityUnits", indexUnits))));
        scope.observations.put("expectedMeasuredCapacity", expectedCapacity);
        scope.observations.put("expectedReadSumIncludingReadback", expectedReadSum);
        assertAll("Full evaluated fetch charge, actual items, native request metrics and unchanged configuration",
                () -> assertEquals(expectedCapacity, measured.path("ConsumedCapacity")),
                () -> assertEquals(2, scanned),
                () -> assertEquals(expectedCount, count),
                () -> assertEquals(selectedItems.size(), returned.size()),
                () -> assertEquals(new HashSet<>(selectedItems), new HashSet<>(returned)),
                () -> assertEquals(originalItems, readback),
                () -> assertEquals(configuration(scope.initialTable), configuration(after)),
                () -> await().atMost(Duration.ofSeconds(2)).pollInSameThread().pollInterval(Duration.ofMillis(200))
                        .untilAsserted(() -> {
                            double actual = scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB")
                                            .metricName("ConsumedReadCapacityUnits").dimensions(
                                                    Dimension.builder().name("TableName").value(scope.table).build())
                                            .startTime(start).endTime(Instant.now().plusSeconds(60))
                                            .period(60).statisticsWithStrings("Sum"))
                                    .datapoints().stream().mapToDouble(point -> point.sum()).sum();
                            scope.observations.put("observedReadSumIncludingReadback", actual);
                            assertEquals(expectedReadSum, actual);
                        }),
                () -> assertTrue(scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB")
                                .metricName("ConsumedReadCapacityUnits").dimensions(
                                        Dimension.builder().name("TableName").value(scope.table).build(),
                                        Dimension.builder().name("LocalSecondaryIndexName").value("included").build())
                                .startTime(start).endTime(Instant.now().plusSeconds(60))
                                .period(60).statisticsWithStrings("Sum"))
                        .datapoints().isEmpty(), "LSI cost belongs to the table's consumption series"));
    }

    private static Condition condition(String text) {
        return Condition.builder().comparisonOperator("EQ").attributeValueList(value(text)).build();
    }

    private static Map<String, AttributeValue> key(String sort) {
        return Map.of("pk", value("owned"), "sk", value(sort));
    }

    private static Map<String, AttributeValue> item(String sort, String flag) {
        Map<String, AttributeValue> item = new LinkedHashMap<>(key(sort));
        item.put("lk", value(sort));
        item.put("flag", value(flag));
        item.put("payload", value("x".repeat(5000)));
        return item;
    }

    private static AttributeValue value(String text) {
        return AttributeValue.builder().s(text).build();
    }

    @AfterEach
    void removeOwnedTablesThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
