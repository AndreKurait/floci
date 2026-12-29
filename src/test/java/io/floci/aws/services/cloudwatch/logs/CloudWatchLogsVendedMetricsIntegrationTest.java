package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;

import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What a log group takes in shows in its AWS/Logs metrics, with no PutMetricData. The server's own tick may publish it
 * before a test does, so each test adds up all that the group has.
 */
@QuarkusTest
class CloudWatchLogsVendedMetricsIntegrationTest {

    private static final String LOGS_JSON = "application/x-amz-json-1.1";
    private static final String METRICS_JSON = "application/x-amz-json-1.0";
    private static final String GROUP = "/vended-metrics/orders";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "444455556666";
    /** The publisher takes each minute once, so each tick of this class is a later one. */
    private static Instant lastTick = Instant.EPOCH;

    @Inject
    CloudWatchLogsMetricsPublisher publisher;

    @Inject
    CloudWatchLogsContainerLogSink services;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteTheLogGroup() {
        given().contentType(LOGS_JSON).header("X-Amz-Target", "Logs_20140328.DeleteLogGroup")
                .body("{\"logGroupName\":\"" + GROUP + "\"}").when().post("/");
    }

    @Test
    void putLogEventsShowsInTheMetricsOfItsLogGroup() {
        Instant sent = Instant.now();
        call(LOGS_JSON, "Logs_20140328.CreateLogGroup", "{\"logGroupName\":\"" + GROUP + "\"}");
        call(LOGS_JSON, "Logs_20140328.CreateLogStream",
                "{\"logGroupName\":\"" + GROUP + "\",\"logStreamName\":\"s\"}");
        call(LOGS_JSON, "Logs_20140328.PutLogEvents", """
                {"logGroupName":"%s","logStreamName":"s","logEvents":[
                 {"timestamp":%d,"message":"one"},{"timestamp":%d,"message":"three"}]}
                """.formatted(GROUP, sent.toEpochMilli(), sent.toEpochMilli()));

        tick();

        assertEquals(2, sum("IncomingLogEvents", sent));
        assertEquals(3 + 5, sum("IncomingBytes", sent));
    }

    @Test
    void whatAServiceWritesCountsInTheAccountAndRegionOfItsLogGroupThoughItIsDeleted() {
        String group = "/vended-metrics/service-" + System.nanoTime();
        Instant sent = Instant.now();
        services.ensureGroup(OTHER_ACCOUNT, group, null, "eu-west-1");
        services.ensureStream(OTHER_ACCOUNT, group, "s", "eu-west-1");
        services.putEvents(OTHER_ACCOUNT, group, "s", List.of(new ContainerLogSink.Event(sent.toEpochMilli(), "one"),
                new ContainerLogSink.Event(sent.toEpochMilli(), "three")), "eu-west-1");
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), OTHER_ACCOUNT,
                Region.EU_WEST_1)) {
            logs.deleteLogGroup(request -> request.logGroupName(group));
        }

        // The first tick has what it took in, the second nothing more.
        for (int minute = 0; minute < 2; minute++) {
            tick();
            assertEquals(2, sum(OTHER_ACCOUNT, Region.EU_WEST_1, "IncomingLogEvents", group, sent));
            assertEquals(3 + 5, sum(OTHER_ACCOUNT, Region.EU_WEST_1, "IncomingBytes", group, sent));
            assertEquals(0, sum(ACCOUNT, Region.EU_WEST_1, "IncomingLogEvents", group, sent));
            assertEquals(0, sum(OTHER_ACCOUNT, Region.US_EAST_1, "IncomingLogEvents", group, sent));
        }
    }

    @Test
    void putLogEventsPublishesAcceptedEventsToTheGroupAndAccount() {
        String account = TestAccounts.randomId();
        String group = "/incoming-events/orders";
        Instant sent = Instant.now();
        long earlier = sent.minusSeconds(600).toEpochMilli();
        InputLogEvent first = InputLogEvent.builder().timestamp(earlier).message("one").build();
        InputLogEvent second = InputLogEvent.builder().timestamp(earlier + 1).message("two").build();
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1);
             CloudWatchClient metrics = AwsTestClients.create(CloudWatchClient.builder(), account, Region.US_EAST_1)) {
            logs.createLogGroup(request -> request.logGroupName(group));
            try {
                logs.createLogStream(request -> request.logGroupName(group).logStreamName("stream"));
                assertThrows(InvalidParameterException.class, () -> logs.putLogEvents(request -> request
                        .logGroupName(group).logStreamName("stream").logEvents(second, first)));
                logs.putLogEvents(request -> request.logGroupName(group).logStreamName("stream").logEvents(first, second));
                tick();

                Dimension dimension = Dimension.builder().name("LogGroupName").value(group).build();
                assertEquals(2.0, count(metrics, sent, List.of(dimension)));
                assertEquals(2.0, count(metrics, sent, List.of()));
            } finally {
                logs.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    private void tick() {
        Instant now = Instant.now();
        lastTick = (now.isAfter(lastTick) ? now : lastTick).plusSeconds(60);
        publisher.publish(lastTick);
    }

    private static double sum(String account, Region region, String metricName, String group, Instant sent) {
        try (CloudWatchClient metrics = AwsTestClients.create(CloudWatchClient.builder(), account, region)) {
            return metrics.getMetricStatistics(request -> request.namespace("AWS/Logs").metricName(metricName)
                            .dimensions(dimension -> dimension.name("LogGroupName").value(group)).period(60)
                            .statistics(Statistic.SUM).startTime(sent.minusSeconds(120)).endTime(sent.plusSeconds(600)))
                    .datapoints().stream().mapToDouble(Datapoint::sum).sum();
        }
    }

    private static double count(CloudWatchClient metrics, Instant sent, List<Dimension> dimensions) {
        return metrics.getMetricStatistics(request -> request.namespace("AWS/Logs").metricName("IncomingLogEvents")
                        .dimensions(dimensions).period(60).statistics(Statistic.SUM)
                        .startTime(sent.minusSeconds(60)).endTime(sent.plusSeconds(120)))
                .datapoints().stream().mapToDouble(Datapoint::sum).sum();
    }

    private static double sum(String metricName, Instant sent) {
        Response data = call(METRICS_JSON, "GraniteServiceVersion20100801.GetMetricData", """
                {"StartTime":%d,"EndTime":%d,"MetricDataQueries":[{"Id":"m","MetricStat":{"Metric":{
                 "Namespace":"AWS/Logs","MetricName":"%s","Dimensions":[{"Name":"LogGroupName","Value":"%s"}]},
                 "Period":60,"Stat":"Sum"}}]}
                """.formatted(sent.minusSeconds(120).getEpochSecond(), sent.plusSeconds(600).getEpochSecond(),
                metricName, GROUP));
        List<Double> values = data.jsonPath().getList("MetricDataResults[0].Values", Double.class);
        return values.stream().mapToDouble(Double::doubleValue).sum();
    }

    private static Response call(String contentType, String target, String body) {
        return given().contentType(contentType).header("X-Amz-Target", target).body(body)
                .when().post("/")
                .then().statusCode(200)
                .extract().response();
    }
}
