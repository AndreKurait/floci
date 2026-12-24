package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.parsing.Parser;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudWatchConsolePutMetricDataIntegrationTest {

    private static final String JSON = "application/x-amz-json-1.0";
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261115/us-east-1/monitoring/aws4_request";

    @BeforeAll
    static void registerParser() {
        RestAssured.registerParser(JSON, Parser.JSON);
    }

    private static RequestSpecification request(String target) {
        return given().header("Authorization", AUTH)
                .contentType(JSON)
                .config(config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs(JSON, ContentType.TEXT)))
                .header("X-Amz-Target", target);
    }

    private static RequestSpecification put() {
        return request("CloudWatchVersion20130116.PutMetricData");
    }

    private static String namespace() {
        return "LegacyPut/" + UUID.randomUUID();
    }

    private static void assertEmpty(String namespace) {
        request("GraniteServiceVersion20100801.ListMetrics")
                .body("{\"Namespace\":\"" + namespace + "\"}")
                .when().post("/")
                .then().statusCode(200).body("Metrics", empty());
    }

    private static void assertSum(String namespace, String metric, long timestamp, float sum) {
        try (CloudWatchClient client = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            List<Datapoint> datapoints = client.getMetricStatistics(request -> request.namespace(namespace)
                    .metricName(metric).startTime(Instant.ofEpochSecond(timestamp - 120))
                    .endTime(Instant.ofEpochSecond(timestamp + 120)).period(60).statistics(Statistic.SUM))
                    .datapoints();
            assertEquals(1, datapoints.size());
            assertEquals((double) sum, datapoints.getFirst().sum());
        }
    }

    private static void assertStatistics(String namespace, String metric, long timestamp,
                                         double sum, double sampleCount, double average) {
        try (CloudWatchClient client = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            List<Datapoint> datapoints = client.getMetricStatistics(request -> request.namespace(namespace)
                    .metricName(metric).startTime(Instant.ofEpochSecond(timestamp - 120))
                    .endTime(Instant.ofEpochSecond(timestamp + 120)).period(60)
                    .statistics(Statistic.SUM, Statistic.SAMPLE_COUNT, Statistic.AVERAGE)).datapoints();
            assertEquals(1, datapoints.size());
            Datapoint datapoint = datapoints.getFirst();
            assertEquals(sum, datapoint.sum());
            assertEquals(sampleCount, datapoint.sampleCount());
            assertEquals(average, datapoint.average(), 0.000001);
        }
    }

    @Test
    void sharedDatumShapesAreStoredAndReadableThroughTheStandardProtocol() {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body("""
                {"Namespace":"%s","MetricData":[
                  {"MetricName":"Single","Value":7,"Unit":"Count","Timestamp":%d},
                   {"MetricName":"Statistics","Timestamp":%d,
                    "StatisticValues":{"SampleCount":2,"Sum":6,"Minimum":2,"Maximum":4}}]}
                """.formatted(namespace, timestamp, timestamp))
                .when().post("/")
                .then().statusCode(200);

        assertSum(namespace, "Single", timestamp, 7);
        assertSum(namespace, "Statistics", timestamp, 6);
        request("GraniteServiceVersion20100801.GetMetricStatistics")
                .body("""
                        {"Namespace":"%s","MetricName":"Statistics","StartTime":%d,"EndTime":%d,
                         "Period":60,"Statistics":["Minimum","Maximum","SampleCount"]}
                        """.formatted(namespace, timestamp - 120, timestamp + 120))
                .when().post("/")
                .then().statusCode(200)
                .body("Datapoints.Minimum", hasItem(2f))
                .body("Datapoints.Maximum", hasItem(4f))
                .body("Datapoints.SampleCount", hasItem(2f));
    }

    private static String valued(String namespace, long timestamp, int values) {
        return """
                {"Namespace":"%s","MetricData":[{"MetricName":"Latency","Timestamp":%d,"Values":%s}]}
                """.formatted(namespace, timestamp, IntStream.rangeClosed(1, values).boxed().toList());
    }

    @Test
    void aDatumMayHaveMoreValuesThanThroughTheStandardProtocol() {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body(valued(namespace, timestamp, 5_001))
                .when().post("/")
                .then().statusCode(400).body("message", equalTo("Values must contain 1 to 5000 numbers."));
        request("GraniteServiceVersion20100801.PutMetricData").body(valued(namespace, timestamp, 151))
                .when().post("/")
                .then().statusCode(400).body("message", equalTo("Values must contain 1 to 150 numbers."));
        assertEmpty(namespace);

        put().body(valued(namespace, timestamp, 5_000))
                .when().post("/")
                .then().statusCode(200);
        assertStatistics(namespace, "Latency", timestamp, 12_502_500, 5_000, 2_500.5);
    }

    @Test
    void valueArraysAreStoredAndReadableThroughTheStandardProtocol() {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body("""
                {"Namespace":"%s","MetricData":[
                  {"MetricName":"Weighted","Values":[2,5],"Counts":[3,2],"Timestamp":%d},
                  {"MetricName":"Unweighted","Values":[2,5],"Timestamp":%d}]}
                """.formatted(namespace, timestamp, timestamp))
                .when().post("/")
                .then().statusCode(200);

        assertStatistics(namespace, "Weighted", timestamp, 16, 5, 3.2);
        assertStatistics(namespace, "Unweighted", timestamp, 7, 2, 3.5);
    }

    /** Clients of this API repeat the request's namespace in each datum and name its storage resolution. */
    @ParameterizedTest
    @ValueSource(ints = {1, 60})
    void aDatumMayRepeatTheNamespaceAndNameItsStorageResolution(int resolution) {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body("""
                {"Namespace":"%s","MetricData":[
                  {"MetricName":"Tasks","Namespace":"%s","StorageResolution":%d,"Value":7,"Unit":"Count","Timestamp":%d.319}]}
                """.formatted(namespace, namespace, resolution, timestamp))
                .when().post("/")
                .then().statusCode(200);

        assertSum(namespace, "Tasks", timestamp, 7);
    }

    @Test
    void unsupportedTopLevelShapeIsRejectedWithoutStoringTheValidDatum() {
        String namespace = namespace();
        put().body("""
                {"Namespace":"%s","MetricData":[{"MetricName":"Valid","Value":7}],
                 "EntityMetricData":[{"MetricData":[{"MetricName":"Entity","Value":2}]}]}
                """.formatted(namespace))
                .when().post("/")
                .then().statusCode(400).body("__type", equalTo("UnsupportedOperation"));
        assertEmpty(namespace);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"StorageResolution\":5", "\"StorageResolution\":\"1\"", "\"Namespace\":\"Another\"",
            "\"Timestamps\":[1,2]", "\"OffsetTimestamps\":[1,2]"})
    void unsupportedDatumShapeRejectsTheEntireRequestBeforeAnyMetricIsStored(String unsupported) {
        String namespace = namespace();
        put().body("""
                {"Namespace":"%s","MetricData":[{"MetricName":"Valid","Value":7},
                  {"MetricName":"Unsupported","Value":2,%s}]}
                """.formatted(namespace, unsupported))
                .when().post("/")
                .then().statusCode(400).body("__type", equalTo("UnsupportedOperation"));
        assertEmpty(namespace);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"Values\":[2,5],\"Counts\":[1]",
            "\"Values\":[2],\"Counts\":[-1]",
            "\"Values\":[\"not-a-number\"]"
    })
    void invalidWeightedDatumRejectsTheEntireRequestBeforeAnyMetricIsStored(String invalid) {
        String namespace = namespace();
        put().body("""
                {"Namespace":"%s","MetricData":[{"MetricName":"Valid","Value":7},
                  {"MetricName":"Invalid",%s}]}
                """.formatted(namespace, invalid))
                .when().post("/")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterValueException"));
        assertEmpty(namespace);
    }

    @Test
    void weightedValuesCannotBeCombinedWithAScalarValue() {
        String namespace = namespace();
        put().body("""
                {"Namespace":"%s","MetricData":[{"MetricName":"Valid","Value":7},
                  {"MetricName":"Invalid","Value":2,"Values":[2,5]}]}
                """.formatted(namespace))
                .when().post("/")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterCombinationException"));
        assertEmpty(namespace);
    }

    @Test
    void unsetUnsupportedDatumMembersKeepTheExistingLegacyNullAndFalseSemantics() {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body("""
                {"Namespace":"%s","MetricData":[
                  {"MetricName":"NullMember","Value":3,"Timestamp":%d,"Unsupported":null,
                   "StatisticValues":null,"Dimensions":null,"Unit":null},
                  {"MetricName":"FalseMember","Value":4,"Timestamp":%d,"Unsupported":false}]}
                """.formatted(namespace, timestamp, timestamp))
                .when().post("/")
                .then().statusCode(200);
        assertSum(namespace, "NullMember", timestamp, 3);
        assertSum(namespace, "FalseMember", timestamp, 4);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "\"wrong\"",
            "null",
            "[]",
            "[7]",
            "[{\"MetricName\":\"Bad\",\"Value\":[1,2]}]",
            "[{\"MetricName\":\"Bad\",\"Value\":{}}]",
            "[{\"MetricName\":\"Bad\",\"Value\":\"2\"}]",
            "[{\"MetricName\":\"Bad\",\"Value\":true}]"
    })
    void malformedBatchIsRejectedWithoutPublishingMetrics(String data) {
        String namespace = namespace();
        put().body("{\"Namespace\":\"" + namespace + "\",\"MetricData\":" + data + "}")
                .when().post("/")
                .then().statusCode(400).body("__type", equalTo("UnsupportedOperation"));
        assertEmpty(namespace);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"Value\":[1,2]",
            "\"Value\":1,\"Dimensions\":{}",
            "\"Value\":1,\"Dimensions\":[7]",
            "\"Value\":1,\"Dimensions\":[{\"Name\":12,\"Value\":\"x\"}]",
            "\"Value\":1,\"Dimensions\":[{\"Name\":\"x\",\"Value\":12}]",
            "\"Value\":1,\"Dimensions\":[{\"Name\":\"x\"}]",
            "\"Value\":1,\"Dimensions\":[{\"Name\":\"x\",\"Value\":null}]",
            "\"StatisticValues\":{\"SampleCount\":2,\"Sum\":6,\"Minimum\":2}",
            "\"StatisticValues\":{\"Sum\":6,\"Minimum\":2,\"Maximum\":4}",
            "\"StatisticValues\":{\"SampleCount\":2,\"Minimum\":2,\"Maximum\":4}",
            "\"StatisticValues\":{\"SampleCount\":2,\"Sum\":6,\"Maximum\":4}",
            "\"StatisticValues\":{\"SampleCount\":2,\"Sum\":6,\"Minimum\":2,\"Maximum\":\"4\"}",
            "\"StatisticValues\":[]",
            "\"StatisticValues\":{\"SampleCount\":0,\"Sum\":0,\"Minimum\":2,\"Maximum\":4}",
            "\"Value\":7,\"StatisticValues\":{\"SampleCount\":2,\"Sum\":6,\"Minimum\":2,\"Maximum\":4}",
            "\"Value\":1e1000",
            "\"Value\":1e109",
            "\"Value\":-1e109",
            "\"StatisticValues\":{\"SampleCount\":2,\"Sum\":1e109,\"Minimum\":2,\"Maximum\":4}",
            "\"Value\":1,\"Timestamp\":[]",
            "\"Value\":1,\"Timestamp\":\"wrong\"",
            "\"Value\":1,\"Timestamp\":1e30",
            "\"Value\":1,\"Unit\":7"
    })
    void malformedDatumRejectsTheWholeBatchBeforePublishingTheValidDatum(String fields) {
        String namespace = namespace();
        put().body("""
                {"Namespace":"%s","MetricData":[{"MetricName":"Valid","Value":7},
                  {"MetricName":"Bad",%s}]}
                """.formatted(namespace, fields))
                .when().post("/")
                .then().statusCode(400).body("__type", equalTo("UnsupportedOperation"));
        assertEmpty(namespace);
    }

    @Test
    void stringDimensionsKeepTheirIdentity() {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body("""
                {"Namespace":"%s","MetricData":[{"MetricName":"Dimensioned","Value":5,"Timestamp":"%s",
                  "Dimensions":[{"Name":"Worker","Value":"12"}]}]}
                """.formatted(namespace, Instant.ofEpochSecond(timestamp)))
                .when().post("/")
                .then().statusCode(200);
        request("GraniteServiceVersion20100801.GetMetricStatistics")
                .body("""
                        {"Namespace":"%s","MetricName":"Dimensioned","StartTime":%d,"EndTime":%d,
                         "Period":60,"Statistics":["Sum"],"Dimensions":[{"Name":"Worker","Value":"12"}]}
                        """.formatted(namespace, timestamp - 120, timestamp + 120))
                .when().post("/")
                .then().statusCode(200).body("Datapoints.Sum", hasItem(5f));
    }

    @Test
    void zeroWeightedSamplesRemainZeroThroughStorageAndSdkReadback() {
        String namespace = namespace();
        long timestamp = Instant.now().getEpochSecond();
        put().body("""
                {"Namespace":"%s","MetricData":[
                  {"MetricName":"Zero","Values":[7,11],"Counts":[0,0],"Timestamp":%d}]}
                """.formatted(namespace, timestamp))
                .when().post("/")
                .then().statusCode(200);
        assertSum(namespace, "Zero", timestamp, 0);
        request("GraniteServiceVersion20100801.GetMetricStatistics")
                .body("""
                        {"Namespace":"%s","MetricName":"Zero","StartTime":%d,"EndTime":%d,
                         "Period":60,"Statistics":["SampleCount","Minimum","Maximum"]}
                        """.formatted(namespace, timestamp - 120, timestamp + 120))
                .when().post("/")
                .then().statusCode(200).body("Datapoints.SampleCount", hasItem(0f))
                .body("Datapoints.Minimum", hasItem(7f)).body("Datapoints.Maximum", hasItem(11f));
    }
}
