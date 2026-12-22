package io.floci.aws.services.dynamodb;

import io.floci.aws.services.cloudwatch.metrics.AlarmEvaluator;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PolicyWorkloadTimeline;
import io.floci.aws.testing.SdkWireCapture;
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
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
import software.amazon.awssdk.services.dynamodb.model.ListTablesResponse;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The owned scope a DynamoDB capacity or policy integration test works in: a fresh account, the
 * owned table (the policy tests' provisioned table with the {@link #INDEX} index, or one a test
 * describes) and any other tables it creates, at most one scalable target and one target-tracking
 * policy with the alarms it manages, and the SDK clients that reach them with bounded timeouts, no
 * retries and every exchange captured. {@link #independentlyRemoveOwnedResourcesThenSaveCapture}
 * removes each owned resource on its own, so one failed step never hides another, verifies the
 * account is empty again, saves the capture and then fails with every cleanup failure it met.
 */
final class DynamoDbOwnedScope {
    static final String INDEX = "focused";

    LongSupplier cleanupNanoTime = System::nanoTime;
    final String table;
    final String policyName;
    final SdkWireCapture wire = new SdkWireCapture(524288).hosts("localhost", "127.0.0.1", "::1");
    final Map<String, Object> observations = new LinkedHashMap<>();
    private final Map<String, String> ownedAlarms = new LinkedHashMap<>();
    private final Map<String, TableDescription> otherTables = new LinkedHashMap<>();
    private final List<Runnable> ownedCleanup = new ArrayList<>();
    private final String wireDirectory;
    private PolicyWorkloadTimeline timeline;
    DynamoDbClient dynamo;
    CloudWatchClient metrics;
    ApplicationAutoScalingClient scaling;
    TableDescription initialTable;
    String account;
    String policyArn;
    String resource;
    String dimension;
    List<ScalableTarget> initialTargets;
    private boolean createAttempted;
    private boolean targetAttempted;
    private boolean policyAttempted;
    private boolean cleaning;
    private int forwardCalls;
    private int cleanupCalls;

    /**
     * A scope naming its table and policy {@code prefix} plus a random suffix, saving its capture
     * under {@code target/<wireDirectory>}. With {@code boundedExchanges} the forward test and the
     * cleanup may each send at most 150 requests.
     */
    DynamoDbOwnedScope(String prefix, String wireDirectory, boolean boundedExchanges) {
        this.table = prefix + UUID.randomUUID();
        this.policyName = prefix + UUID.randomUUID();
        this.wireDirectory = wireDirectory;
        if (boundedExchanges) {
            wire.budget(() -> assertTrue((cleaning ? cleanupCalls++ : forwardCalls++) < 150,
                    "Independent bounded forward and cleanup exchanges"));
        }
    }

    /**
     * Opens the clients in a fresh account, with Application Auto Scaling when {@code withScaling},
     * and checks the account starts with no table, target, policy, scaling activity or alarm. A
     * {@code clock}, when given, stamps each captured exchange with its controlled instant.
     */
    void open(PolicyWorkloadTimeline clock, boolean withScaling) {
        timeline = clock;
        if (timeline != null) {
            wire.instant(() -> timeline.clock().instant());
        }
        account = Long.toString(ThreadLocalRandom.current().nextLong(740000000000L, 749999999999L));
        dynamo = client(DynamoDbClient.builder(), account, Region.US_EAST_1);
        metrics = client(CloudWatchClient.builder(), account, Region.US_EAST_1);
        if (withScaling) {
            scaling = client(ApplicationAutoScalingClient.builder(), account, Region.US_EAST_1);
        }
        observations.put("account", account);
        observations.put("reservedTable", table);
        ListTablesResponse tables = dynamo.listTables();
        assertNull(tables.lastEvaluatedTableName());
        assertEquals(List.of(), tables.tableNames());
        if (scaling != null) {
            observations.put("reservedPolicy", policyName);
            assertEquals(List.of(), targets());
            assertEquals(List.of(), policies());
            assertEquals(List.of(), activities());
        }
        assertAlarmInventoryEmpty();
    }

    /** Moves the controlled clock forward to the start of the next five-minute window. */
    void advanceToNextFiveMinuteWindow() {
        long seconds = timeline.clock().instant().getEpochSecond();
        timeline.advance(Duration.between(timeline.clock().instant(), Instant.ofEpochSecond((seconds / 300 + 1) * 300)));
    }

    /**
     * Creates the table, its index provisioned alike with {@code capacity} read and write units, waits
     * for it to become active, and checks the controlled clock drives exactly one of each clocked bean.
     */
    void createTable(long capacity, BeanManager beans) {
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

    /** Creates the owned table as {@code request} describes, waits for it to become active and records its identity. */
    void createTable(CreateTableRequest request) {
        assertEquals(table, request.tableName());
        createAttempted = true;
        initialTable = createActive(request);
        observations.put("tableId", initialTable.tableId());
    }

    /** Creates another owned table as {@code request} describes, removed in the cleanup before the scope's own table. */
    void createOtherTable(CreateTableRequest request) {
        String name = request.tableName();
        alsoRemove(() -> removeTable(name, otherTables.get(name)));
        otherTables.put(name, createActive(request));
    }

    /** The other owned tables as they were when they became active, by name. */
    Map<String, TableDescription> otherTables() {
        return otherTables;
    }

    private TableDescription createActive(CreateTableRequest request) {
        dynamo.createTable(request);
        await().pollInSameThread().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(50)).untilAsserted(() ->
                assertEquals("ACTIVE", describe(request.tableName()).tableStatusAsString()));
        TableDescription active = describe(request.tableName());
        assertNotNull(active.tableId());
        return active;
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
        observations.put("resourceId", resource);
        observations.put("scalableDimension", dimension);
        targetAttempted = true;
        scaling.registerScalableTarget(request -> request.serviceNamespace("dynamodb").resourceId(resource)
                .scalableDimension(dimension).minCapacity(1).maxCapacity(maxCapacity));
        initialTargets = targets();
        assertEquals(1, initialTargets.size());
        assertEquals(resource, initialTargets.getFirst().resourceId());
        assertEquals(dimension, initialTargets.getFirst().scalableDimensionAsString());
        assertTrue(initialTargets.getFirst().scalableTargetARN().contains(":" + account + ":"));
    }

    /** Marks the owned policy as attempted, so the cleanup looks for it and the alarms it manages. */
    void markPolicyAttempted() {
        policyAttempted = true;
    }

    /** Runs {@code removal} first in the cleanup, for a resource the test owns beyond the shared scope. */
    void alsoRemove(Runnable removal) {
        ownedCleanup.add(removal);
    }

    /** Records the alarms {@code policy} manages, failing when a known alarm changed its ARN. */
    void rememberAlarms(ScalingPolicy policy) {
        for (Alarm alarm : policy.alarms()) {
            assertNotNull(alarm.alarmName());
            assertNotNull(alarm.alarmARN());
            String previous = ownedAlarms.putIfAbsent(alarm.alarmName(), alarm.alarmARN());
            if (previous != null) {
                assertEquals(previous, alarm.alarmARN());
            }
        }
    }

    Map<String, String> ownedAlarms() {
        return ownedAlarms;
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
        assertNull(response.nextToken(), "Fresh owned scope contains at most one target");
        return response.scalableTargets();
    }

    List<ScalingPolicy> policies() {
        DescribeScalingPoliciesResponse response = scaling.describeScalingPolicies(request -> request
                .serviceNamespace("dynamodb").maxResults(10));
        assertNull(response.nextToken(), "Fresh owned scope contains at most one policy");
        return response.scalingPolicies();
    }

    List<ScalingActivity> activities() {
        DescribeScalingActivitiesResponse response = scaling.describeScalingActivities(request -> request
                .serviceNamespace("dynamodb").maxResults(50));
        assertNull(response.nextToken(), "Two expected changes fit one bounded page");
        return response.scalingActivities();
    }

    TableDescription describe() {
        return describe(table);
    }

    TableDescription describe(String name) {
        return dynamo.describeTable(request -> request.tableName(name)).table();
    }

    void assertAlarmInventoryEmpty() {
        DescribeAlarmsResponse response = metrics.describeAlarms(request -> request.alarmTypesWithStrings("MetricAlarm", "CompositeAlarm"));
        assertNull(response.nextToken());
        assertEquals(List.of(), response.metricAlarms());
        assertEquals(List.of(), response.compositeAlarms());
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
        observations.put("case", caseName);
        policyAttempted = true;
        if (seed != null) {
            PutScalingPolicyResponse initial = scaling.putScalingPolicy(seed);
            assertEquals(200, initial.sdkHttpResponse().statusCode());
            policyArn = initial.policyARN();
            assertTrue(policyArn.contains(":" + account + ":scalingPolicy:"));
            List<ScalingPolicy> current = policies();
            assertEquals(1, current.size());
            rememberAlarms(current.getFirst());
        }
        Snapshot before = snapshot("before");
        int attemptIndex = wire.calls().size();
        Attempt attempt = put(attempted);
        observations.put("attemptIndex", attemptIndex);
        observations.put("attemptStatus", attempt.status());
        observations.put("attemptCode", attempt.code() == null ? "" : attempt.code());
        Snapshot after = snapshot("after");
        for (ScalingPolicy policy : after.policies()) {
            assertEquals(policyName, policy.policyName());
            assertEquals(resource, policy.resourceId());
            assertEquals(dimension, policy.scalableDimensionAsString());
            rememberAlarms(policy);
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
        assertions.add(() -> assertTrue(wire.calls().stream().noneMatch(row -> Set.of("PutItem", "UpdateItem",
                "PutMetricData", "SetAlarmState", "UpdateTable").contains(row.get("operation")))));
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

    private Snapshot snapshot(String label) {
        int start = wire.calls().size();
        TableDescription tableState = describe();
        List<ScalableTarget> targetState = targets();
        List<ScalingPolicy> policyState = policies();
        List<ScalingActivity> activityState = activities();
        List<MetricAlarm> alarmState = alarms();
        observations.put(label + "Start", start);
        observations.put(label + "End", wire.calls().size());
        return new Snapshot(tableState, targetState, policyState, activityState, alarmState);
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

    void independentlyRemoveOwnedResourcesThenSaveCapture() throws IOException {
        cleaning = true;
        List<Throwable> failures = new ArrayList<>();
        try {
            for (Runnable removal : ownedCleanup) {
                cleanup(failures, removal);
            }
            if (scaling != null && policyAttempted) {
                cleanup(failures, () -> {
                    List<ScalingPolicy> current = policies();
                    for (ScalingPolicy policy : current) {
                        assertEquals(policyName, policy.policyName());
                        assertEquals(resource, policy.resourceId());
                        assertEquals(dimension, policy.scalableDimensionAsString());
                        if (policyArn != null) {
                            assertEquals(policyArn, policy.policyARN());
                        }
                        for (Alarm alarm : policy.alarms()) {
                            String existing = ownedAlarms.putIfAbsent(alarm.alarmName(), alarm.alarmARN());
                            if (existing != null) {
                                assertEquals(existing, alarm.alarmARN());
                            }
                        }
                        scaling.deleteScalingPolicy(request -> request.serviceNamespace("dynamodb")
                                .resourceId(resource).scalableDimension(dimension).policyName(policyName));
                    }
                });
            }
            if (scaling != null && targetAttempted) {
                cleanup(failures, () -> {
                    List<ScalableTarget> current = targets();
                    for (ScalableTarget target : current) {
                        assertEquals(resource, target.resourceId());
                        assertEquals(dimension, target.scalableDimensionAsString());
                        if (initialTargets != null && !initialTargets.isEmpty()) {
                            assertEquals(initialTargets.getFirst().scalableTargetARN(), target.scalableTargetARN());
                        }
                        scaling.deregisterScalableTarget(request -> request.serviceNamespace("dynamodb")
                                .resourceId(resource).scalableDimension(dimension));
                    }
                });
            }
            if (metrics != null) {
                if (policyAttempted) {
                    cleanup(failures, () -> {
                        for (MetricAlarm alarm : alarms()) {
                            cleanup(failures, () -> {
                                assertTrue(alarm.alarmArn().contains(":" + account + ":alarm:"));
                                assertTrue(alarm.alarmName().startsWith("TargetTracking-" + resource + "-"));
                                assertEquals(1, alarm.alarmActions().size());
                                String action = alarm.alarmActions().getFirst();
                                assertTrue(action.contains(":" + account + ":scalingPolicy:"));
                                assertTrue(action.endsWith(":resource/dynamodb/" + resource + ":policyName/" + policyName));
                                if (policyArn != null) {
                                    assertEquals(policyArn, action);
                                }
                                String existing = ownedAlarms.putIfAbsent(alarm.alarmName(), alarm.alarmArn());
                                if (existing != null) {
                                    assertEquals(existing, alarm.alarmArn());
                                }
                            });
                        }
                    });
                }
                for (Map.Entry<String, String> owned : ownedAlarms.entrySet()) {
                    cleanup(failures, () -> {
                        DescribeAlarmsResponse current = metrics.describeAlarms(request -> request.alarmNames(owned.getKey()));
                        assertNull(current.nextToken());
                        assertEquals(List.of(), current.compositeAlarms());
                        for (MetricAlarm alarm : current.metricAlarms()) {
                            assertEquals(owned.getKey(), alarm.alarmName());
                            assertEquals(owned.getValue(), alarm.alarmArn());
                            assertEquals(1, alarm.alarmActions().size());
                            String action = alarm.alarmActions().getFirst();
                            assertTrue(action.contains(":" + account + ":scalingPolicy:"));
                            assertTrue(action.endsWith(":resource/dynamodb/" + resource + ":policyName/" + policyName));
                            if (policyArn != null) {
                                assertEquals(policyArn, action);
                            }
                            metrics.deleteAlarms(request -> request.alarmNames(owned.getKey()));
                        }
                    });
                }
                cleanup(failures, this::assertAlarmInventoryEmpty);
            }
            if (scaling != null) {
                cleanup(failures, () -> assertEquals(List.of(), policies()));
                cleanup(failures, () -> assertEquals(List.of(), targets()));
                cleanup(failures, () -> observations.put("retainedActivityIds",
                        activities().stream().map(ScalingActivity::activityId).toList()));
            }
            if (dynamo != null && createAttempted) {
                cleanup(failures, () -> removeTable(table, initialTable));
            }
            if (dynamo != null) {
                cleanup(failures, () -> {
                    ListTablesResponse response = dynamo.listTables();
                    assertNull(response.lastEvaluatedTableName());
                    assertEquals(List.of(), response.tableNames());
                });
            }
            observations.put("cleanupFailures", failures.stream().map(Throwable::toString).toList());
        } finally {
            try {
                wire.save(Path.of("target", wireDirectory, table + ".json"),
                        Map.of("table", table, "observations", observations));
            } catch (Throwable failure) {
                failures.add(failure);
            } finally {
                if (dynamo != null) {
                    dynamo.close();
                }
                if (metrics != null) {
                    metrics.close();
                }
                if (scaling != null) {
                    scaling.close();
                }
            }
        }
        if (!failures.isEmpty()) {
            AssertionError failure = new AssertionError("Owned DynamoDB scope cleanup failed");
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private static void cleanup(List<Throwable> failures, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            failures.add(failure);
        }
    }

    /**
     * Deletes the owned table {@code name} within the cleanup deadline and waits until it is gone,
     * failing when the table found is not the one created ({@code initial}). A table already
     * deleting, or whose deletion was acknowledged, is only polled for absence.
     */
    private void removeTable(String name, TableDescription initial) {
        AtomicBoolean deletionAcknowledged = new AtomicBoolean();
        DynamoDbCleanupDeadline deadline = new DynamoDbCleanupDeadline(cleanupNanoTime);
        await().pollInSameThread().atMost(Duration.ofSeconds(3))
                .pollInterval(Duration.ofMillis(50)).ignoreExceptionsInstanceOf(SdkClientException.class)
                .until(() -> {
                    try {
                        AwsRequestOverrideConfiguration describeTimeout = deadline.requestTimeout();
                        TableDescription current = dynamo.describeTable(request -> request.tableName(name)
                                .overrideConfiguration(describeTimeout)).table();
                        if (initial != null && initial.tableId() != null) {
                            assertEquals(initial.tableId(), current.tableId());
                        }
                        if (!deletionAcknowledged.get() && current.tableStatus() != TableStatus.DELETING) {
                            AwsRequestOverrideConfiguration deleteTimeout = deadline.requestTimeout();
                            dynamo.deleteTable(request -> request.tableName(name)
                                    .overrideConfiguration(deleteTimeout));
                            deletionAcknowledged.set(true);
                        }
                        return false;
                    } catch (ResourceNotFoundException absent) {
                        assertEquals(400, absent.statusCode());
                        return true;
                    }
                });
    }

    /** A client for {@code owner} in {@code region}, with the scope's timeouts, no retries and its capture. */
    <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C client(B builder, String owner, Region region) {
        return AwsTestClients.create(builder.overrideConfiguration(config -> config
                        .apiCallTimeout(Duration.ofSeconds(8)).apiCallAttemptTimeout(Duration.ofSeconds(6))
                        .retryPolicy(RetryPolicy.none()).addExecutionInterceptor(wire)),
                owner, region, UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(5)));
    }
}
