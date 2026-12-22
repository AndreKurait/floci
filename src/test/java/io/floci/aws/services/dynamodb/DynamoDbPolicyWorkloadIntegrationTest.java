package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PolicyWorkloadClockProfile;
import io.floci.aws.testing.PolicyWorkloadTimeline;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStatisticsResponse;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real SDK traffic, published consumption and owned alarms must adjust only the selected capacity. */
@QuarkusTest
@TestProfile(PolicyWorkloadClockProfile.class)
@Timeout(120)
class DynamoDbPolicyWorkloadIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("policy-workload-", "dynamodb-policy-workload-wire", false);
    @Inject
    PolicyWorkloadTimeline timeline;
    @Inject
    BeanManager beans;
    private Instant minute;
    private boolean selectedIndex;
    private boolean selectedRead;
    private ScalingPolicy initialPolicy;
    private ObjectNode initialConfiguration;

    @BeforeEach
    void reserveOwnedScopeAndDiscoverTheRealTable() {
        scope.open(timeline, true);
        scope.advanceToNextFiveMinuteWindow();
        scope.createTable(3L, beans);
        timeline.run("publisher");
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(item()));
        timeline.advance(Duration.ofMinutes(5));
        timeline.run("publisher");
        minute = timeline.clock().instant();
        scope.observations.put("measuredMinute", minute.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"table-read", "table-write", "index-read", "index-write"})
    void realConsumptionScalesOnlyItsRegisteredDimensionAfterCompletedHighAndLowWindows(String path) {
        selectedRead = path.endsWith("read");
        selectedIndex = path.startsWith("index");
        String metric = selectedRead ? "ConsumedReadCapacityUnits" : "ConsumedWriteCapacityUnits";
        double measuredSum = selectedRead ? 128.0 : 9000.0;
        long scaledCapacity = selectedRead ? 4 : 215;
        scope.observations.put("path", path);
        scope.observations.put("expectedHighSum", measuredSum);
        scope.observations.put("expectedScaledCapacity", scaledCapacity);
        scope.registerTarget("table/" + scope.table + (selectedIndex ? "/index/" + INDEX : ""),
                "dynamodb:" + (selectedIndex ? "index:" : "table:")
                        + (selectedRead ? "ReadCapacityUnits" : "WriteCapacityUnits"), 300);
        String resource = scope.resource;
        String dimension = scope.dimension;
        scope.markPolicyAttempted();
        PutScalingPolicyResponse created = scope.scaling.putScalingPolicy(request -> request.serviceNamespace("dynamodb")
                .resourceId(resource).scalableDimension(dimension).policyName(scope.policyName)
                .policyType("TargetTrackingScaling").targetTrackingScalingPolicyConfiguration(config -> config
                        .targetValue(70.0).predefinedMetricSpecification(spec -> spec.predefinedMetricType(
                                selectedRead ? "DynamoDBReadCapacityUtilization" : "DynamoDBWriteCapacityUtilization"))));
        scope.policyArn = created.policyARN();
        assertNotNull(scope.policyArn);
        assertTrue(scope.policyArn.contains(":" + scope.account + ":scalingPolicy:"));
        List<ScalingPolicy> currentPolicies = scope.policies();
        assertEquals(1, currentPolicies.size());
        initialPolicy = currentPolicies.getFirst();
        assertEquals(scope.policyArn, initialPolicy.policyARN());
        initialPolicy.alarms().forEach(alarm -> {
            assertNotNull(alarm.alarmName());
            assertNotNull(alarm.alarmARN());
            assertNull(scope.ownedAlarms().putIfAbsent(alarm.alarmName(), alarm.alarmARN()));
        });
        List<MetricAlarm> initialAlarms = scope.alarms();
        TableDescription before = scope.describe();
        initialConfiguration = stableConfiguration(scope.wire.lastResponse());
        assertEquals(scope.initialTable.tableId(), before.tableId());
        List<Executable> assertions = new ArrayList<>();
        assertions.add(() -> assertManagedAlarms(initialAlarms, 3));
        assertions.add(() -> assertNull(initialPolicy.targetTrackingScalingPolicyConfiguration().scaleInCooldown()));
        assertions.add(() -> assertNull(initialPolicy.targetTrackingScalingPolicyConfiguration().scaleOutCooldown()));
        List<Map<String, Object>> periods = new ArrayList<>();
        scope.observations.put("periods", periods);
        for (int high = 0; high < 2; high++) {
            Instant start = timeline.clock().instant();
            timeline.advance(Duration.ofSeconds(10));
            produceTraffic(high);
            GetMetricStatisticsResponse measured = measured(metric, start);
            assertions.add(() -> assertMetric(measured, start, measuredSum));
            timeline.advance(Duration.ofSeconds(50));
            timeline.run("publisher");
            timeline.run("evaluator");
            long expected = high == 0 ? 3 : scaledCapacity;
            collectPeriod(periods, assertions, "high", high + 1, start, expected, false);
        }
        for (int low = 1; low <= 15; low++) {
            Instant start = timeline.clock().instant();
            timeline.advance(Duration.ofMinutes(1));
            timeline.run("publisher");
            GetMetricStatisticsResponse measured = measured(metric, start);
            assertions.add(() -> assertMetric(measured, start, 0));
            timeline.run("evaluator");
            long expected = low == 15 ? 1 : scaledCapacity;
            collectPeriod(periods, assertions, "idle", low, start, expected, low == 15);
        }
        List<ScalingActivity> completed = scope.activities();
        scope.observations.put("finalActivityIds", completed.stream().map(ScalingActivity::activityId).toList());
        assertions.add(() -> assertEquals(2, completed.size(), "One actual scale-out and one actual scale-in"));
        assertions.add(() -> assertTrue(completed.stream().allMatch(activity ->
                "Successful".equals(activity.statusCodeAsString()) && resource.equals(activity.resourceId())
                        && dimension.equals(activity.scalableDimensionAsString()))));
        assertions.add(() -> assertEquals(List.of(initialPolicy), scope.policies()));
        assertions.add(() -> assertEquals(scope.initialTargets, scope.targets()));
        assertions.add(() -> assertTrue(scope.wire.calls().stream().noneMatch(row ->
                Set.of("PutMetricData", "SetAlarmState", "UpdateTable").contains(row.get("operation")))));
        assertAll("Real request consumption must drive the owned DynamoDB target-tracking policy", assertions);
    }

    private void produceTraffic(int minuteNumber) {
        if (!selectedRead) {
            for (int update = 0; update < 72; update++) {
                String revision = Integer.toString(minuteNumber * 72 + update);
                scope.dynamo.updateItem(request -> request.tableName(scope.table).key(Map.of("pk", value("owned")))
                        .updateExpression("SET revision = :revision")
                        .expressionAttributeValues(Map.of(":revision", value(revision))));
            }
        } else if (selectedIndex) {
            for (int read = 0; read < 8; read++) {
                QueryResponse response = scope.dynamo.query(request -> request.tableName(scope.table).indexName(INDEX)
                        .keyConditionExpression("gk = :group")
                        .expressionAttributeValues(Map.of(":group", value("group"))));
                assertEquals(List.of(item()), response.items());
                assertEquals(1, response.count());
                assertEquals(1, response.scannedCount());
                assertTrue(response.lastEvaluatedKey().isEmpty());
            }
        } else {
            for (int read = 0; read < 4; read++) {
                assertEquals(item(), scope.dynamo.getItem(request -> request.tableName(scope.table)
                        .key(Map.of("pk", value("owned"))).consistentRead(true)).item());
            }
        }
    }

    private void collectPeriod(List<Map<String, Object>> periods, List<Executable> assertions, String phase,
                               int ordinal, Instant start, long expectedCapacity, boolean lowComplete) {
        TableDescription current = scope.describe();
        ObjectNode configuration = stableConfiguration(scope.wire.lastResponse());
        Map<String, Long> capacities = capacities(current);
        List<MetricAlarm> currentAlarms = scope.alarms();
        List<ScalingActivity> currentActivities = scope.activities();
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("phase", phase);
        observation.put("ordinal", ordinal);
        observation.put("start", start.toString());
        observation.put("completeAt", timeline.clock().instant().toString());
        observation.put("capacities", capacities);
        observation.put("activityIds", currentActivities.stream().map(ScalingActivity::activityId).toList());
        periods.add(observation);
        assertions.add(() -> assertEquals(expectedCapacity, capacities.get(scope.dimension)));
        assertions.add(() -> assertTrue(capacities.entrySet().stream()
                .filter(entry -> !scope.dimension.equals(entry.getKey())).allMatch(entry -> entry.getValue() == 3)));
        assertions.add(() -> assertEquals(initialConfiguration, configuration,
                "Full table metadata except selected capacity/warm fields and asynchronous size/count members"));
        assertions.add(() -> assertManagedAlarms(currentAlarms, expectedCapacity));
        if ("high".equals(phase) && ordinal == 1) {
            assertions.add(() -> assertEquals(List.of(), currentActivities));
        } else if (!lowComplete) {
            assertions.add(() -> assertEquals(1, currentActivities.size()));
        }
        if (lowComplete) {
            assertions.add(() -> assertEquals(2, currentActivities.size()));
        }
    }

    private GetMetricStatisticsResponse measured(String metric, Instant start) {
        return scope.metrics.getMetricStatistics(request -> request.namespace("AWS/DynamoDB").metricName(metric)
                .dimensions(scope.dimensions(selectedIndex)).startTime(start).endTime(start.plusSeconds(59))
                .period(60).statisticsWithStrings("Sum"));
    }

    private static void assertMetric(GetMetricStatisticsResponse response, Instant start, double sum) {
        assertEquals(1, response.datapoints().size());
        assertEquals(start, response.datapoints().getFirst().timestamp());
        assertEquals(sum, response.datapoints().getFirst().sum());
    }

    private void assertManagedAlarms(List<MetricAlarm> current, long capacity) {
        assertEquals(4, current.size());
        assertEquals(scope.ownedAlarms(), current.stream()
                .collect(Collectors.toMap(MetricAlarm::alarmName, MetricAlarm::alarmArn)));
        String consumed = selectedRead ? "ConsumedReadCapacityUnits" : "ConsumedWriteCapacityUnits";
        String provisioned = selectedRead ? "ProvisionedReadCapacityUnits" : "ProvisionedWriteCapacityUnits";
        Map<String, MetricAlarm> kinds = current.stream().collect(Collectors.toMap(
                alarm -> alarm.metricName() + ":" + alarm.comparisonOperatorAsString(), alarm -> alarm));
        assertEquals(Set.of(consumed + ":GreaterThanThreshold", consumed + ":LessThanThreshold",
                provisioned + ":GreaterThanThreshold", provisioned + ":LessThanThreshold"), kinds.keySet());
        for (MetricAlarm alarm : current) {
            boolean usage = consumed.equals(alarm.metricName());
            boolean high = "GreaterThanThreshold".equals(alarm.comparisonOperatorAsString());
            assertEquals("AWS/DynamoDB", alarm.namespace());
            assertEquals(scope.dimensions(selectedIndex).stream().collect(Collectors.toMap(Dimension::name, Dimension::value)),
                    alarm.dimensions().stream().collect(Collectors.toMap(Dimension::name, Dimension::value)));
            assertEquals(usage ? "Sum" : "Average", alarm.statisticAsString());
            assertEquals(usage ? 60 : 300, alarm.period());
            assertEquals(usage ? high ? 2 : 15 : 3, alarm.evaluationPeriods());
            assertEquals(usage ? capacity * 60.0 * (high ? 70 : 50) / 100 : (double) capacity, alarm.threshold());
            assertEquals(List.of(scope.policyArn), alarm.alarmActions());
            assertTrue(alarm.actionsEnabled());
            assertTrue(alarm.alarmArn().contains(":" + scope.account + ":alarm:"));
        }
    }

    private static Map<String, Long> capacities(TableDescription current) {
        Map<String, Long> values = new LinkedHashMap<>();
        values.put("dynamodb:table:ReadCapacityUnits", current.provisionedThroughput().readCapacityUnits());
        values.put("dynamodb:table:WriteCapacityUnits", current.provisionedThroughput().writeCapacityUnits());
        values.put("dynamodb:index:ReadCapacityUnits", current.globalSecondaryIndexes().getFirst()
                .provisionedThroughput().readCapacityUnits());
        values.put("dynamodb:index:WriteCapacityUnits", current.globalSecondaryIndexes().getFirst()
                .provisionedThroughput().writeCapacityUnits());
        return values;
    }

    private ObjectNode stableConfiguration(JsonNode raw) {
        ObjectNode copy = ((ObjectNode) raw.get("Table")).deepCopy();
        copy.remove(List.of("ItemCount", "TableSizeBytes"));
        for (JsonNode index : copy.path("GlobalSecondaryIndexes")) {
            ((ObjectNode) index).remove(List.of("ItemCount", "IndexSizeBytes"));
        }
        ObjectNode selected = selectedIndex ? (ObjectNode) copy.path("GlobalSecondaryIndexes").get(0) : copy;
        ((ObjectNode) selected.get("ProvisionedThroughput")).remove(List.of(
                selectedRead ? "ReadCapacityUnits" : "WriteCapacityUnits",
                "LastIncreaseDateTime", "LastDecreaseDateTime", "NumberOfDecreasesToday"));
        if (selected.get("WarmThroughput") instanceof ObjectNode warm) {
            warm.remove(selectedRead ? "ReadUnitsPerSecond" : "WriteUnitsPerSecond");
        }
        return copy;
    }

    private static Map<String, AttributeValue> item() {
        return Map.of("pk", value("owned"), "gk", value("group"), "payload", value("a".repeat(127900)));
    }

    private static AttributeValue value(String value) {
        return AttributeValue.builder().s(value).build();
    }

    @AfterEach
    void independentlyRemoveOwnedPolicyTargetAlarmsAndTableThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
