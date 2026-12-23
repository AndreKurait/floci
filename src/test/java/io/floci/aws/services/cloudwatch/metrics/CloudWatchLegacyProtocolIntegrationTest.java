package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudWatchLegacyProtocolIntegrationTest {

    private static final String MODERN_TARGET = "GraniteServiceVersion20100801.";
    private static final String LEGACY_TARGET = "CloudWatchVersion20130116.";

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetDataset", "GetResourceMetricsConfiguration", "ListAlarmMuteRules",
            "DescribeAnomalyDetectors", "ListMetricStreams", "DescribeAlarmContributors",
            "GetOTelEnrichment", "ListManagedInsightRules", "ListTagsForResource",
            "DescribeInsightRules", "PutLogAlarm", "FlociReviewUnknownOperation"})
    void unavailableLegacyJsonOperationsStayUnknownBeforeBodyParsing(String action) {
        given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", LEGACY_TARGET + action).body("[]")
                .post("/").then().statusCode(404)
                .body("__type", equalTo("UnknownOperationException"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListMetrics", "PutMetricAlarm", "GetMetricData"})
    void recognizedLegacyOperationsRequireStructuredInputs(String action) {
        given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", LEGACY_TARGET + action).body("[]")
                .post("/").then().statusCode(400)
                .body("__type", equalTo("SerializationException"));
    }

    @ParameterizedTest
    @CsvSource({"GET,ListMetricStreams", "POST,ListMetricStreams",
            "GET,DescribeAnomalyDetectors", "POST,DescribeAnomalyDetectors",
            "GET,ListTagsForResource", "POST,ListTagsForResource",
            "GET,GetResourceMetricsConfiguration", "POST,GetResourceMetricsConfiguration"})
    void unavailableLegacyQueryOperationsStayInvalid(String method, String action) {
        queryRequest(method, action).request(method, "/")
                .then().statusCode(404).body("ErrorResponse.Error.Code", equalTo("InvalidAction"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void commonQueryReadsUseTheLegacyVersion(String method) throws Exception {
        String xml = queryRequest(method, "GetMetricStatistics")
                .param("Namespace", "LegacyProtocol")
                .param("MetricName", "Unused")
                .param("StartTime", "2026-10-20T00:00:00Z")
                .param("EndTime", "2026-10-20T00:15:00Z")
                .param("Period", "300")
                .param("Statistics.member.1", "Average")
                .request(method, "/").then().statusCode(200)
                .body(containsString("GetMetricStatisticsResponse")).extract().asString();
        assertEquals(AwsNamespaces.CW_2013, XmlParser.parseDocument(xml)
                .getDocumentElement().getNamespaceURI());
    }

    @ParameterizedTest
    @CsvSource({"GET,2013-01-16", "POST,2013-01-16", "GET,2010-08-01", "POST,2010-08-01"})
    void onlyTheLegacyVersionTakesBothKindsOfStatistics(String method, String version) {
        String namespace = "legacy-statistics-" + UUID.randomUUID();
        Instant now = Instant.now();
        given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", MODERN_TARGET + "PutMetricData")
                .body("""
                        {"Namespace":"%s","MetricData":[{"MetricName":"Latency","Timestamp":%d,
                         "Values":[1,2,3,4,5,6,7,8,9,10]}]}
                        """.formatted(namespace, now.getEpochSecond())).post("/").then().statusCode(200);

        ValidatableResponse response = queryRequest(method, "GetMetricStatistics", version)
                .param("Namespace", namespace)
                .param("MetricName", "Latency")
                .param("StartTime", now.minusSeconds(600).toString())
                .param("EndTime", now.plusSeconds(600).toString())
                .param("Period", "300")
                .param("Statistics.member.1", "Maximum")
                .param("ExtendedStatistics.member.1", "p90")
                .request(method, "/").then();

        if ("2013-01-16".equals(version)) {
            String datapoint = "GetMetricStatisticsResponse.GetMetricStatisticsResult.Datapoints.member";
            response.statusCode(200).body(datapoint + ".Maximum", equalTo("10.0"))
                    .body(datapoint + ".ExtendedStatistics.entry.key", equalTo("p90"))
                    .body(datapoint + ".ExtendedStatistics.entry.value", equalTo("9.0"));
        } else {
            response.statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("InvalidParameterCombination"));
        }
    }

    @ParameterizedTest
    @CsvSource({"GET,ListMetrics", "POST,ListMetrics", "GET,DescribeAlarms", "POST,DescribeAlarms"})
    void commonLegacyReadsUseTheRequestedXmlNamespace(String method, String action) throws Exception {
        RequestSpecification request = queryRequest(method, action);
        if ("DescribeAlarms".equals(action)) {
            request.param("AlarmNamePrefix", "legacy-namespace-" + UUID.randomUUID());
        }
        String xml = request.request(method, "/").then().statusCode(200)
                .body(containsString(action + "Response")).extract().asString();

        assertEquals(AwsNamespaces.CW_2013, XmlParser.parseDocument(xml)
                .getDocumentElement().getNamespaceURI());
    }

    @ParameterizedTest
    @CsvSource({"GET,StateValue,ALARM", "POST,StateValue,ALARM",
            "GET,AlarmTypes.member.1,CompositeAlarm", "POST,AlarmTypes.member.1,CompositeAlarm"})
    void unsupportedLegacyReadMembersDoNotUseTheCurrentContract(String method, String name, String value) {
        queryRequest(method, "DescribeAlarms").param(name, value).request(method, "/")
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("UnsupportedOperation"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void legacyAlarmReadsRefuseMetricMathShapes(String method) {
        String alarm = "legacy-query-" + UUID.randomUUID();
        try {
            given().contentType("application/x-amz-json-1.0")
                    .header("X-Amz-Target", MODERN_TARGET + "PutMetricAlarm")
                    .body("""
                            {"AlarmName":"%s","EvaluationPeriods":1,"Threshold":1,
                             "ComparisonOperator":"GreaterThanThreshold","Metrics":[
                              {"Id":"m1","ReturnData":true,"MetricStat":{
                               "Metric":{"Namespace":"LegacyProtocol","MetricName":"Unused"},
                               "Period":60,"Stat":"Sum"}}]}
                            """.formatted(alarm)).post("/").then().statusCode(200);
            queryRequest(method, "DescribeAlarms").param("AlarmNames.member.1", alarm)
                    .request(method, "/").then().statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("UnsupportedOperation"))
                    .body("ErrorResponse.Error.Message", containsString(alarm));
        } finally {
            given().contentType("application/x-amz-json-1.0")
                    .header("X-Amz-Target", MODERN_TARGET + "DeleteAlarms")
                    .body("{\"AlarmNames\":[\"" + alarm + "\"]}").post("/").then().statusCode(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void modeledUnimplementedLegacyQueryOperationsReachCloudWatch(String method) {
        queryRequest(method, "PutMetricAlarm").request(method, "/")
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("UnsupportedOperation"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void legacyMetricDataDoesNotRunTheModernQueryContract(String method) {
        queryRequest(method, "GetMetricData").request(method, "/")
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("UnsupportedOperation"))
                .body("ErrorResponse.Error.Message", containsString("2013-01-16"));
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN_TARGET, LEGACY_TARGET})
    void onlyTheModernTargetRunsModernMetricData(String prefix) {
        ValidatableResponse response = given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", prefix + "GetMetricData")
                .body("{\"StartTime\":1792454400,\"EndTime\":1792455300,\"MetricDataQueries\":["
                        + "{\"Id\":\"probe\",\"MetricStat\":{\"Metric\":{\"Namespace\":\"LegacyProtocol\","
                        + "\"MetricName\":\"Unused\"},\"Period\":300,\"Stat\":\"Average\"}}]}")
                .post("/").then();
        if (MODERN_TARGET.equals(prefix)) {
            response.statusCode(200).body("MetricDataResults[0].Id", equalTo("probe"));
        } else {
            response.statusCode(400).body("__type", equalTo("UnsupportedOperation"))
                    .body("message", containsString("CloudWatchVersion20130116"));
        }
    }

    private static RequestSpecification queryRequest(String method, String action) {
        return queryRequest(method, action, "2013-01-16");
    }

    private static RequestSpecification queryRequest(String method, String action, String version) {
        RequestSpecification request = given().header("Authorization",
                "AWS4-HMAC-SHA256 Credential=test/20261020/us-east-1/monitoring/aws4_request,"
                        + " SignedHeaders=host;x-amz-date, Signature=unused");
        if ("POST".equals(method)) {
            request.contentType("application/x-www-form-urlencoded")
                    .formParam("Action", action).formParam("Version", version);
        } else {
            request.queryParam("Action", action).queryParam("Version", version);
        }
        return request;
    }
}
