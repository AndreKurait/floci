package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A PutLogEvents call shows in the AWS/Logs metrics of its log group, with no PutMetricData. The server's own tick may
 * publish it before the test does, so the test adds up all that the group has.
 */
@QuarkusTest
class CloudWatchLogsVendedMetricsIntegrationTest {

    private static final String LOGS_JSON = "application/x-amz-json-1.1";
    private static final String METRICS_JSON = "application/x-amz-json-1.0";
    private static final String GROUP = "/vended-metrics/orders";

    @Inject
    CloudWatchLogsMetricsPublisher publisher;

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
        call(LOGS_JSON, "Logs_20140328.CreateLogStream", "{\"logGroupName\":\"" + GROUP + "\",\"logStreamName\":\"s\"}");
        call(LOGS_JSON, "Logs_20140328.PutLogEvents", """
                {"logGroupName":"%s","logStreamName":"s","logEvents":[
                 {"timestamp":%d,"message":"one"},{"timestamp":%d,"message":"three"}]}
                """.formatted(GROUP, sent.toEpochMilli(), sent.toEpochMilli()));

        publisher.publish(Instant.now().plusSeconds(60));

        assertEquals(2, sum("IncomingLogEvents", sent));
        assertEquals(3 + 5 + 2 * 26, sum("IncomingBytes", sent));
    }

    private static double sum(String metricName, Instant sent) {
        Response data = call(METRICS_JSON, "GraniteServiceVersion20100801.GetMetricData", """
                {"StartTime":%d,"EndTime":%d,"MetricDataQueries":[{"Id":"m","MetricStat":{"Metric":{"Namespace":"AWS/Logs",
                 "MetricName":"%s","Dimensions":[{"Name":"LogGroupName","Value":"%s"}]},"Period":60,"Stat":"Sum"}}]}
                """.formatted(sent.minusSeconds(120).getEpochSecond(), sent.plusSeconds(300).getEpochSecond(), metricName, GROUP));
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
