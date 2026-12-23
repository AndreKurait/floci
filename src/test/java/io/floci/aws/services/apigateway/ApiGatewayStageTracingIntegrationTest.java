package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.xray.XrayService;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A REST API stage with tracing on writes a segment to X-Ray for the requests it serves, and the
 * X-Ray API returns it. A stage without tracing, and a request that says it is not sampled, write none.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiGatewayStageTracingIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CALLER_SEGMENT = "53995c3f42cd8ad8";
    private static final String TRACED_ROOT = "1-5f3b8a0e-aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String PLAIN_ROOT = "1-5f3b8a0e-bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String UNSAMPLED_ROOT = "1-5f3b8a0e-cccccccccccccccccccccccc";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static String apiId;

    @Inject
    XrayService xrayService;

    private static String traceHeader(String root, String sampled) {
        return "Root=" + root + ";Parent=" + CALLER_SEGMENT + ";Sampled=" + sampled;
    }

    @Test @Order(1)
    void aMockApiWithATracedStageAndAPlainOne() {
        apiId = given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"traced-orders\"}")
                .when().post("/restapis")
                .then().statusCode(201)
                .extract().path("id");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String pingId = given()
                .contentType(ContentType.JSON)
                .body("{\"pathPart\":\"ping\"}")
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");
        String ping = "/restapis/" + apiId + "/resources/" + pingId + "/methods/GET";
        given().contentType(ContentType.JSON).body("{\"authorizationType\":\"NONE\"}")
                .when().put(ping).then().statusCode(201);
        given().contentType(ContentType.JSON).body("{\"responseParameters\":{}}")
                .when().put(ping + "/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"type\":\"MOCK\",\"requestTemplates\":{\"application/json\":\"{\\\"statusCode\\\": 200}\"}}")
                .when().put(ping + "/integration").then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"selectionPattern\":\"\",\"responseTemplates\":{\"application/json\":\"{\\\"ok\\\":true}\"}}")
                .when().put(ping + "/integration/responses/200").then().statusCode(201);
        String deploymentId = given().contentType(ContentType.JSON).body("{\"description\":\"v1\"}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"traced\",\"deploymentId\":\"" + deploymentId + "\",\"tracingEnabled\":true}")
                .when().post("/restapis/" + apiId + "/stages").then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"plain\",\"deploymentId\":\"" + deploymentId + "\"}")
                .when().post("/restapis/" + apiId + "/stages").then().statusCode(201);
    }

    @Test @Order(2)
    void aRequestToATracedStageIsRecordedInTheTraceItCarried() throws Exception {
        given().header("X-Amzn-Trace-Id", traceHeader(TRACED_ROOT, "1"))
                .when().get("/execute-api/" + apiId + "/traced/ping")
                .then().statusCode(200).body("ok", equalTo(true));

        String document = xray(Map.of("TraceIds", List.of(TRACED_ROOT)))
                .when().post("/Traces")
                .then().statusCode(200)
                .body("Traces", hasSize(1))
                .body("Traces[0].Id", equalTo(TRACED_ROOT))
                .body("Traces[0].Segments", hasSize(1))
                .extract().path("Traces[0].Segments[0].Document");
        JsonNode segment = MAPPER.readTree(document);
        assertEquals("AWS::ApiGateway::Stage", segment.path("origin").asString());
        assertEquals("traced-orders/traced", segment.path("name").asString());
        assertEquals(TRACED_ROOT, segment.path("trace_id").asString());
        assertEquals(CALLER_SEGMENT, segment.path("parent_id").asString());
        assertEquals(apiId, segment.path("aws").path("api_gateway").path("rest_api_id").asString());
        assertEquals("traced", segment.path("aws").path("api_gateway").path("stage").asString());
        assertEquals("GET", segment.path("http").path("request").path("method").asString());
        assertEquals(200, segment.path("http").path("response").path("status").asInt());
        assertTrue(segment.path("resource_arn").asString().endsWith("::/restapis/" + apiId + "/stages/traced"),
                segment.toString());
        assertFalse(segment.has("fault") || segment.has("error"), segment.toString());
    }

    @Test @Order(3)
    void aRequestWithoutATraceHeaderStartsATraceThatTheSummariesList() {
        given().when().get("/execute-api/" + apiId + "/traced/ping").then().statusCode(200);

        double now = System.currentTimeMillis() / 1000.0;
        xray(Map.of("StartTime", now - 600, "EndTime", now + 60))
                .when().post("/TraceSummaries")
                .then().statusCode(200)
                .body("TraceSummaries.size()", greaterThanOrEqualTo(1));
    }

    @Test @Order(4)
    void aStageWithoutTracingRecordsNothing() {
        given().header("X-Amzn-Trace-Id", traceHeader(PLAIN_ROOT, "1"))
                .when().get("/execute-api/" + apiId + "/plain/ping")
                .then().statusCode(200);

        xray(Map.of("TraceIds", List.of(PLAIN_ROOT)))
                .when().post("/Traces")
                .then().statusCode(200)
                .body("Traces", hasSize(0));
    }

    @Test @Order(5)
    void aRequestThatIsNotSampledRecordsNothing() {
        given().header("X-Amzn-Trace-Id", traceHeader(UNSAMPLED_ROOT, "0"))
                .when().get("/execute-api/" + apiId + "/traced/ping")
                .then().statusCode(200);

        xray(Map.of("TraceIds", List.of(UNSAMPLED_ROOT)))
                .when().post("/Traces")
                .then().statusCode(200)
                .body("Traces", hasSize(0));
    }

    @Test @Order(6)
    void cleanup() {
        given().when().delete("/restapis/" + apiId).then().statusCode(202);
        // The service graph of the other X-Ray tests counts every service with a trace in its window.
        xrayService.clear();
    }

    private static RequestSpecification xray(Map<String, Object> body) {
        String authorization = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT_ID
                + "/20260101/" + REGION + "/xray/aws4_request";
        return given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body(MAPPER.writeValueAsString(body));
    }
}
