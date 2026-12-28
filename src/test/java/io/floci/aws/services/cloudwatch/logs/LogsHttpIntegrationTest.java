package io.floci.aws.services.cloudwatch.logs;

import com.google.rpc.Status;
import io.floci.aws.testing.GzipFixtures;
import io.floci.aws.testing.LogsRequests;
import io.floci.aws.testing.UniqueNames;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTP ingestion endpoints of CloudWatch Logs without IAM enforcement: what each stores in the log stream a request
 * names, and what it refuses.
 */
@QuarkusTest
class LogsHttpIntegrationTest {

    private static final String JSON = "application/json";
    private static final String NDJSON = "application/x-ndjson";
    private static final String PROTOBUF = "application/x-protobuf";
    private static final String OTLP = "/v1/logs";
    private static final String COLLECTOR = "/services/collector/event";
    private static final String LINES = "/ingest/bulk";
    private static final String STRUCTURED = "/ingest/json";
    private static final String STREAM = "app/1";

    private String group;

    @BeforeEach
    void createLogStream() {
        group = "/http/" + UniqueNames.Base36Nanos.suffix();
        LogsRequests.logs("CreateLogGroup", Map.of("logGroupName", group)).then().statusCode(200);
        LogsRequests.logs("CreateLogStream", Map.of("logGroupName", group, "logStreamName", STREAM))
                .then().statusCode(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /services/collector/event | application/json     | {"event":"order placed"}   | {"event":"order placed"}
            /ingest/bulk              | application/x-ndjson | {"message":"order placed"} | {"message":"order placed"}
            /ingest/bulk              | application/json     | "order placed"             | order placed
            /ingest/json              | application/json     | {"message":"order placed"} | {"message":"order placed"}
            """)
    void theLogStreamIsNamedByHeadersOrByTheQuery(String path, String type, String body, String message) {
        named(type).body(bytes(body)).post(path).then().statusCode(200).body(equalTo("{}"));
        given().contentType(type).queryParam("logGroup", group).queryParam("logStream", STREAM).body(bytes(body))
                .post(path).then().statusCode(200);
        given().contentType(type).header("x-aws-log-group", group).queryParam("logStream", STREAM).body(bytes(body))
                .post(path).then().statusCode(200);

        assertEquals(List.of(message, message, message), messages());
    }

    @Test
    void openTelemetryLogsAreStoredFromEitherEncoding() throws Exception {
        long now = Instant.now().toEpochMilli();
        ExportLogsServiceRequest request = ExportLogsServiceRequest.newBuilder().addResourceLogs(
                ResourceLogs.newBuilder().addScopeLogs(ScopeLogs.newBuilder().addLogRecords(LogRecord.newBuilder()
                        .setTimeUnixNano(now * 1_000_000).setBody(AnyValue.newBuilder().setStringValue("b"))))).build();
        named(JSON).body(bytes("{\"resourceLogs\":[{\"scopeLogs\":[{\"logRecords\":[{\"timeUnixNano\":\"" + now
                + "000000\",\"body\":{\"stringValue\":\"a\"}}]}]}]}")).post(OTLP)
                .then().statusCode(200).contentType(JSON).body(equalTo("{}"));
        byte[] answer = named(PROTOBUF).header("Content-Encoding", "gzip")
                .body(GzipFixtures.gzip(request.toByteArray())).post(OTLP)
                .then().statusCode(200).contentType(PROTOBUF).extract().asByteArray();

        assertEquals(ExportLogsServiceResponse.getDefaultInstance(), ExportLogsServiceResponse.parseFrom(answer));
        assertEquals(List.of("{\"timeUnixNano\":" + now + "000000,\"body\":\"a\"}",
                "{\"timeUnixNano\":" + now + "000000,\"body\":\"b\"}"), messages());
        assertEquals(List.of(now, now), events().jsonPath().getList("events.timestamp", Long.class));
    }

    @Test
    void anEventIsOfTheTimeItsFormatGives() {
        long second = Instant.now().getEpochSecond();
        named(JSON).body(bytes("{\"time\":" + second + ".250,\"event\":\"a\"}")).post(COLLECTOR)
                .then().statusCode(200);
        named(JSON).body(bytes("{\"timestamp\":" + second + "500,\"message\":\"b\"}")).post(STRUCTURED)
                .then().statusCode(200);

        assertEquals(List.of(second * 1000 + 250, second * 1000 + 500),
                events().jsonPath().getList("events.timestamp", Long.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {COLLECTOR, LINES, STRUCTURED})
    void aNameIsGivenOnceAndNotInBothPlaces(String path) {
        given().contentType(JSON).header("x-aws-log-group", group).body(bytes("{\"event\":1}")).post(path)
                .then().statusCode(400).body("message", containsString("x-aws-log-stream"));
        given().contentType(JSON).header("x-aws-log-stream", STREAM).body(bytes("{\"event\":1}")).post(path)
                .then().statusCode(400).body("message", containsString("x-aws-log-group"));
        named(JSON).queryParam("logGroup", group).body(bytes("{\"event\":1}")).post(path)
                .then().statusCode(400).body("message", containsString("Both"));
        named(JSON).queryParam("logStream", STREAM).body(bytes("{\"event\":1}")).post(path)
                .then().statusCode(400).body("message", containsString("Both"));
        given().contentType(JSON).queryParam("logGroup", group, group + "-other").queryParam("logStream", STREAM)
                .body(bytes("{\"event\":1}")).post(path)
                .then().statusCode(400).body("message", containsString("more than once"));
        given().contentType(JSON).header("x-aws-log-group", group, group + "-other")
                .header("x-aws-log-stream", STREAM).body(bytes("{\"event\":1}")).post(path)
                .then().statusCode(400).body("message", containsString("more than once"));

        assertEquals(List.of(), messages());
    }

    /** "Query parameters are supported on all endpoints except OTLP." */
    @Test
    void openTelemetryLogsAreNamedByHeadersAlone() {
        given().contentType(JSON).queryParam("logGroup", group).queryParam("logStream", STREAM).body(bytes("{}"))
                .post(OTLP).then().statusCode(400).body("code", equalTo(3))
                .body("message", containsString("x-aws-log-group"));
    }

    @ParameterizedTest
    @ValueSource(strings = {COLLECTOR, LINES, STRUCTURED, OTLP})
    void aLogGroupOrStreamThereIsNoneOfIsNotFound(String path) {
        given().contentType(JSON).header("x-aws-log-group", group + "-none").header("x-aws-log-stream", STREAM)
                .body(bytes("{}")).post(path)
                .then().statusCode(404).body("message", equalTo("The specified log group does not exist."));
        given().contentType(JSON).header("x-aws-log-group", group).header("x-aws-log-stream", "none")
                .body(bytes("{}")).post(path)
                .then().statusCode(404).body("message", equalTo("The specified log stream does not exist."));
    }

    @ParameterizedTest
    @CsvSource({COLLECTOR + "," + NDJSON, LINES + ",text/plain", STRUCTURED + "," + PROTOBUF, OTLP + "," + NDJSON})
    void aContentTypeTheEndpointDoesNotListIsRefused(String path, String type) {
        named(type).body(bytes("{\"event\":1}")).post(path).then().statusCode(400);

        assertEquals(List.of(), messages());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /services/collector/event | {"event":
            /ingest/bulk              | {broken
            /ingest/json              | {"message":
            /v1/logs                  | {"resourceLogs":
            """)
    void aBodyThatIsNotOfTheFormatIsRefused(String path, String body) {
        named(JSON).body(bytes(body)).post(path).then().statusCode(400);
        named(JSON).header("Content-Encoding", "gzip").body(bytes("{}")).post(path).then().statusCode(400);
        named(JSON).header("Content-Encoding", "br").body(bytes("{}")).post(path).then().statusCode(400);

        assertEquals(List.of(), messages());
    }

    @Test
    void anErrorOfTheOpenTelemetryEndpointIsAStatusInTheEncodingOfTheRequest() throws Exception {
        byte[] error = named(PROTOBUF).body(new byte[] {1, 2, 3}).post(OTLP)
                .then().statusCode(400).contentType(PROTOBUF).extract().asByteArray();
        assertEquals(3, Status.parseFrom(error).getCode());
        named(JSON).body(bytes("[]")).post(OTLP).then().statusCode(400).contentType(JSON).body("code", equalTo(3));
    }

    @ParameterizedTest
    @ValueSource(strings = {COLLECTOR, LINES, STRUCTURED})
    void aRequestIsNoLargerThanOneMebibyteUnpacked(String path) throws Exception {
        byte[] body = bytes("{\"event\":1}" + " ".repeat(1024 * 1024));
        named(JSON).body(body).post(path).then().statusCode(400).body("message", containsString("maximum size"));
        named(JSON).header("Content-Encoding", "gzip").body(GzipFixtures.gzip(body)).post(path)
                .then().statusCode(400).body("message", containsString("maximum size"));

        assertEquals(List.of(), messages());
    }

    /** "Bearer token authentication must be enabled on the log group before you can use an API key." */
    @ParameterizedTest
    @ValueSource(strings = {COLLECTOR, LINES, STRUCTURED, OTLP})
    void aBearerTokenIsTakenOnlyWhereTheLogGroupAllowsIt(String path) {
        String body = path.equals(OTLP) ? "{\"resourceLogs\":[{\"scopeLogs\":[{\"logRecords\":[{\"body\":"
                + "{\"stringValue\":\"a\"}}]}]}]}" : "{\"event\":\"a\"}";
        String key = "Bearer " + apiKey();
        named(JSON).header("Authorization", key).body(bytes(body)).post(path).then().statusCode(403);
        assertEquals(List.of(), messages());

        allowBearerTokens(true);
        named(JSON).header("Authorization", key).body(bytes(body)).post(path).then().statusCode(200);
        assertEquals(1, messages().size());

        allowBearerTokens(false);
        named(JSON).header("Authorization", key).body(bytes(body)).post(path).then().statusCode(403);
        assertEquals(1, messages().size());
    }

    @Test
    void aLogGroupReportsWhetherItTakesBearerTokens() {
        assertEquals(false, described("bearerTokenAuthenticationEnabled"));
        allowBearerTokens(true);
        assertEquals(true, described("bearerTokenAuthenticationEnabled"));
    }

    private void allowBearerTokens(boolean allowed) {
        LogsRequests.logs("PutBearerTokenAuthentication", Map.of("logGroupIdentifier", group,
                "bearerTokenAuthenticationEnabled", allowed)).then().statusCode(200);
    }

    private Object described(String member) {
        return LogsRequests.logs("DescribeLogGroups", Map.of("logGroupNamePrefix", group)).then().statusCode(200)
                .extract().path("logGroups[0]." + member);
    }

    private static String apiKey() {
        String user = "logs-http-" + UniqueNames.Base36Nanos.suffix();
        iam("CreateUser", user).post("/").then().statusCode(200);
        String key = iam("CreateServiceSpecificCredential", user).formParam("ServiceName", "logs.amazonaws.com")
                .post("/").then().statusCode(200).extract().xmlPath()
                .getString("CreateServiceSpecificCredentialResponse.CreateServiceSpecificCredentialResult"
                        + ".ServiceSpecificCredential.ServiceCredentialSecret");
        assertTrue(key.startsWith("ACWL"), key);
        return key;
    }

    private static RequestSpecification iam(String action, String user) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261228/us-east-1/iam/aws4_request")
                .formParam("Action", action).formParam("UserName", user);
    }

    private RequestSpecification named(String type) {
        return given().contentType(type).header("x-aws-log-group", group).header("x-aws-log-stream", STREAM);
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private List<String> messages() {
        return events().jsonPath().getList("events.message", String.class);
    }

    private Response events() {
        Response events = LogsRequests.logs("GetLogEvents", Map.of("logGroupName", group, "logStreamName", STREAM,
                "startFromHead", true));
        events.then().statusCode(200);
        return events;
    }
}
