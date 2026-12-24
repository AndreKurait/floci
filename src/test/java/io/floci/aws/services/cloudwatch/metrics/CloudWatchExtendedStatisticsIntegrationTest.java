package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Percentile statistics on the read side. {@code GetMetricStatistics} answers {@code ExtendedStatistics} with a
 * datapoint's {@code ExtendedStatistics} map, over both the Query and the JSON protocol, and {@code GetMetricData}
 * answers a {@code pNN} {@code Stat} with the percentile of each period's samples. Ten samples, 1 to 10, in one
 * period: p90 is 9 and p50 is 5 by nearest rank, where the maximum is 10.
 */
@QuarkusTest
class CloudWatchExtendedStatisticsIntegrationTest {

    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=test/20261212/us-east-1/monitoring/aws4_request";

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void getMetricStatisticsReturnsThePercentilesOverTheQueryProtocol() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        Response response = query("GetMetricStatistics")
                .formParam("Namespace", namespace).formParam("MetricName", "Latency")
                .formParam("StartTime", period.toString()).formParam("EndTime", period.plusSeconds(60).toString())
                .formParam("Period", "60")
                .formParam("ExtendedStatistics.member.1", "p90").formParam("ExtendedStatistics.member.2", "p50")
                .post("/");

        response.then().statusCode(200);
        String datapoints = "GetMetricStatisticsResponse.GetMetricStatisticsResult.Datapoints.member";
        assertEquals("p90", response.xmlPath().getString(datapoints + ".ExtendedStatistics.entry[0].key"));
        assertEquals(9.0, response.xmlPath().getDouble(datapoints + ".ExtendedStatistics.entry[0].value"));
        assertEquals("p50", response.xmlPath().getString(datapoints + ".ExtendedStatistics.entry[1].key"));
        assertEquals(5.0, response.xmlPath().getDouble(datapoints + ".ExtendedStatistics.entry[1].value"));
        assertEquals("", response.xmlPath().getString(datapoints + ".Maximum"),
                "a statistic that was not requested is not returned");
    }

    @Test
    void getMetricStatisticsReturnsThePercentilesOverTheJsonProtocol() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        json("GraniteServiceVersion20100801.GetMetricStatistics", """
                {"Namespace":"%s","MetricName":"Latency","StartTime":%d,"EndTime":%d,"Period":60,
                 "ExtendedStatistics":["p90","p50"]}
                """.formatted(namespace, period.getEpochSecond(), period.getEpochSecond() + 60))
                .then().statusCode(200)
                .body("Datapoints", hasSize(1))
                .body("Datapoints[0].ExtendedStatistics.p90", equalTo(9.0f))
                .body("Datapoints[0].ExtendedStatistics.p50", equalTo(5.0f))
                .body("Datapoints[0].Maximum", nullValue());
    }

    @Test
    void theConsolesApiTakesBasicStatisticsAsExtendedOnesOverTheQueryProtocol() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);
        RequestSpecification read = query("GetMetricStatistics", "2013-01-16")
                .formParam("Namespace", namespace).formParam("MetricName", "Latency")
                .formParam("StartTime", period.toString()).formParam("EndTime", period.plusSeconds(60).toString())
                .formParam("Period", "60");
        List<String> names = List.of("Sum", "p90", "Average", "Minimum", "Maximum", "SampleCount");
        for (int i = 0; i < names.size(); i++) {
            read.formParam("ExtendedStatistics.member." + (i + 1), names.get(i));
        }

        Response response = read.post("/");

        response.then().statusCode(200);
        String entries = "GetMetricStatisticsResponse.GetMetricStatisticsResult.Datapoints.member.ExtendedStatistics.entry";
        assertEquals(names, response.xmlPath().getList(entries + ".key"));
        assertEquals(List.of("55.0", "9.0", "5.5", "1.0", "10.0", "10.0"), response.xmlPath().getList(entries + ".value"));
    }

    @Test
    void onlyTheConsolesTargetTakesABasicStatisticAsAnExtendedOne() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);
        String body = """
                {"Namespace":"%s","MetricName":"Latency","StartTime":%d,"EndTime":%d,"Period":60,
                 "ExtendedStatistics":["Sum"]}
                """.formatted(namespace, period.getEpochSecond(), period.getEpochSecond() + 60);

        json("CloudWatchVersion20130116.GetMetricStatistics", body).then().statusCode(200)
                .body("Datapoints", hasSize(1))
                .body("Datapoints[0].ExtendedStatistics", equalTo(Map.of("Sum", 55.0f)))
                .body("Datapoints[0].Sum", nullValue());
        json("GraniteServiceVersion20100801.GetMetricStatistics", body).then().statusCode(400)
                .body("__type", containsString("InvalidParameterValue"));
    }

    @Test
    void getMetricStatisticsLeavesTheMapOutWhenOnlyStatisticsAreRequested() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        json("GraniteServiceVersion20100801.GetMetricStatistics", """
                {"Namespace":"%s","MetricName":"Latency","StartTime":%d,"EndTime":%d,"Period":60,
                 "Statistics":["Maximum"]}
                """.formatted(namespace, period.getEpochSecond(), period.getEpochSecond() + 60))
                .then().statusCode(200)
                .body("Datapoints[0].Maximum", equalTo(10.0f))
                .body("Datapoints[0].ExtendedStatistics", nullValue());
    }

    @Test
    void getMetricDataReturnsThePercentileNotTheMaximum() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        json("GraniteServiceVersion20100801.GetMetricData", """
                {"StartTime":%d,"EndTime":%d,"MetricDataQueries":[
                  {"Id":"p90","MetricStat":{"Metric":{"Namespace":"%s","MetricName":"Latency"},"Period":60,"Stat":"p90"}},
                  {"Id":"max","MetricStat":{"Metric":{"Namespace":"%s","MetricName":"Latency"},"Period":60,"Stat":"Maximum"}}]}
                """.formatted(period.getEpochSecond(), period.getEpochSecond() + 60, namespace, namespace))
                .then().statusCode(200)
                .body("MetricDataResults.find { it.Id == 'p90' }.Values", contains(9.0f))
                .body("MetricDataResults.find { it.Id == 'max' }.Values", contains(10.0f));
    }

    /** Ten samples, 1 to 10, in the last complete minute; returns that minute's start. */
    private static Instant putTenSamples(String namespace) {
        Instant period = Instant.ofEpochSecond((Instant.now().getEpochSecond() / 60 - 1) * 60);
        RequestSpecification put = query("PutMetricData").formParam("Namespace", namespace);
        for (int value = 1; value <= 10; value++) {
            String member = "MetricData.member." + value;
            put.formParam(member + ".MetricName", "Latency")
                    .formParam(member + ".Value", String.valueOf(value))
                    .formParam(member + ".Timestamp", period.plusSeconds(value).toString());
        }
        put.post("/").then().statusCode(200);
        return period;
    }

    private static RequestSpecification query(String action) {
        return query(action, "2010-08-01");
    }

    private static RequestSpecification query(String action, String version) {
        return given().header("Authorization", AUTHORIZATION)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action).formParam("Version", version);
    }

    private static Response json(String target, String body) {
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", AUTHORIZATION)
                .header("X-Amz-Target", target)
                .body(body).post("/");
    }
}
