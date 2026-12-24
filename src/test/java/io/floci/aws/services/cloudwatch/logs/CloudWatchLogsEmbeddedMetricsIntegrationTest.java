package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.LogsRequests.logs;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

/** Metrics in the embedded metric format over the wire: stored by PutLogEvents, read by GetMetricStatistics. */
@QuarkusTest
class CloudWatchLogsEmbeddedMetricsIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aLogEventPublishesTheMetricsThatItDeclares() {
        String name = "/it/embedded-metrics/" + System.nanoTime();
        logs("CreateLogGroup", JSON.writeValueAsString(Map.of("logGroupName", name))).then().statusCode(200);
        logs("CreateLogStream", JSON.writeValueAsString(Map.of("logGroupName", name, "logStreamName", "api")))
                .then().statusCode(200);
        long now = System.currentTimeMillis();
        String declaration = """
                {"_aws": {"Timestamp": %d, "CloudWatchMetrics": [{"Namespace": "%s", "Dimensions": [["Operation"], []],
                  "Metrics": [{"Name": "ProcessingLatency", "Unit": "Milliseconds"}]}]},
                 "Operation": "Aggregator", "ProcessingLatency": [100, 300]}
                """.formatted(now, name);

        logs("PutLogEvents", JSON.writeValueAsString(Map.of("logGroupName", name, "logStreamName", "api", "logEvents",
                List.of(Map.of("timestamp", now, "message", "INFO ProcessingLatency took 100 ms"),
                        Map.of("timestamp", now, "message", declaration))))).then().statusCode(200);

        for (List<Map<String, String>> dimensions : List.of(List.of(Map.of("Name", "Operation", "Value", "Aggregator")),
                List.<Map<String, String>>of())) {
            statistics(name, dimensions, now).then().statusCode(200)
                    .body("Datapoints.SampleCount", contains(2f))
                    .body("Datapoints.Sum", contains(400f))
                    .body("Datapoints.Maximum", contains(300f))
                    .body("Datapoints.Unit", contains("Milliseconds"));
        }
        statistics(name, List.of(Map.of("Name", "Operation", "Value", "Other")), now).then().statusCode(200)
                .body("Datapoints", empty());
    }

    private static Response statistics(String namespace, List<Map<String, String>> dimensions, long now) {
        long minute = Instant.ofEpochMilli(now).getEpochSecond() / 60 * 60;
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260908/us-east-1/monitoring/aws4_request")
                .header("X-Amz-Target", "GraniteServiceVersion20100801.GetMetricStatistics")
                .body(JSON.writeValueAsString(Map.of("Namespace", namespace, "MetricName", "ProcessingLatency",
                        "Dimensions", dimensions, "Period", 60, "StartTime", minute, "EndTime", minute + 60,
                        "Statistics", List.of("SampleCount", "Sum", "Maximum")))).post("/");
    }
}
