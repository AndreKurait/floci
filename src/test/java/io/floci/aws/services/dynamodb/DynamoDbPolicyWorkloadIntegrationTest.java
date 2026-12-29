package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PolicyWorkloadClockProfile;
import io.floci.aws.testing.PolicyWorkloadTimeline;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputDescription;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static software.amazon.awssdk.services.dynamodb.model.AttributeValue.fromS;

/** Real SDK traffic reaches CloudWatch, the owned alarms and the selected capacity alone, under one explicit clock. */
@QuarkusTest
@TestProfile(PolicyWorkloadClockProfile.class)
class DynamoDbPolicyWorkloadIntegrationTest {
    @RegisterExtension
    final DynamoDbOwnedScope scope = new DynamoDbOwnedScope("policy-workload-");

    @Inject
    PolicyWorkloadTimeline timeline;

    @Inject
    BeanManager beans;

    private boolean index;
    private boolean read;
    private String metric;
    private Map<String, AttributeValue> stored;

    @ParameterizedTest
    @Timeout(45)
    @ValueSource(strings = {"table-read", "table-write", "index-read", "index-write"})
    void nativeRequestsReachTheOwnedAlarmOnlyAfterTheirMeasuredMinuteCompletes(String path) {
        openWindow(path, 5000);
        Instant minute = timeline.clock().instant();
        double expected = read ? index ? 1.0 : 2.0 : 5.0;
        scope.metrics.putMetricAlarm(request -> request.alarmName(scope.policyName).namespace("AWS/DynamoDB")
                .metricName(metric).dimensions(scope.dimensions(index)).statistic("Sum").period(60).evaluationPeriods(1)
                .comparisonOperator("GreaterThanThreshold").threshold(expected / 2).actionsEnabled(false));
        MetricAlarm initial = alarm();
        assertTrue(initial.alarmArn().contains(":" + scope.account + ":alarm:"));
        assertEquals(Set.copyOf(scope.dimensions(index)), Set.copyOf(initial.dimensions()));
        assertEquals(List.of(), initial.alarmActions());
        assertEquals("Sum", initial.statisticAsString());
        assertEquals(60, initial.period());
        assertEquals(1, initial.evaluationPeriods());
        timeline.advance(Duration.ofSeconds(10));
        if (read) {
            readItem();
        } else {
            scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("b", 5000)));
        }
        scope.assertMinute(metric, index, minute, expected);
        timeline.advance(Duration.ofSeconds(50).minusNanos(1));
        publishAndEvaluate();
        assertEquals("OK", alarm().stateValueAsString());
        timeline.advance(Duration.ofNanos(1));
        publishAndEvaluate();
        MetricAlarm evaluated = alarm();
        assertEquals(initial.alarmArn(), evaluated.alarmArn());
        assertEquals("ALARM", evaluated.stateValueAsString());
        assertEquals(timeline.clock().instant(), evaluated.stateUpdatedTimestamp());
        scope.assertMinute(metric, index, minute, expected);
        scope.assertTableUnchanged();
        assertTrue(Collections.disjoint(scope.wire.operations(), Set.of("PutMetricData", "SetAlarmState")));
    }

    @ParameterizedTest
    @Timeout(120)
    @ValueSource(strings = {"table-read", "table-write", "index-read", "index-write"})
    void realConsumptionScalesOnlyItsRegisteredDimensionAfterCompletedHighAndLowWindows(String path) {
        openWindow(path, 127_900);
        long scaledCapacity = read ? 4 : 215;
        scope.registerTarget("table/" + scope.table + (index ? "/index/" + INDEX : ""), "dynamodb:"
                + (index ? "index:" : "table:") + (read ? "ReadCapacityUnits" : "WriteCapacityUnits"), 300);
        String policyArn = scope.scaling.putScalingPolicy(scope.targetTracking(70.0)).policyARN();
        assertTrue(policyArn.contains(":" + scope.account + ":scalingPolicy:"));
        List<ScalingPolicy> policies = scope.policies();
        assertEquals(1, policies.size());
        ScalingPolicy policy = policies.getFirst();
        assertEquals(policyArn, policy.policyARN());
        assertNull(policy.targetTrackingScalingPolicyConfiguration().scaleInCooldown());
        assertNull(policy.targetTrackingScalingPolicyConfiguration().scaleOutCooldown());
        scope.assertManagedAlarms(policy, scope.alarms(), 70, 3);
        assertEquals(scope.initialTable.tableId(), scope.describe().tableId());
        ObjectNode configuration = stableConfiguration(scope.wire.lastResponse());

        for (int high = 0; high < 2; high++) {
            Instant start = timeline.clock().instant();
            timeline.advance(Duration.ofSeconds(10));
            produceTraffic(high);
            scope.assertMinute(metric, index, start, read ? 128.0 : 9000.0);
            timeline.advance(Duration.ofSeconds(50));
            publishAndEvaluate();
            assertPeriod(configuration, policy, high == 0 ? 3 : scaledCapacity, high);
        }
        for (int low = 1; low <= 15; low++) {
            Instant start = timeline.clock().instant();
            timeline.advance(Duration.ofMinutes(1));
            timeline.run("publisher");
            scope.assertMinute(metric, index, start, 0);
            timeline.run("evaluator");
            assertPeriod(configuration, policy, low == 15 ? 1 : scaledCapacity, low == 15 ? 2 : 1);
        }
        assertTrue(scope.activities().stream().allMatch(activity -> "Successful".equals(activity.statusCodeAsString())
                && scope.resource.equals(activity.resourceId())
                && scope.dimension.equals(activity.scalableDimensionAsString())));
        assertEquals(policies, scope.policies());
        assertEquals(scope.initialTargets, scope.targets());
        assertTrue(Collections.disjoint(scope.wire.operations(),
                Set.of("PutMetricData", "SetAlarmState", "UpdateTable")));
    }

    /** Starts a five-minute window with an item in a table the publisher knows. */
    private void openWindow(String path, int payload) {
        read = path.endsWith("read");
        index = path.startsWith("index");
        metric = read ? "ConsumedReadCapacityUnits" : "ConsumedWriteCapacityUnits";
        stored = item("a", payload);
        Instant now = timeline.clock().instant();
        timeline.advance(Duration.between(now, Instant.ofEpochSecond((now.getEpochSecond() / 300 + 1) * 300)));
        scope.createTable(3L, timeline, beans);
        timeline.run("publisher");
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(stored));
        timeline.advance(Duration.ofMinutes(5));
        timeline.run("publisher");
    }

    private void publishAndEvaluate() {
        timeline.run("publisher");
        timeline.run("evaluator");
    }

    private void produceTraffic(int minuteNumber) {
        for (int request = 0; request < (read ? index ? 8 : 4 : 72); request++) {
            if (read) {
                readItem();
            } else {
                String revision = Integer.toString(minuteNumber * 72 + request);
                scope.dynamo.updateItem(update -> update.tableName(scope.table).key(Map.of("pk", fromS("owned")))
                        .updateExpression("SET revision = :revision")
                        .expressionAttributeValues(Map.of(":revision", fromS(revision))));
            }
        }
    }

    private void readItem() {
        if (index) {
            QueryResponse response = scope.dynamo.query(request -> request.tableName(scope.table).indexName(INDEX)
                    .keyConditionExpression("gk = :group").expressionAttributeValues(Map.of(":group", fromS("group"))));
            assertEquals(List.of(stored), response.items());
            assertEquals(1, response.count());
            assertEquals(1, response.scannedCount());
            assertTrue(response.lastEvaluatedKey().isEmpty());
        } else {
            assertEquals(stored, scope.dynamo.getItem(request -> request.tableName(scope.table)
                    .key(Map.of("pk", fromS("owned"))).consistentRead(true)).item());
        }
    }

    /** That the selected capacity alone is {@code capacity}, after {@code activities} scalings. */
    private void assertPeriod(ObjectNode configuration, ScalingPolicy policy, long capacity, int activities) {
        TableDescription current = scope.describe();
        assertEquals(configuration, stableConfiguration(scope.wire.lastResponse()),
                "Full table metadata except selected capacity/warm fields and asynchronous size/count members");
        ProvisionedThroughputDescription table = current.provisionedThroughput();
        ProvisionedThroughputDescription focused = current.globalSecondaryIndexes().getFirst().provisionedThroughput();
        Map<String, Long> expected = new HashMap<>(Map.of(
                "dynamodb:table:ReadCapacityUnits", 3L, "dynamodb:table:WriteCapacityUnits", 3L,
                "dynamodb:index:ReadCapacityUnits", 3L, "dynamodb:index:WriteCapacityUnits", 3L));
        expected.put(scope.dimension, capacity);
        assertEquals(expected, Map.of(
                "dynamodb:table:ReadCapacityUnits", table.readCapacityUnits(),
                "dynamodb:table:WriteCapacityUnits", table.writeCapacityUnits(),
                "dynamodb:index:ReadCapacityUnits", focused.readCapacityUnits(),
                "dynamodb:index:WriteCapacityUnits", focused.writeCapacityUnits()));
        scope.assertManagedAlarms(policy, scope.alarms(), 70, capacity);
        assertEquals(activities, scope.activities().size());
    }

    private MetricAlarm alarm() {
        List<MetricAlarm> alarms = scope.alarms();
        assertEquals(1, alarms.size());
        return alarms.getFirst();
    }

    private ObjectNode stableConfiguration(JsonNode raw) {
        ObjectNode copy = ((ObjectNode) raw.get("Table")).deepCopy();
        copy.remove(List.of("ItemCount", "TableSizeBytes"));
        for (JsonNode described : copy.path("GlobalSecondaryIndexes")) {
            ((ObjectNode) described).remove(List.of("ItemCount", "IndexSizeBytes"));
        }
        ObjectNode selected = index ? (ObjectNode) copy.path("GlobalSecondaryIndexes").get(0) : copy;
        ((ObjectNode) selected.get("ProvisionedThroughput")).remove(List.of(
                read ? "ReadCapacityUnits" : "WriteCapacityUnits",
                "LastIncreaseDateTime", "LastDecreaseDateTime", "NumberOfDecreasesToday"));
        if (selected.get("WarmThroughput") instanceof ObjectNode warm) {
            warm.remove(read ? "ReadUnitsPerSecond" : "WriteUnitsPerSecond");
        }
        return copy;
    }

    private static Map<String, AttributeValue> item(String character, int payload) {
        return Map.of("pk", fromS("owned"), "gk", fromS("group"), "payload", fromS(character.repeat(payload)));
    }
}
