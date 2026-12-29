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
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.Alarm;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalableTargetsResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalingActivitiesResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalingPoliciesResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.DescribeAlarmsResponse;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.LocalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static software.amazon.awssdk.services.dynamodb.model.AttributeValue.fromS;

/**
 * What a DynamoDB capacity or policy test works in: an account of its own with a table, at most one
 * scalable target, and the clients for them, whose exchanges {@link #wire} keeps.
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
    /** The minute before the test's own. */
    final Instant start = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 60 * 60 - 60);
    TableDescription initialTable;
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

    static List<AttributeDefinition> attributes(String... names) {
        return Stream.of(names).map(name -> AttributeDefinition.builder()
                .attributeName(name).attributeType("S").build()).toList();
    }

    /** The partition key {@code names} begins with, and the sort key if there is a second name. */
    static List<KeySchemaElement> keys(String... names) {
        return IntStream.range(0, names.length).mapToObj(place -> KeySchemaElement.builder()
                .attributeName(names[place]).keyType(place == 0 ? "HASH" : "RANGE").build()).toList();
    }

    static ProvisionedThroughput units(long read, long write) {
        return ProvisionedThroughput.builder().readCapacityUnits(read).writeCapacityUnits(write).build();
    }

    /** A table with its {@link #INDEX} on {@code gk}, on demand where the units are null. */
    static CreateTableRequest.Builder indexedTable(String name, ProvisionedThroughput tableUnits,
                                                   ProvisionedThroughput indexUnits, String... keys) {
        return CreateTableRequest.builder().tableName(name)
                .attributeDefinitions(Stream.concat(attributes(keys).stream(), attributes("gk").stream()).toList())
                .keySchema(keys(keys)).billingMode(tableUnits == null ? "PAY_PER_REQUEST" : "PROVISIONED")
                .provisionedThroughput(tableUnits)
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName(INDEX).keySchema(keys("gk"))
                        .projection(projection -> projection.projectionType("ALL"))
                        .provisionedThroughput(indexUnits).build());
    }

    /** An index on {@code pk} and {@code lk} holding the keys and the {@code included} attributes. */
    static LocalSecondaryIndex localIndex(String name, String... included) {
        Projection.Builder projection = Projection.builder().projectionType("KEYS_ONLY");
        if (included.length > 0) {
            projection.projectionType("INCLUDE").nonKeyAttributes(included);
        }
        return LocalSecondaryIndex.builder().indexName(name).keySchema(keys("pk", "lk"))
                .projection(projection.build()).build();
    }

    /** The key of an item in a table keyed by {@code pk} and {@code sk}. */
    static Map<String, AttributeValue> key(String sort) {
        return Map.of("pk", fromS("owned"), "sk", fromS(sort));
    }

    /**
     * Creates the policy tests' table, provisioned as its index is with {@code capacity} units, and checks
     * the controlled clock drives exactly one of each clocked bean.
     */
    void createTable(long capacity, PolicyWorkloadTimeline timeline, BeanManager beans) {
        createTable(indexedTable(table, units(capacity, capacity), units(capacity, capacity), "pk").build());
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

    /** {@code table} without the counts and sizes DynamoDB updates asynchronously, its own and every index's. */
    static TableDescription configuration(TableDescription table) {
        return table.toBuilder().itemCount(null).tableSizeBytes(null)
                .localSecondaryIndexes(table.localSecondaryIndexes().stream()
                        .map(index -> index.toBuilder().itemCount(null).indexSizeBytes(null).build()).toList())
                .globalSecondaryIndexes(table.globalSecondaryIndexes().stream()
                        .map(index -> index.toBuilder().itemCount(null).indexSizeBytes(null).build()).toList())
                .build();
    }

    void assertTableUnchanged() {
        assertEquals(configuration(initialTable), configuration(describe()));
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

    static Dimension dimension(String name, String value) {
        return Dimension.builder().name(name).value(value).build();
    }

    List<Dimension> dimensions(boolean index) {
        return dimensions(table, index);
    }

    /** The metric dimensions of table {@code name}, or of its {@link #INDEX} index when {@code index}. */
    static List<Dimension> dimensions(String name, boolean index) {
        return index ? List.of(dimension("TableName", name), dimension("GlobalSecondaryIndexName", INDEX))
                : List.of(dimension("TableName", name));
    }

    /** The sums of {@code metric} in each minute since {@link #start}, as {@code client} reads them. */
    List<Datapoint> sums(CloudWatchClient client, String metric, List<Dimension> dimensions) {
        return datapoints(client, metric, dimensions, start, Instant.now().plusSeconds(60), 60, "Sum");
    }

    static List<Datapoint> datapoints(CloudWatchClient client, String metric, List<Dimension> dimensions,
                                      Instant from, Instant to, int period, String statistic) {
        return client.getMetricStatistics(request -> request.namespace("AWS/DynamoDB").metricName(metric)
                .dimensions(dimensions).startTime(from).endTime(to).period(period)
                .statisticsWithStrings(statistic)).datapoints();
    }

    /** All that {@code metric} counted since {@link #start}. */
    double total(String metric, List<Dimension> dimensions) {
        return sums(metrics, metric, dimensions).stream().mapToDouble(Datapoint::sum).sum();
    }

    /** That the minute from {@code minute} on has one point, whose sum is {@code expected}. */
    void assertMinute(String metric, boolean index, Instant minute, double expected) {
        List<Datapoint> points = datapoints(metrics, metric, dimensions(index),
                minute, minute.plusSeconds(59), 60, "Sum");
        assertEquals(1, points.size());
        assertEquals(minute, points.getFirst().timestamp());
        assertEquals(expected, points.getFirst().sum());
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

    /** A target-tracking policy for the owned target, holding {@code target} percent of its utilization. */
    PutScalingPolicyRequest targetTracking(double target) {
        return PutScalingPolicyRequest.builder().serviceNamespace("dynamodb").resourceId(resource)
                .scalableDimension(dimension).policyName(policyName).policyType("TargetTrackingScaling")
                .targetTrackingScalingPolicyConfiguration(configuration -> configuration.targetValue(target)
                        .predefinedMetricSpecification(metric -> metric.predefinedMetricType(metricType()))).build();
    }

    /** The predefined utilization metric of the owned target's dimension. */
    String metricType() {
        return "DynamoDB" + capacityUnit() + "CapacityUtilization";
    }

    String capacityUnit() {
        return dimension.endsWith(":ReadCapacityUnits") ? "Read" : "Write";
    }

    /**
     * That {@code alarms} are the four {@code policy} names: they watch the owned target alone, for
     * {@code target} percent of its {@code capacity}.
     */
    void assertManagedAlarms(ScalingPolicy policy, List<MetricAlarm> alarms, double target, long capacity) {
        assertEquals(4, alarms.size());
        assertEquals(policy.alarms().stream().collect(Collectors.toMap(Alarm::alarmName, Alarm::alarmARN)),
                alarms.stream().collect(Collectors.toMap(MetricAlarm::alarmName, MetricAlarm::alarmArn)));
        String consumed = "Consumed" + capacityUnit() + "CapacityUnits";
        String provisioned = "Provisioned" + capacityUnit() + "CapacityUnits";
        assertEquals(Set.of(consumed + ":GreaterThanThreshold", consumed + ":LessThanThreshold",
                        provisioned + ":GreaterThanThreshold", provisioned + ":LessThanThreshold"),
                alarms.stream().map(alarm -> alarm.metricName() + ":" + alarm.comparisonOperatorAsString())
                        .collect(Collectors.toSet()));
        for (MetricAlarm alarm : alarms) {
            boolean usage = consumed.equals(alarm.metricName());
            boolean high = "GreaterThanThreshold".equals(alarm.comparisonOperatorAsString());
            assertEquals("AWS/DynamoDB", alarm.namespace());
            assertEquals(Set.copyOf(dimensions(dimension.startsWith("dynamodb:index:"))),
                    Set.copyOf(alarm.dimensions()));
            assertEquals(usage ? "Sum" : "Average", alarm.statisticAsString());
            assertEquals(usage ? 60 : 300, alarm.period());
            assertEquals(usage ? high ? 2 : 15 : 3, alarm.evaluationPeriods());
            assertEquals(usage ? capacity * 60.0 * (high ? target : Math.max(5, target - 20)) / 100 : capacity,
                    alarm.threshold(), 1e-12);
            assertEquals(List.of(policy.policyARN()), alarm.alarmActions());
            assertTrue(alarm.actionsEnabled());
            assertTrue(alarm.alarmArn().contains(":" + account + ":alarm:"));
        }
    }
}
