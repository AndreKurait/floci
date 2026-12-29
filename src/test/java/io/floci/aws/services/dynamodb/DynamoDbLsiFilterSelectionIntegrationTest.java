package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Condition;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.dimension;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.key;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static software.amazon.awssdk.services.dynamodb.model.AttributeValue.fromS;

/** What a filter may name in a read of a local index, what the read returns and what it is charged. */
@QuarkusTest
@Timeout(45)
class DynamoDbLsiFilterSelectionIntegrationTest {
    @RegisterExtension
    final DynamoDbOwnedScope scope = new DynamoDbOwnedScope("lsi-filter-selection-");

    private final List<Map<String, AttributeValue>> originalItems =
            List.of(item("first", "keep"), item("second", "drop"));

    @BeforeEach
    void createOwnedTableWithTwoLargeItemsAndTwoIndexProjections() {
        scope.createTable(CreateTableRequest.builder().tableName(scope.table).billingMode("PROVISIONED")
                .attributeDefinitions(DynamoDbOwnedScope.attributes("pk", "sk", "lk"))
                .keySchema(DynamoDbOwnedScope.keys("pk", "sk")).provisionedThroughput(DynamoDbOwnedScope.units(3, 3))
                .localSecondaryIndexes(DynamoDbOwnedScope.localIndex("keys"),
                        DynamoDbOwnedScope.localIndex("included", "flag")).build());
        originalItems.forEach(item -> scope.dynamo.putItem(request -> request.tableName(scope.table).item(item)));
    }

    static Stream<Arguments> refusedFilters() {
        return Stream.of(false, true).flatMap(consistent -> Stream.concat(
                Stream.of("all", "projection", "legacy-all", "projected", "count")
                        .map(mode -> Arguments.of("keys", consistent, mode, "flag")),
                Stream.of(Arguments.of("included", consistent, "projected", "hidden"))));
    }

    @ParameterizedTest
    @MethodSource("refusedFilters")
    void aQueryFilterCannotReadAttributesAbsentFromTheIndex(String index, boolean consistent,
                                                           String mode, String attribute) {
        AwsSdkErrors.assertAwsError("ValidationException", 400,
                "One or more parameter values were invalid: Secondary index " + index
                        + " does not project one or more filter attributes: [" + attribute + "]",
                () -> query(index, consistent, mode, attribute));
        JsonNode answer = scope.wire.lastResponse();
        assertFalse(answer.has("Items") || answer.has("ConsumedCapacity"));
        assertItemsAndTableUnchanged();
    }

    static Stream<Arguments> reads() {
        return Stream.of(false, true).flatMap(consistent -> Stream.of(
                Arguments.of("Query", "included", consistent, "projected", "flag", 1),
                Arguments.of("Query", "included", consistent, "count", "flag", 1),
                Arguments.of("Scan", "keys", consistent, "all", "flag", 1),
                Arguments.of("Scan", "keys", consistent, "projection", "flag", 1),
                Arguments.of("Scan", "keys", consistent, "legacy-all", "flag", 1),
                Arguments.of("Scan", "keys", consistent, "all-none", "flag", 0),
                Arguments.of("Scan", "keys", consistent, "projected", "flag", 0),
                Arguments.of("Scan", "keys", consistent, "count", "flag", 0),
                Arguments.of("Scan", "included", consistent, "projected", "flag", 1),
                Arguments.of("Scan", "included", consistent, "count", "flag", 1),
                Arguments.of("Scan", "included", consistent, "projected", "hidden", 0)));
    }

    @ParameterizedTest
    @MethodSource("reads")
    void filtersUseTheSelectedIndexReadPath(String operation, String index, boolean consistent,
                                           String mode, String attribute, int expectedCount) {
        assertRead(read(operation, index, consistent, mode, attribute), index, mode, expectedCount);
        assertEquals(!"count".equals(mode), scope.wire.lastResponse().has("Items"));
        assertItemsAndTableUnchanged();
    }

    static Stream<Arguments> fetches() {
        return Stream.of("Query", "Scan").flatMap(operation -> Stream.of(false, true).flatMap(consistent ->
                Stream.of(Arguments.of(operation, consistent, "unfiltered", 2),
                        Arguments.of(operation, consistent, "all", 1),
                        Arguments.of(operation, consistent, "all-none", 0),
                        Arguments.of(operation, consistent, "legacy-all", 1),
                        Arguments.of(operation, consistent, "projection", 1))));
    }

    @ParameterizedTest
    @MethodSource("fetches")
    void everyEvaluatedBaseItemIsChargedBeforeFiltering(String operation, boolean consistent,
                                                       String mode, int expectedCount) {
        assertRead(read(operation, "included", consistent, mode, "flag"), "included", mode, expectedCount);
        double indexUnits = consistent ? 1 : 0.5;
        double fetchedUnits = consistent ? 4 : 2;
        assertEquals(JacksonConfig.jsonMapper().valueToTree(Map.of("TableName", scope.table,
                        "CapacityUnits", indexUnits + fetchedUnits, "Table", Map.of("CapacityUnits", fetchedUnits),
                        "LocalSecondaryIndexes", Map.of("included", Map.of("CapacityUnits", indexUnits)))),
                scope.wire.lastResponse().path("ConsumedCapacity"));
        // Each of the two strong reads costs 2 units for its known 5 KB item.
        assertItemsAndTableUnchanged();
        await().atMost(Duration.ofSeconds(2)).pollInSameThread().pollInterval(Duration.ofMillis(200)).untilAsserted(
                () -> assertEquals(indexUnits + fetchedUnits + 4,
                        scope.total("ConsumedReadCapacityUnits", scope.dimensions(false))));
        assertEquals(List.of(), scope.sums(scope.metrics, "ConsumedReadCapacityUnits", List.of(
                dimension("TableName", scope.table), dimension("LocalSecondaryIndexName", "included"))),
                "LSI cost belongs to the table's consumption series");
    }

    private ReadResult read(String operation, String index, boolean consistent, String mode, String attribute) {
        if ("Query".equals(operation)) {
            QueryResponse read = query(index, consistent, mode, attribute);
            return new ReadResult(read.items(), read.count(), read.scannedCount(), read.lastEvaluatedKey());
        }
        ScanRequest.Builder request = ScanRequest.builder().tableName(scope.table).indexName(index)
                .consistentRead(consistent).returnConsumedCapacity("INDEXES")
                .select(selection(mode)).projectionExpression(projection(mode));
        if ("legacy-all".equals(mode)) {
            request.scanFilter(Map.of(attribute, condition("keep")));
        } else if (!"unfiltered".equals(mode)) {
            request.filterExpression("#filter = :filter").expressionAttributeNames(Map.of("#filter", attribute))
                    .expressionAttributeValues(Map.of(":filter", fromS("all-none".equals(mode) ? "absent" : "keep")));
        }
        ScanResponse read = scope.dynamo.scan(request.build());
        return new ReadResult(read.items(), read.count(), read.scannedCount(), read.lastEvaluatedKey());
    }

    private QueryResponse query(String index, boolean consistent, String mode, String attribute) {
        QueryRequest.Builder request = QueryRequest.builder().tableName(scope.table).indexName(index)
                .consistentRead(consistent).returnConsumedCapacity("INDEXES")
                .select(selection(mode)).projectionExpression(projection(mode));
        if ("legacy-all".equals(mode)) {
            request.keyConditions(Map.of("pk", condition("owned"))).queryFilter(Map.of(attribute, condition("keep")));
        } else if ("unfiltered".equals(mode)) {
            request.keyConditionExpression("pk = :owner").expressionAttributeValues(Map.of(":owner", fromS("owned")));
        } else {
            request.keyConditionExpression("pk = :owner").filterExpression("#filter = :filter")
                    .expressionAttributeNames(Map.of("#filter", attribute))
                    .expressionAttributeValues(Map.of(":owner", fromS("owned"),
                            ":filter", fromS("all-none".equals(mode) ? "absent" : "keep")));
        }
        return scope.dynamo.query(request.build());
    }

    private static String selection(String mode) {
        return switch (mode) {
            case "projection" -> null;
            case "projected" -> "ALL_PROJECTED_ATTRIBUTES";
            case "count" -> "COUNT";
            default -> "ALL_ATTRIBUTES";
        };
    }

    private static String projection(String mode) {
        return "projection".equals(mode) ? "pk, payload" : null;
    }

    private void assertRead(ReadResult result, String index, String mode, int expectedCount) {
        Set<String> selected = switch (mode) {
            case "projection" -> Set.of("pk", "payload");
            case "projected" -> "included".equals(index) ? Set.of("pk", "sk", "lk", "flag") : Set.of("pk", "sk", "lk");
            default -> originalItems.getFirst().keySet();
        };
        Set<Map<String, AttributeValue>> expected = new HashSet<>();
        for (Map<String, AttributeValue> item : originalItems.subList(0, "count".equals(mode) ? 0 : expectedCount)) {
            Map<String, AttributeValue> returned = new HashMap<>(item);
            returned.keySet().retainAll(selected);
            expected.add(returned);
        }
        assertEquals(expectedCount, result.count());
        assertEquals(2, result.scanned());
        assertTrue(result.lastEvaluatedKey().isEmpty());
        assertEquals(expected.size(), result.items().size());
        assertEquals(expected, new HashSet<>(result.items()));
    }

    private void assertItemsAndTableUnchanged() {
        assertEquals(originalItems, originalItems.stream().map(item -> scope.dynamo.getItem(request ->
                request.tableName(scope.table).consistentRead(true).key(key(item.get("sk").s()))).item()).toList());
        scope.assertTableUnchanged();
    }

    private record ReadResult(List<Map<String, AttributeValue>> items, Integer count, Integer scanned,
                              Map<String, AttributeValue> lastEvaluatedKey) {}

    private static Condition condition(String text) {
        return Condition.builder().comparisonOperator("EQ").attributeValueList(fromS(text)).build();
    }

    private static Map<String, AttributeValue> item(String sort, String flag) {
        Map<String, AttributeValue> item = new HashMap<>(key(sort));
        item.putAll(Map.of("lk", fromS(sort), "flag", fromS(flag), "hidden", fromS(flag),
                "payload", fromS("x".repeat(5000))));
        return item;
    }
}
