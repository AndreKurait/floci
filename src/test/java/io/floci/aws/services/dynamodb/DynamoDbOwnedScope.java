package io.floci.aws.services.dynamodb;

import io.floci.aws.services.cloudwatch.metrics.AlarmEvaluator;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PolicyWorkloadTimeline;
import io.floci.aws.testing.SdkWireCapture;
import io.floci.aws.testing.TestAccounts;
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.Alarm;
import software.amazon.awssdk.services.applicationautoscaling.model.ApplicationAutoScalingException;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalableTargetsResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalingActivitiesResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalingPoliciesResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.DescribeAlarmsResponse;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a DynamoDB capacity or policy test works in: an account of its own with a table (the policy tests' provisioned
 * table with the {@link #INDEX} index, or one a test describes), at most one scalable target and one target-tracking
 * policy, and the clients for them, whose exchanges {@link #wire} keeps.
 */
final class DynamoDbOwnedScope implements AfterEachCallback {
    static final String INDEX = "focused";

    final String table;
    final String policyName;
    final String account = TestAccounts.randomId();
    final SdkWireCapture wire = new SdkWireCapture();
    final DynamoDbClient dynamo = client(DynamoDbClient.builder());
    final CloudWatchClient metrics = client(CloudWatchClient.builder());
    final ApplicationAutoScalingClient scaling = client(ApplicationAutoScalingClient.builder());
    TableDescription initialTable;
    String policyArn;
    String resource;
    String dimension;
    List<ScalableTarget> initialTargets;

    /** A scope naming its table and policy {@code prefix} plus a random suffix. */
    DynamoDbOwnedScope(String prefix) {
        table = prefix + UUID.randomUUID();
        policyName = prefix + UUID.randomUUID();
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C client(B builder) {
        return AwsTestClients.create(builder.overrideConfiguration(config -> config.addExecutionInterceptor(wire)),
                account, Region.US_EAST_1);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        dynamo.close();
        metrics.close();
        scaling.close();
    }

    /** Moves the controlled clock forward to the start of the next five-minute window. */
    static void advanceToNextFiveMinuteWindow(PolicyWorkloadTimeline timeline) {
        long seconds = timeline.clock().instant().getEpochSecond();
        timeline.advance(Duration.between(timeline.clock().instant(), Instant.ofEpochSecond((seconds / 300 + 1) * 300)));
    }

    /**
     * Creates the table, its index provisioned alike with {@code capacity} read and write units, waits
     * for it to become active, and checks the controlled clock drives exactly one of each clocked bean.
     */
    void createTable(long capacity, PolicyWorkloadTimeline timeline, BeanManager beans) {
        createTable(CreateTableRequest.builder().tableName(table)
                .attributeDefinitions(attribute -> attribute.attributeName("pk").attributeType("S"),
                        attribute -> attribute.attributeName("gk").attributeType("S"))
                .keySchema(key -> key.attributeName("pk").keyType("HASH"))
                .billingMode("PROVISIONED")
                .provisionedThroughput(throughput -> throughput.readCapacityUnits(capacity).writeCapacityUnits(capacity))
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName(INDEX)
                        .keySchema(key -> key.attributeName("gk").keyType("HASH"))
                        .projection(projection -> projection.projectionType("ALL"))
                        .provisionedThroughput(throughput -> throughput.readCapacityUnits(capacity).writeCapacityUnits(capacity))
                        .build())
                .build());
        timeline.assertSchedules();
        for (Class<?> type : List.of(DynamoDbService.class, DynamoDbCapacityMetrics.class,
                CloudWatchMetricsService.class, AlarmEvaluator.class)) {
            assertEquals(1, beans.getBeans(type).size(), "Exactly one selected clock bean must exist");
        }
    }

    /** Creates the scope's table as {@code request} describes. */
    void createTable(CreateTableRequest request) {
        assertEquals(table, request.tableName());
        initialTable = createActive(request);
    }

    /** Creates a table and waits for it to become active. */
    TableDescription createActive(CreateTableRequest request) {
        dynamo.createTable(request);
        return await().pollInSameThread().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(50))
                .until(() -> describe(request.tableName()), current -> "ACTIVE".equals(current.tableStatusAsString()));
    }

    /** {@code table} without the item counts and sizes DynamoDB updates asynchronously, on the table and every index. */
    static TableDescription configuration(TableDescription table) {
        return table.toBuilder().itemCount(null).tableSizeBytes(null)
                .localSecondaryIndexes(table.localSecondaryIndexes().stream()
                        .map(index -> index.toBuilder().itemCount(null).indexSizeBytes(null).build()).toList())
                .globalSecondaryIndexes(table.globalSecondaryIndexes().stream()
                        .map(index -> index.toBuilder().itemCount(null).indexSizeBytes(null).build()).toList())
                .build();
    }

    /** Registers the one owned scalable target, between one and {@code maxCapacity} units. */
    void registerTarget(String resourceId, String scalableDimension, int maxCapacity) {
        resource = resourceId;
        dimension = scalableDimension;
        scaling.registerScalableTarget(request -> request.serviceNamespace("dynamodb").resourceId(resource)
                .scalableDimension(dimension).minCapacity(1).maxCapacity(maxCapacity));
        initialTargets = targets();
        assertEquals(1, initialTargets.size());
        assertEquals(resource, initialTargets.getFirst().resourceId());
        assertEquals(dimension, initialTargets.getFirst().scalableDimensionAsString());
        assertTrue(initialTargets.getFirst().scalableTargetARN().contains(":" + account + ":"));
    }

    List<Dimension> dimensions(boolean index) {
        return dimensions(table, index);
    }

    /** The metric dimensions of table {@code name}, or of its {@link #INDEX} index when {@code index}. */
    List<Dimension> dimensions(String name, boolean index) {
        List<Dimension> dimensions = new ArrayList<>();
        dimensions.add(Dimension.builder().name("TableName").value(name).build());
        if (index) {
            dimensions.add(Dimension.builder().name("GlobalSecondaryIndexName").value(INDEX).build());
        }
        return dimensions;
    }

    List<MetricAlarm> alarms() {
        DescribeAlarmsResponse response = metrics.describeAlarms(request -> request
                .alarmTypesWithStrings("MetricAlarm", "CompositeAlarm"));
        assertNull(response.nextToken());
        assertEquals(List.of(), response.compositeAlarms());
        return response.metricAlarms();
    }

    List<ScalableTarget> targets() {
        DescribeScalableTargetsResponse response = scaling.describeScalableTargets(request -> request
                .serviceNamespace("dynamodb").maxResults(50));
        assertNull(response.nextToken());
        return response.scalableTargets();
    }

    List<ScalingPolicy> policies() {
        DescribeScalingPoliciesResponse response = scaling.describeScalingPolicies(request -> request
                .serviceNamespace("dynamodb").maxResults(10));
        assertNull(response.nextToken());
        return response.scalingPolicies();
    }

    List<ScalingActivity> activities() {
        DescribeScalingActivitiesResponse response = scaling.describeScalingActivities(request -> request
                .serviceNamespace("dynamodb").maxResults(50));
        assertNull(response.nextToken());
        return response.scalingActivities();
    }

    TableDescription describe() {
        return describe(table);
    }

    TableDescription describe(String name) {
        return dynamo.describeTable(request -> request.tableName(name)).table();
    }

    /** The policy request for the owned target, of {@code type} and target {@code value} when given. */
    PutScalingPolicyRequest request(String type, Double value) {
        PutScalingPolicyRequest.Builder request = PutScalingPolicyRequest.builder().serviceNamespace("dynamodb")
                .resourceId(resource).scalableDimension(dimension).policyName(policyName);
        if (type != null) {
            request.policyType(type);
        }
        if (value != null) {
            request.targetTrackingScalingPolicyConfiguration(configuration -> configuration.targetValue(value)
                    .predefinedMetricSpecification(metric -> metric.predefinedMetricType(metricType())));
        }
        if ("StepScaling".equals(type)) {
            request.stepScalingPolicyConfiguration(configuration -> configuration.adjustmentType("ChangeInCapacity")
                    .cooldown(0).metricAggregationType("Average")
                    .stepAdjustments(adjustment -> adjustment.metricIntervalLowerBound(0.0).scalingAdjustment(1)));
        }
        if ("PredictiveScaling".equals(type)) {
            request.predictiveScalingPolicyConfiguration(configuration -> configuration.mode("ForecastOnly")
                    .metricSpecifications(metric -> metric.targetValue(50.0)
                            .predefinedMetricPairSpecification(pair -> pair.predefinedMetricType("ECSServiceCPUUtilization"))));
        }
        return request.build();
    }

    /** The predefined utilization metric of the owned target's dimension. */
    String metricType() {
        return "DynamoDB" + capacityUnit() + "CapacityUtilization";
    }

    /**
     * Admits {@code attempted} against a fixed-capacity target, after creating the policy with
     * {@code seed} when one is given, and checks a refusal with {@code error} and {@code message}
     * retains every SDK resource definition, while an admission leaves exactly the owned policy at
     * {@code expected} with its four managed alarms, keeping identity and alarms when
     * {@code unchanged} and the policy identity while rotating alarm names when changed. Neither may
     * change capacity, start a scaling activity or write data, metrics or alarm state.
     * {@code successAssertions} adds checks on the before and after snapshots of an admission.
     */
    void assertAdmission(String caseName, PutScalingPolicyRequest seed, PutScalingPolicyRequest attempted,
                         String error, String message, double expected, boolean unchanged,
                         BiFunction<Snapshot, Snapshot, List<Executable>> successAssertions) {
        if (seed != null) {
            PutScalingPolicyResponse initial = scaling.putScalingPolicy(seed);
            assertEquals(200, initial.sdkHttpResponse().statusCode());
            policyArn = initial.policyARN();
            assertTrue(policyArn.contains(":" + account + ":scalingPolicy:"));
            List<ScalingPolicy> current = policies();
            assertEquals(1, current.size());
        }
        Snapshot before = snapshot();
        Attempt attempt = put(attempted);
        Snapshot after = snapshot();
        for (ScalingPolicy policy : after.policies()) {
            assertEquals(policyName, policy.policyName());
            assertEquals(resource, policy.resourceId());
            assertEquals(dimension, policy.scalableDimensionAsString());
        }
        List<Executable> assertions = new ArrayList<>();
        assertions.add(() -> assertEquals(before.table(), after.table(), "Complete SDK table metadata is unchanged"));
        assertions.add(() -> assertEquals(before.targets(), after.targets()));
        assertions.add(() -> assertEquals(before.activities(), after.activities()));
        assertions.add(() -> assertEquals(List.of(), after.activities(), "Fixed-capacity admission is not scaling"));
        assertions.add(() -> assertFixedCapacity(after.table()));
        if (error != null) {
            assertions.add(() -> assertEquals(400, attempt.status()));
            assertions.add(() -> assertEquals(error, attempt.code()));
            assertions.add(() -> assertEquals(message, attempt.message()));
            assertions.add(() -> assertEquals(before, after, "Every captured SDK resource definition is retained"));
        } else {
            assertions.add(() -> assertEquals(200, attempt.status()));
            assertions.add(() -> assertNull(attempt.code()));
            assertions.add(() -> assertEquals(1, after.policies().size()));
            assertions.add(() -> assertPolicy(after, expected));
            assertions.add(() -> assertManagedAlarms(after, expected));
            assertions.addAll(successAssertions.apply(before, after));
            if (unchanged) {
                assertions.add(() -> assertEquals(before, after, "An unchanged update preserves complete definitions"));
                assertions.add(() -> assertEquals(alarmIdentities(before), alarmIdentities(after)));
            } else if (seed != null) {
                assertions.add(() -> assertEquals(before.policies().getFirst().policyARN(),
                        after.policies().getFirst().policyARN()));
                assertions.add(() -> assertEquals(before.policies().getFirst().creationTime(),
                        after.policies().getFirst().creationTime()));
                assertions.add(() -> assertTrue(alarmIdentities(before).keySet().stream()
                        .noneMatch(alarmIdentities(after)::containsKey), "Changed configuration replaces prior alarm names"));
            }
        }
        assertions.add(() -> assertTrue(Collections.disjoint(wire.operations(), Set.of("PutItem", "UpdateItem",
                "PutMetricData", "SetAlarmState", "UpdateTable"))));
        assertAll("Qualified bounded policy admission contract: " + caseName, assertions);
    }

    private Attempt put(PutScalingPolicyRequest attempted) {
        try {
            PutScalingPolicyResponse response = scaling.putScalingPolicy(attempted);
            if (policyArn == null) {
                policyArn = response.policyARN();
            }
            return new Attempt(response.sdkHttpResponse().statusCode(), null, null);
        } catch (ApplicationAutoScalingException failure) {
            return new Attempt(failure.statusCode(), failure.awsErrorDetails().errorCode(),
                    failure.awsErrorDetails().errorMessage());
        }
    }

    private Snapshot snapshot() {
        return new Snapshot(describe(), targets(), policies(), activities(), alarms());
    }

    private void assertPolicy(Snapshot state, double value) {
        ScalingPolicy policy = state.policies().getFirst();
        assertEquals(policyName, policy.policyName());
        assertEquals(resource, policy.resourceId());
        assertEquals(dimension, policy.scalableDimensionAsString());
        assertEquals(policyArn, policy.policyARN());
        assertEquals("TargetTrackingScaling", policy.policyTypeAsString());
        assertEquals(value, policy.targetTrackingScalingPolicyConfiguration().targetValue());
        assertEquals(metricType(), policy.targetTrackingScalingPolicyConfiguration()
                .predefinedMetricSpecification().predefinedMetricTypeAsString());
    }

    private void assertManagedAlarms(Snapshot state, double value) {
        assertEquals(4, state.alarms().size());
        Map<String, String> described = alarmIdentities(state);
        assertEquals(state.policies().getFirst().alarms().stream()
                .collect(Collectors.toMap(Alarm::alarmName, Alarm::alarmARN)), described);
        Map<String, MetricAlarm> kinds = state.alarms().stream().collect(Collectors.toMap(
                alarm -> alarm.metricName() + ":" + alarm.comparisonOperatorAsString(), alarm -> alarm));
        String consumed = "Consumed" + capacityUnit() + "CapacityUnits";
        String provisioned = "Provisioned" + capacityUnit() + "CapacityUnits";
        assertEquals(Set.of(consumed + ":GreaterThanThreshold", consumed + ":LessThanThreshold",
                provisioned + ":GreaterThanThreshold", provisioned + ":LessThanThreshold"), kinds.keySet());
        for (MetricAlarm alarm : state.alarms()) {
            boolean usage = consumed.equals(alarm.metricName());
            boolean high = "GreaterThanThreshold".equals(alarm.comparisonOperatorAsString());
            assertEquals("AWS/DynamoDB", alarm.namespace());
            assertEquals(Map.of("TableName", table), alarm.dimensions().stream()
                    .collect(Collectors.toMap(Dimension::name, Dimension::value)));
            assertEquals(usage ? "Sum" : "Average", alarm.statisticAsString());
            assertEquals(usage ? 60 : 300, alarm.period());
            assertEquals(usage ? high ? 2 : 15 : 3, alarm.evaluationPeriods());
            double threshold = usage ? 60.0 * (high ? value : Math.max(5, value - 20)) / 100 : 1.0;
            assertEquals(threshold, alarm.threshold(), 1e-12);
            assertEquals(List.of(policyArn), alarm.alarmActions());
            assertTrue(alarm.actionsEnabled());
            assertTrue(alarm.alarmArn().contains(":" + account + ":alarm:"));
        }
    }

    private String capacityUnit() {
        return dimension.endsWith(":ReadCapacityUnits") ? "Read" : "Write";
    }

    private static void assertFixedCapacity(TableDescription table) {
        assertEquals(1L, table.provisionedThroughput().readCapacityUnits());
        assertEquals(1L, table.provisionedThroughput().writeCapacityUnits());
        assertEquals(1, table.globalSecondaryIndexes().size());
        assertEquals(1L, table.globalSecondaryIndexes().getFirst().provisionedThroughput().readCapacityUnits());
        assertEquals(1L, table.globalSecondaryIndexes().getFirst().provisionedThroughput().writeCapacityUnits());
    }

    private static Map<String, String> alarmIdentities(Snapshot state) {
        return state.alarms().stream().collect(Collectors.toMap(MetricAlarm::alarmName, MetricAlarm::alarmArn));
    }

    private record Attempt(int status, String code, String message) {}

    record Snapshot(TableDescription table, List<ScalableTarget> targets, List<ScalingPolicy> policies,
                    List<ScalingActivity> activities, List<MetricAlarm> alarms) {}
}
