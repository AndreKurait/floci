package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Condition;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.configuration;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(45)
class DynamoDbLsiFilterSelectionIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("lsi-filter-selection-", "dynamodb-lsi-filter-selection-wire", false);
    private final List<Map<String, AttributeValue>> originalItems =
            List.of(item("first", "keep"), item("second", "drop"));

    static Stream<Arguments> cases() {
        return Stream.of(false, true).flatMap(consistent -> Stream.concat(
                Stream.concat(
                        Stream.of("all", "projection", "legacy-all", "projected", "count")
                                .map(mode -> Arguments.of("Query", "keys", consistent, mode, "flag", -1)),
                        Stream.of(Arguments.of("Query", "included", consistent, "projected", "hidden", -1),
                                Arguments.of("Query", "included", consistent, "projected", "flag", 1),
                                Arguments.of("Query", "included", consistent, "count", "flag", 1))),
                Stream.concat(
                        Stream.of("all", "projection", "legacy-all", "all-none", "projected", "count")
                                .map(mode -> Arguments.of("Scan", "keys", consistent, mode, "flag",
                                        switch (mode) {
                                            case "all", "projection", "legacy-all" -> 1;
                                            default -> 0;
                                        })),
                        Stream.of(Arguments.of("Scan", "included", consistent, "projected", "flag", 1),
                                Arguments.of("Scan", "included", consistent, "count", "flag", 1),
                                Arguments.of("Scan", "included", consistent, "projected", "hidden", 0)))));
    }

    @BeforeEach
    void createOwnedTableWithTwoLargeItemsAndTwoIndexProjections() {
        scope.open(null, false);
        scope.createTable(CreateTableRequest.builder().tableName(scope.table).billingMode("PROVISIONED")
                .attributeDefinitions(attribute -> attribute.attributeName("pk").attributeType("S"),
                        attribute -> attribute.attributeName("sk").attributeType("S"),
                        attribute -> attribute.attributeName("lk").attributeType("S"))
                .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                        key -> key.attributeName("sk").keyType("RANGE"))
                .provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(3L))
                .localSecondaryIndexes(index -> index.indexName("keys")
                        .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                                key -> key.attributeName("lk").keyType("RANGE"))
                        .projection(projection -> projection.projectionType("KEYS_ONLY")),
                        index -> index.indexName("included")
                        .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                                key -> key.attributeName("lk").keyType("RANGE"))
                        .projection(projection -> projection.projectionType("INCLUDE").nonKeyAttributes("flag"))).build());
        originalItems.forEach(item -> scope.dynamo.putItem(request -> request.tableName(scope.table).item(item)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void filtersUseTheSelectedIndexReadPath(String operation, String index, boolean consistent,
                                           String mode, String attribute, int expectedCount) throws IOException {
        scope.observations.put("operation", operation);
        scope.observations.put("index", index);
        scope.observations.put("consistent", consistent);
        scope.observations.put("mode", mode);
        scope.observations.put("filterAttribute", attribute);
        scope.observations.put("expectedCount", expectedCount);
        ReadResult result;
        if ("Query".equals(operation)) {
            result = query(index, consistent, mode, attribute);
        } else {
            result = scan(index, consistent, mode, attribute);
        }
        JsonNode measured = scope.wire.lastResponse();
        scope.observations.put("measuredResponse", measured);
        List<Map<String, AttributeValue>> readback = originalItems.stream().map(item -> scope.dynamo.getItem(request ->
                request.tableName(scope.table).consistentRead(true).key(key(item.get("sk").s()))).item()).toList();
        TableDescription after = scope.describe();
        assertAll("Filter admission or complete returned items, and unchanged whole resource state",
                () -> assertReadResult(result, measured, index, mode, attribute, expectedCount),
                () -> assertEquals(originalItems, readback),
                () -> assertEquals(configuration(scope.initialTable), configuration(after)));
    }

    private ReadResult query(String index, boolean consistent, String mode, String attribute) {
        QueryRequest.Builder request = QueryRequest.builder().tableName(scope.table).indexName(index)
                .consistentRead(consistent).returnConsumedCapacity("INDEXES");
        if ("legacy-all".equals(mode)) {
            request.keyConditions(Map.of("pk", condition("owned")))
                    .queryFilter(Map.of(attribute, condition("keep")));
        } else {
            request.keyConditionExpression("pk = :owner").filterExpression("#filter = :filter")
                    .expressionAttributeNames(Map.of("#filter", attribute))
                    .expressionAttributeValues(Map.of(":owner", value("owned"), ":filter", value("keep")));
        }
        if ("projection".equals(mode)) {
            request.projectionExpression("pk, payload");
        } else {
            request.select(selection(mode));
        }
        try {
            QueryResponse response = scope.dynamo.query(request.build());
            return new ReadResult(response.items(), response.count(), response.scannedCount(),
                    response.lastEvaluatedKey(), null);
        } catch (DynamoDbException failure) {
            return new ReadResult(List.of(), null, null, Map.of(), failure);
        }
    }

    private ReadResult scan(String index, boolean consistent, String mode, String attribute) {
        ScanRequest.Builder request = ScanRequest.builder().tableName(scope.table).indexName(index)
                .consistentRead(consistent).returnConsumedCapacity("INDEXES");
        if ("legacy-all".equals(mode)) {
            request.scanFilter(Map.of(attribute, condition("keep")));
        } else {
            request.filterExpression("#filter = :filter").expressionAttributeNames(Map.of("#filter", attribute))
                    .expressionAttributeValues(Map.of(":filter", value("all-none".equals(mode) ? "absent" : "keep")));
        }
        if ("projection".equals(mode)) {
            request.projectionExpression("pk, payload");
        } else {
            request.select(selection(mode));
        }
        try {
            ScanResponse response = scope.dynamo.scan(request.build());
            return new ReadResult(response.items(), response.count(), response.scannedCount(),
                    response.lastEvaluatedKey(), null);
        } catch (DynamoDbException failure) {
            return new ReadResult(List.of(), null, null, Map.of(), failure);
        }
    }

    private static String selection(String mode) {
        return switch (mode) {
            case "projected" -> "ALL_PROJECTED_ATTRIBUTES";
            case "count" -> "COUNT";
            default -> "ALL_ATTRIBUTES";
        };
    }

    private void assertReadResult(ReadResult result, JsonNode measured, String index,
                                  String mode, String attribute, int expectedCount) {
        if (expectedCount < 0) {
            assertNotNull(result.failure(), "A Query filter cannot read attributes absent from the index projection");
            String message = "One or more parameter values were invalid: Secondary index " + index
                    + " does not project one or more filter attributes: [" + attribute + "]";
            assertAll("Exact typed Query refusal",
                    () -> assertEquals(400, result.failure().statusCode()),
                    () -> assertEquals("ValidationException", result.failure().awsErrorDetails().errorCode()),
                    () -> assertEquals(message, result.failure().awsErrorDetails().errorMessage()),
                    () -> assertFalse(measured.has("Items") || measured.has("ConsumedCapacity")));
            return;
        }
        assertEquals(null, result.failure(), "The selected read path is accepted");
        List<Map<String, AttributeValue>> expected = expectedCount == 0 || "count".equals(mode)
                ? List.of() : List.of(originalItems.getFirst());
        if ("projection".equals(mode)) {
            expected = expected.stream().map(item -> Map.of("pk", item.get("pk"), "payload", item.get("payload")))
                    .toList();
        } else if ("projected".equals(mode)) {
            expected = expected.stream().map(item -> {
                Map<String, AttributeValue> projected = new LinkedHashMap<>(key(item.get("sk").s()));
                projected.put("lk", item.get("lk"));
                if ("included".equals(index)) {
                    projected.put("flag", item.get("flag"));
                }
                return projected;
            }).toList();
        }
        List<Map<String, AttributeValue>> expectedItems = expected;
        assertAll("Full result collection and evaluated count",
                () -> assertEquals(expectedCount, result.count()),
                () -> assertEquals(2, result.scanned()),
                () -> assertTrue(result.lastEvaluatedKey().isEmpty()),
                () -> assertEquals(expectedItems.size(), result.items().size()),
                () -> assertEquals(new HashSet<>(expectedItems), new HashSet<>(result.items())),
                () -> assertEquals(!"count".equals(mode), measured.has("Items")));
    }

    private record ReadResult(List<Map<String, AttributeValue>> items, Integer count, Integer scanned,
                              Map<String, AttributeValue> lastEvaluatedKey, DynamoDbException failure) {}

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
        item.put("hidden", value(flag));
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
