package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.testing.ManualClock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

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
    private static final List<String> CONSUMED = List.of("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits");

    @RegisterExtension
    final DynamoDbOwnedScope scope = new DynamoDbOwnedScope("periodic-capacity-");

    @Inject
    DynamoDbService tables;

    @Inject
    CloudWatchMetricsService publishedMetrics;

    /** Observes every 10 s in the background; the on-demand test runs its passes itself instead of waiting them out. */
    @Inject
    DynamoDbCapacityMetrics capacityMetrics;

    @Test
    void activeProvisionedTableAndIndexPublishTheirActualDistinctCapacity() {
        createProvisioned();
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> assertAll(
                () -> gauge("ProvisionedReadCapacityUnits", false, 3),
                () -> gauge("ProvisionedWriteCapacityUnits", false, 7),
                () -> gauge("ProvisionedReadCapacityUnits", true, 5),
                () -> gauge("ProvisionedWriteCapacityUnits", true, 11)));
        scope.assertTableUnchanged();
    }

    @Test
    void anObservedIdleMinutePublishesZeroOnlyAfterItCompletes() {
        createProvisioned();
        // Keep the controlled observer's interval separate from the normal scheduler's current minute.
        Instant fullMinute = Instant.ofEpochSecond((Instant.now().getEpochSecond() / 60 - 3) * 60);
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
            for (String metric : CONSUMED) {
                for (boolean index : List.of(false, true)) {
                    assertEquals(List.of(), DynamoDbOwnedScope.datapoints(scope.metrics, metric,
                                    scope.dimensions(index), fullMinute, fullMinute.plusSeconds(60), 60, "Sum"),
                            "An incomplete idle minute must not publish a zero");
                }
            }
            clock.advance(Duration.ofSeconds(1));
            observer.tick();
            for (String metric : CONSUMED) {
                scope.assertMinute(metric, false, fullMinute, 0);
                scope.assertMinute(metric, true, fullMinute, 0);
            }
        } finally {
            observer.stop();
        }
        scope.assertTableUnchanged();
    }

    @Test
    void freshOnDemandTableDoesNotPublishProvisionedSamples() {
        scope.createTable(DynamoDbOwnedScope.indexedTable(scope.table, null, null, "pk", "sk").build());
        // The first pass discovers the table, where a provisioned one publishes its gauges at once; the second is
        // where a changed or newly due gauge would follow.
        capacityMetrics.tick();
        capacityMetrics.tick();
        for (String metric : List.of("ProvisionedReadCapacityUnits", "ProvisionedWriteCapacityUnits")) {
            assertEquals(List.of(), averages(metric, false));
            assertEquals(List.of(), averages(metric, true));
        }
        scope.assertTableUnchanged();
    }

    @Test
    void updatingTableStillPublishesSuccessfulSdkRequestUsage() {
        createProvisioned();
        RequestScopes.runAs(scope.account, Region.US_EAST_1.id(), () -> {
            synchronized (tables.tableControlLock(scope.table, Region.US_EAST_1.id())) {
                tables.describeTable(scope.table, Region.US_EAST_1.id()).setTableStatus("UPDATING");
            }
        });
        Map<String, AttributeValue> key = DynamoDbOwnedScope.key("row");
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(key));
        assertEquals(key, scope.dynamo.getItem(request -> request.tableName(scope.table)
                .key(key).consistentRead(true)).item());
        for (String metric : CONSUMED) {
            assertEquals(1, scope.total(metric, scope.dimensions(false)));
        }
        assertEquals("UPDATING", scope.describe().tableStatusAsString());
        assertEquals(scope.initialTable.tableId(), scope.describe().tableId());
    }

    private void createProvisioned() {
        scope.createTable(DynamoDbOwnedScope.indexedTable(scope.table, DynamoDbOwnedScope.units(3, 7),
                DynamoDbOwnedScope.units(5, 11), "pk", "sk").build());
    }

    private void gauge(String metric, boolean index, double expected) {
        List<Datapoint> averages = averages(metric, index);
        assertFalse(averages.isEmpty(), "Provisioned capacity must have a real metric sample");
        assertTrue(averages.stream().allMatch(point -> Double.valueOf(expected).equals(point.average())));
    }

    private List<Datapoint> averages(String metric, boolean index) {
        return DynamoDbOwnedScope.datapoints(scope.metrics, metric, scope.dimensions(index), scope.start,
                Instant.now().plusSeconds(60), 300, "Average");
    }
}
