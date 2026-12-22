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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudwatch.model.DescribeAlarmsResponse;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStatisticsResponse;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.INDEX;
import static io.floci.aws.services.dynamodb.DynamoDbOwnedScope.configuration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Positive prerequisite: native SDK traffic reaches the real scheduled evaluator under one explicit clock. */
@QuarkusTest
@TestProfile(PolicyWorkloadClockProfile.class)
@Timeout(45)
class DynamoDbPolicyClockIntegrationTest {
    final DynamoDbOwnedScope scope = new DynamoDbOwnedScope("policy-clock-", "dynamodb-policy-clock-wire", false);
    @Inject
    PolicyWorkloadTimeline timeline;
    @Inject
    BeanManager beans;
    private final String alarm = "policy-clock-" + UUID.randomUUID();
    private Instant minute;
    private String alarmArn;

    @BeforeEach
    void reserveOwnedScopeAndDiscoverTheRealTable() {
        scope.open(timeline, false);
        scope.observations.put("reservedAlarm", alarm);
        scope.advanceToNextFiveMinuteWindow();
        scope.createTable(3L, beans);
        timeline.run("publisher");
        scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("a")));
        timeline.advance(Duration.ofMinutes(5));
        timeline.run("publisher");
        minute = timeline.clock().instant();
        scope.observations.put("measuredMinute", minute.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"table-read", "table-write", "index-read", "index-write"})
    void nativeRequestsReachTheOwnedAlarmOnlyAfterTheirMeasuredMinuteCompletes(String path) {
        boolean read = path.endsWith("read");
        boolean index = path.startsWith("index");
        String metric = read ? "ConsumedReadCapacityUnits" : "ConsumedWriteCapacityUnits";
        double expected = read ? index ? 1.0 : 2.0 : 5.0;
        List<Dimension> dimensions = scope.dimensions(index);
        scope.observations.put("path", path);
        scope.observations.put("expectedSum", expected);
        scope.alsoRemove(this::removeOwnedAlarm);
        scope.metrics.putMetricAlarm(request -> request.alarmName(alarm).namespace("AWS/DynamoDB")
                .metricName(metric).dimensions(dimensions).statistic("Sum").period(60).evaluationPeriods(1)
                .comparisonOperator("GreaterThanThreshold").threshold(expected / 2).actionsEnabled(false));
        MetricAlarm initial = alarm();
        alarmArn = initial.alarmArn();
        assertTrue(alarmArn.contains(":" + scope.account + ":alarm:"));
        assertEquals(dimensions.stream().collect(Collectors.toMap(Dimension::name, Dimension::value)),
                initial.dimensions().stream().collect(Collectors.toMap(Dimension::name, Dimension::value)));
        assertEquals(List.of(), initial.alarmActions());
        assertEquals("Sum", initial.statisticAsString());
        assertEquals(60, initial.period());
        assertEquals(1, initial.evaluationPeriods());
        timeline.advance(Duration.ofSeconds(10));
        if (!read) {
            scope.dynamo.putItem(request -> request.tableName(scope.table).item(item("b")));
        } else if (index) {
            assertEquals(List.of(item("a")), scope.dynamo.query(request -> request.tableName(scope.table).indexName(INDEX)
                    .keyConditionExpression("gk = :group")
                    .expressionAttributeValues(Map.of(":group", value("group")))).items());
        } else {
            assertEquals(item("a"), scope.dynamo.getItem(request -> request.tableName(scope.table)
                    .key(Map.of("pk", value("owned"))).consistentRead(true)).item());
        }
        assertMeasuredSum(metric, dimensions, expected);
        timeline.advance(Duration.ofSeconds(50).minusNanos(1));
        timeline.run("publisher");
        timeline.run("evaluator");
        scope.observations.put("incompleteAt", timeline.clock().instant().toString());
        assertEquals("OK", alarm().stateValueAsString());
        timeline.advance(Duration.ofNanos(1));
        timeline.run("publisher");
        timeline.run("evaluator");
        scope.observations.put("completeAt", timeline.clock().instant().toString());
        MetricAlarm evaluated = alarm();
        assertEquals(alarmArn, evaluated.alarmArn());
        assertEquals("ALARM", evaluated.stateValueAsString());
        assertEquals(timeline.clock().instant(), evaluated.stateUpdatedTimestamp());
        assertMeasuredSum(metric, dimensions, expected);
        assertEquals(configuration(scope.initialTable), configuration(scope.describe()));
        assertTrue(scope.wire.calls().stream().noneMatch(row -> List.of("PutMetricData", "SetAlarmState")
                .contains(row.get("operation"))));
    }

    private void assertMeasuredSum(String metric, List<Dimension> dimensions, double expected) {
        GetMetricStatisticsResponse response = scope.metrics.getMetricStatistics(request -> request
                .namespace("AWS/DynamoDB").metricName(metric)
                .dimensions(dimensions).startTime(minute).endTime(minute.plusSeconds(59))
                .period(60).statisticsWithStrings("Sum"));
        assertEquals(1, response.datapoints().size());
        assertEquals(minute, response.datapoints().getFirst().timestamp());
        assertEquals(expected, response.datapoints().getFirst().sum());
    }

    private MetricAlarm alarm() {
        DescribeAlarmsResponse response = scope.metrics.describeAlarms(request -> request.alarmNames(alarm));
        assertNull(response.nextToken());
        assertEquals(List.of(), response.compositeAlarms());
        assertEquals(1, response.metricAlarms().size());
        return response.metricAlarms().getFirst();
    }

    private void removeOwnedAlarm() {
        DescribeAlarmsResponse current = scope.metrics.describeAlarms(request -> request.alarmNames(alarm));
        assertNull(current.nextToken());
        if (!current.metricAlarms().isEmpty()) {
            assertEquals(1, current.metricAlarms().size());
            assertEquals(alarm, current.metricAlarms().getFirst().alarmName());
            if (alarmArn != null) {
                assertEquals(alarmArn, current.metricAlarms().getFirst().alarmArn());
            }
            scope.metrics.deleteAlarms(request -> request.alarmNames(alarm));
        }
    }

    private static Map<String, AttributeValue> item(String character) {
        return Map.of("pk", value("owned"), "gk", value("group"), "payload", value(character.repeat(5000)));
    }

    private static AttributeValue value(String value) {
        return AttributeValue.builder().s(value).build();
    }

    @AfterEach
    void independentlyRemoveOwnedAlarmAndTableThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
