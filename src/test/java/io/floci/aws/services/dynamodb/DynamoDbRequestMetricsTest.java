package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricIdentity;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.dynamodb.backend.DynamoDbBackendLifecycle;
import io.floci.aws.services.dynamodb.backend.DynamoDbLocalBackend;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The metrics of requests by the names and dimensions that the DynamoDB developer guide gives them. */
class DynamoDbRequestMetricsTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    /** Its ended minute is no multiple of five, so no quotas are due. */
    private static final Instant TICK = Instant.parse("2026-12-24T08:02:01Z");

    private final DynamoDbService tables = mock(DynamoDbService.class);
    private final CloudWatchMetricsService cloudWatch = new CloudWatchMetricsService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));
    private final DynamoDbRequestMetrics metrics = metrics(mock(NativeDynamoDbBackend.class));

    @Test
    void successfulRequestsCountByTableAndOperation() throws Exception {
        serve("GetItem", "{'TableName': 'orders'}", "{}");
        serve("GetItem", "{'TableName': 'arn:aws:dynamodb:eu-west-1:111122223333:table/orders'}", "{}");
        serve("PutItem", "{'TableName': 'orders'}", "{}");

        assertEquals(Set.of("SuccessfulRequestLatency TableName=orders Operation=GetItem: 2",
                "SuccessfulRequestLatency TableName=orders Operation=PutItem: 1"), published());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "Query            | {'TableName': 'orders'}                      | {'Count': 3, 'ScannedCount': 7}",
            "Scan             | {'TableName': 'orders'}                      | {'Count': 3, 'ScannedCount': 7}",
            "ExecuteStatement | {'Statement': ' select * FROM \"orders\"'} | {'Items': [{}, {}, {}]}"})
    void aReadCountsTheItemsThatItReturned(String operation, String request, String reply) throws Exception {
        serve(operation, request, reply);

        assertEquals(Set.of("SuccessfulRequestLatency TableName=orders Operation=" + operation + ": 1",
                "ReturnedItemCount TableName=orders Operation=" + operation + ": 1"), published());
        assertEquals(3, datapoint("ReturnedItemCount", new Dimension("TableName", "orders"),
                new Dimension("Operation", operation)).sum());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "BatchGetItem   | {'RequestItems': {'orders': {}}}              | TableName=orders Operation=BatchGetItem",
            "BatchWriteItem | {'RequestItems': {'orders': [], 'items': []}} | Operation=BatchWriteItem",
            "BatchExecuteStatement | {'Statements': [{'Statement': 'SELECT * FROM orders'}, "
                    + "{'Statement': 'SELECT * FROM items'}]} | Operation=BatchExecuteStatement OperationType=Read",
            "ExecuteTransaction | {'TransactStatements': [{'Statement': 'DELETE FROM orders WHERE pk = 1'}]} "
                    + "| TableName=orders Operation=ExecuteTransaction OperationType=Write",
            "ExecuteStatement | {'Statement': 'DELETE FROM orders WHERE pk = 1'} "
                    + "| TableName=orders Operation=ExecuteStatement"})
    void aBatchOfSeveralTablesHasNoTableName(String operation, String request, String dimensions) throws Exception {
        serve(operation, request, "{}");

        assertEquals(Set.of("SuccessfulRequestLatency " + dimensions + ": 1"), published());
    }

    @Test
    void aTransactionCountsForEachOfItsTables() throws Exception {
        serve("TransactWriteItems", """
                {'TransactItems': [{'Put': {'TableName': 'orders'}}, {'Update': {'TableName': 'orders'}},
                                   {'ConditionCheck': {'TableName': 'items'}}]}
                """, "{}");

        assertEquals(Set.of("SuccessfulRequestLatency TableName=items Operation=TransactWriteItems: 1",
                "SuccessfulRequestLatency TableName=orders Operation=TransactWriteItems: 1"), published());
    }

    /** One engine throws its errors, the other answers with them. */
    @ParameterizedTest
    @CsvSource({
            "400, ConditionalCheckFailedException, ConditionalCheckFailedRequests TableName=orders: 1",
            "400, ProvisionedThroughputExceededException, ThrottledRequests TableName=orders Operation=PutItem: 1",
            "400, ThrottlingException, ThrottledRequests TableName=orders Operation=PutItem: 1",
            "400, ResourceNotFoundException, UserErrors: 1",
            "500, InternalServerError, SystemErrors TableName=orders Operation=PutItem: 1"})
    void aRefusedRequestCountsByItsKind(int status, String error, String metric) throws Exception {
        AwsException refusal = new AwsException(error, "refused", status);
        assertSame(refusal, assertThrows(AwsException.class, () -> serve("PutItem", "{'TableName': 'orders'}", call -> {
            throw refusal;
        })));
        assertEquals(Set.of(metric), published());

        DynamoDbRequestMetrics other = metrics(mock(DynamoDbLocalBackend.class));
        other.observing(call -> new Reply(status, json("{'__type': 'com.amazonaws.dynamodb.v20120810#" + error + "'}"),
                Map.of())).execute(call("PutItem", "{'TableName': 'orders'}"));
        other.publish(TICK.plusSeconds(60));
        assertEquals(Set.of(metric.replace(": 1", ": 2")), listed());
    }

    @Test
    void aFailureOfFlociItselfIsASystemError() {
        assertThrows(IllegalStateException.class, () -> serve("Query", "{'TableName': 'orders'}", call -> {
            throw new IllegalStateException("a fault");
        }));

        assertEquals(Set.of("SystemErrors TableName=orders Operation=Query: 1"), published());
    }

    @Test
    void anOperationWithoutTheDimensionIsNotCounted() throws Exception {
        serve("DescribeTable", "{'TableName': 'orders'}", "{}");

        assertEquals(Set.of(), published());
    }

    @Test
    void everyFiveMinutesEachAccountAndRegionWithATableGetsItsQuotas() {
        when(tables.capacitySnapshots()).thenReturn(List.of(table("orders", null), table("orders", "byDate"),
                table("items", null)));

        metrics.publish(TICK);
        assertEquals(Set.of(), listed());

        metrics.publish(Instant.parse("2026-12-24T08:06:01Z"));
        assertEquals(Set.of("AccountMaxReads: 1", "AccountMaxWrites: 1", "AccountMaxTableLevelReads: 1",
                "AccountMaxTableLevelWrites: 1"), listed());
        assertEquals(80_000, datapoint("AccountMaxReads").maximum());
        assertEquals(40_000, datapoint("AccountMaxTableLevelWrites").maximum());
    }

    /** With DynamoDB Local, Floci's own engine must not start only to be asked for its tables. */
    @Test
    void anotherEngineHasNoQuotas() {
        metrics(mock(DynamoDbLocalBackend.class)).publish(Instant.parse("2026-12-24T08:06:01Z"));

        verifyNoInteractions(tables);
    }

    private DynamoDbRequestMetrics metrics(DynamoDbBackendLifecycle engine) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().enabled()).thenReturn(true);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(true);
        return new DynamoDbRequestMetrics(tables, cloudWatch, engine, config);
    }

    private void serve(String operation, String request, String reply) throws Exception {
        serve(operation, request, call -> new Reply(200, json(reply), Map.of()));
    }

    private void serve(String operation, String request, DynamoDbOperations engine) throws Exception {
        metrics.observing(engine).execute(call(operation, request));
    }

    private static Call call(String operation, String request) {
        return new Call(new Scope(ACCOUNT, REGION), Api.DYNAMODB, operation, json(request));
    }

    private static JsonNode json(String singleQuoted) {
        return JacksonConfig.jsonMapper().readTree(singleQuoted.replace("\"", "\\\"").replace('\'', '"'));
    }

    private static DynamoDbService.CapacitySnapshot table(String name, String index) {
        return new DynamoDbService.CapacitySnapshot(ACCOUNT, REGION, name, "id-" + name, index, false, 0, 0);
    }

    private Set<String> published() {
        metrics.publish(TICK);
        return listed();
    }

    /** Each published metric with its dimensions and its number of samples. */
    private Set<String> listed() {
        return cloudWatch.listMetrics("AWS/DynamoDB", null, null, REGION).stream()
                .map(metric -> (metric.metricName() + " " + dimensions(metric)).strip() + ": "
                        + (long) datapoint(metric.metricName(), metric.dimensions().toArray(Dimension[]::new))
                                .sampleCount())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static String dimensions(MetricIdentity metric) {
        List<String> order = List.of("TableName", "Operation", "OperationType");
        return metric.dimensions().stream().sorted((a, b) -> order.indexOf(a.name()) - order.indexOf(b.name()))
                .map(dimension -> dimension.name() + "=" + dimension.value()).collect(Collectors.joining(" "));
    }

    private Datapoint datapoint(String metric, Dimension... dimensions) {
        return cloudWatch.getMetricStatistics("AWS/DynamoDB", metric, List.of(dimensions), TICK.minusSeconds(300),
                TICK.plusSeconds(600), 900, List.of("Sum"), null, REGION).getFirst();
    }
}
