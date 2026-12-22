package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.testing.ManualClock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStatisticsResponse;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.configuration;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
@Timeout(210)
class DynamoDbPeriodicCapacityMetricsIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("periodic-capacity-", "dynamodb-periodic-capacity-wire", false);
    @Inject
    DynamoDbService tables;
    @Inject
    CloudWatchMetricsService publishedMetrics;
    /** Observes every 10 s in the background; the on-demand test runs its passes itself instead of waiting them out. */
    @Inject
    DynamoDbCapacityMetrics capacityMetrics;
    private Instant start;

    @BeforeEach
    void createOwnedProvisionedTableAndIndex(TestInfo testInfo) {
        boolean onDemand = testInfo.getTestMethod().orElseThrow().getName()
                .equals("freshOnDemandTableDoesNotPublishProvisionedSamples");
        scope.observations.put("billingMode", onDemand ? "PAY_PER_REQUEST" : "PROVISIONED");
        scope.open(null, false);
        start = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 60 * 60 - 60);
        GlobalSecondaryIndex.Builder index = GlobalSecondaryIndex.builder().indexName(INDEX)
                .keySchema(key -> key.attributeName("gk").keyType("HASH"))
                .projection(projection -> projection.projectionType("ALL"));
        CreateTableRequest.Builder request = CreateTableRequest.builder().tableName(scope.table)
                .attributeDefinitions(attribute -> attribute.attributeName("pk").attributeType("S"),
                        attribute -> attribute.attributeName("sk").attributeType("S"),
                        attribute -> attribute.attributeName("gk").attributeType("S"))
                .keySchema(key -> key.attributeName("pk").keyType("HASH"),
                        key -> key.attributeName("sk").keyType("RANGE"))
                .billingMode(onDemand ? "PAY_PER_REQUEST" : "PROVISIONED");
        if (!onDemand) {
            request.provisionedThroughput(throughput -> throughput.readCapacityUnits(3L).writeCapacityUnits(7L));
            index.provisionedThroughput(throughput -> throughput.readCapacityUnits(5L).writeCapacityUnits(11L));
        }
        scope.createTable(request.globalSecondaryIndexes(index.build()).build());
    }

    @Test
    void activeProvisionedTableAndIndexPublishTheirActualDistinctCapacity() {
        scope.observations.put("operation", "provisioned-gauges");
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> assertAll(
                () -> gauge("ProvisionedReadCapacityUnits", false, 3),
                () -> gauge("ProvisionedWriteCapacityUnits", false, 7),
                () -> gauge("ProvisionedReadCapacityUnits", true, 5),
                () -> gauge("ProvisionedWriteCapacityUnits", true, 11)));
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()));
    }

    @Test
    void anObservedIdleMinutePublishesZeroOnlyAfterItCompletes() {
        scope.observations.put("operation", "complete-idle-minute");
        // Keep the controlled observer's interval separate from the normal scheduler's current minute.
        Instant fullMinute = Instant.ofEpochSecond((Instant.now().getEpochSecond() / 60 - 3) * 60);
        Instant end = fullMinute.plusSeconds(60);
        scope.observations.put("fullMinuteStart", fullMinute.toString());
        scope.observations.put("fullMinuteEnd", end.toString());
        scope.observations.put("controlledObserverClock", true);
        ManualClock clock = new ManualClock(fullMinute.minusSeconds(1));
        DynamoDbService ownedTables = mock(DynamoDbService.class);
        when(ownedTables.capacitySnapshots()).thenAnswer(ignored -> tables.capacitySnapshots().stream()
                .filter(snapshot -> snapshot.accountId().equals(scope.account)
                        && snapshot.region().equals(Region.US_EAST_1.id())
                        && snapshot.tableId().equals(scope.initialTable.tableId())).toList());
        DynamoDbCapacityMetrics observer = new DynamoDbCapacityMetrics(
                ownedTables, publishedMetrics, clock, mock(ScheduledExecutorService.class), true);
        try {
            observer.tick();
            clock.advance(Duration.ofSeconds(60));
            observer.tick();
            for (String metric : List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits")) {
                for (boolean index : List.of(false, true)) {
                    assertTrue(statistics(metric, index, fullMinute, end, 60, "Sum").datapoints().isEmpty(),
                            "An incomplete idle minute must not publish a zero");
                }
            }
            clock.advance(Duration.ofSeconds(1));
            observer.tick();
            assertAll(
                    () -> idle("ConsumedReadCapacityUnits", false, fullMinute, end),
                    () -> idle("ConsumedWriteCapacityUnits", false, fullMinute, end),
                    () -> idle("ConsumedReadCapacityUnits", true, fullMinute, end),
                    () -> idle("ConsumedWriteCapacityUnits", true, fullMinute, end));
        } finally {
            observer.stop();
        }
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()));
    }

    @Test
    void freshOnDemandTableDoesNotPublishProvisionedSamples() {
        scope.observations.put("operation", "fresh-on-demand-no-provisioned");
        scope.observations.put("observationStartedAt", Instant.now().toString());
        // The first pass discovers the table, where a provisioned one publishes its gauges at once; the second is
        // where a changed or newly due gauge would follow.
        capacityMetrics.tick();
        capacityMetrics.tick();
        assertAll(
                () -> absentProvisioned("ProvisionedReadCapacityUnits", false),
                () -> absentProvisioned("ProvisionedWriteCapacityUnits", false),
                () -> absentProvisioned("ProvisionedReadCapacityUnits", true),
                () -> absentProvisioned("ProvisionedWriteCapacityUnits", true));
        scope.observations.put("observationFinishedAt", Instant.now().toString());
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()));
    }

    @Test
    void updatingTableStillPublishesSuccessfulSdkRequestUsage() {
        scope.observations.put("operation", "updating-request-usage");
        scope.observations.put("controlledTableStatus", "UPDATING");
        RequestScopes.runAs(scope.account, Region.US_EAST_1.id(), () -> {
            synchronized (tables.tableControlLock(scope.table, Region.US_EAST_1.id())) {
                tables.describeTable(scope.table, Region.US_EAST_1.id()).setTableStatus("UPDATING");
            }
        });
        Map<String, AttributeValue> key = Map.of("pk", AttributeValue.fromS("owned"),
                "sk", AttributeValue.fromS("row"));
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(key));
        assertEquals(key, scope.dynamo.getItem(request -> request.tableName(scope.table).key(key).consistentRead(true)).item());
        for (String metric : List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits")) {
            assertEquals(1, statistics(metric, false, start, Instant.now().plusSeconds(60), 60, "Sum")
                    .datapoints().stream().mapToDouble(point -> point.sum()).sum());
        }
        assertEquals("UPDATING", scope.describe().tableStatusAsString());
        assertEquals(scope.initialTable.tableId(), scope.describe().tableId());
    }

    private void absentProvisioned(String metric, boolean index) {
        assertTrue(statistics(metric, index, start, Instant.now().plusSeconds(60),
                300, "Average").datapoints().isEmpty());
    }

    private void idle(String metric, boolean index, Instant from, Instant to) {
        GetMetricStatisticsResponse response = statistics(metric, index, from, to, 60, "Sum");
        assertEquals(1, response.datapoints().size(), "An idle period needs a stored zero point");
        assertEquals(from, response.datapoints().getFirst().timestamp());
        assertEquals(0.0, response.datapoints().getFirst().sum());
    }

    private void gauge(String metric, boolean index, double expected) {
        GetMetricStatisticsResponse response = statistics(metric, index, start, Instant.now().plusSeconds(60),
                300, "Average");
        assertFalse(response.datapoints().isEmpty(), "Provisioned capacity must have a real metric sample");
        assertTrue(response.datapoints().stream().allMatch(point -> Double.valueOf(expected).equals(point.average())));
    }

    private GetMetricStatisticsResponse statistics(String metric, boolean index, Instant from, Instant to,
                                                   int period, String statistic) {
        return scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB").metricName(metric)
                .dimensions(scope.dimensions(index)).startTime(from).endTime(to).period(period).statisticsWithStrings(statistic));
    }

    @AfterEach
    void removeOwnedTablesThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
