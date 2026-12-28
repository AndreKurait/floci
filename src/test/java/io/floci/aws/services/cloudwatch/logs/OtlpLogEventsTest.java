package io.floci.aws.services.cloudwatch.logs;

import com.google.protobuf.ByteString;
import io.floci.aws.core.common.AwsException;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.common.v1.KeyValueList;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import io.opentelemetry.proto.resource.v1.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The log events the OTLP endpoint of CloudWatch Logs reads of a request, in either of OTLP's encodings. */
class OtlpLogEventsTest {

    private static final long NOW = 1_770_000_000_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TRACE_ID = "5b8efff798038103d269b633813fc60c";
    private static final String SPAN_ID = "eee19b7ec3c1b174";

    private static final String JSON = """
            {"resourceLogs": [{
              "resource": {"attributes": [{"key": "service.name", "value": {"stringValue": "checkout"}}]},
              "scopeLogs": [{
                "scope": {"name": "app", "version": "1.0"},
                "logRecords": [{
                  "timeUnixNano": "1771007942123456789", "observedTimeUnixNano": "1771007943000000000",
                  "severityNumber": 9, "severityText": "INFO", "traceId": "%s", "spanId": "%s", "flags": 1,
                  "body": {"kvlistValue": {"values": [
                    {"key": "message", "value": {"stringValue": "order placed"}},
                    {"key": "items", "value": {"arrayValue": {"values": [{"intValue": "2"}, {"doubleValue": 1.5}]}}}
                  ]}},
                  "attributes": [{"key": "paid", "value": {"boolValue": true}},
                                 {"key": "raw", "value": {"bytesValue": "AQI="}}]
                }]
              }]
            }]}""".formatted(TRACE_ID, SPAN_ID);

    private static final String EVENT = """
            {"resource": {"attributes": {"service.name": "checkout"}},
             "scope": {"name": "app", "version": "1.0"},
             "timeUnixNano": 1771007942123456789, "observedTimeUnixNano": 1771007943000000000,
             "severityNumber": 9, "severityText": "INFO", "traceId": "%s", "spanId": "%s", "flags": 1,
             "body": {"message": "order placed", "items": [2, 1.5]},
             "attributes": {"paid": true, "raw": "AQI="}}""".formatted(TRACE_ID, SPAN_ID);

    @Test
    void eitherEncodingGivesTheSameEvent() {
        List<Map<String, Object>> ofJson = json(JSON);
        List<Map<String, Object>> ofProtobuf = protobuf(request());

        assertEquals(1, ofJson.size());
        assertEquals(1_771_007_942_123L, ofJson.getFirst().get("timestamp"));
        assertEquals(MAPPER.readTree(EVENT), message(ofJson.getFirst()));
        assertEquals(ofJson, ofProtobuf);
    }

    @Test
    void anEventWithoutItsOwnTimeIsOfTheTimeItWasObservedOrOfNow() {
        List<Map<String, Object>> events = json("""
                {"resourceLogs": [{"scopeLogs": [{"logRecords": [
                  {"observedTimeUnixNano": "1771007943000000000", "body": {"stringValue": "a"}},
                  {"body": {"stringValue": "b"}}]}]}]}""");

        assertEquals(List.of(1_771_007_943_000L, NOW), events.stream().map(event -> event.get("timestamp")).toList());
        assertEquals(MAPPER.readTree("{\"body\": \"b\"}"), message(events.getLast()));
    }

    @Test
    void eachRecordOfEachResourceAndScopeIsAnEvent() {
        List<Map<String, Object>> events = json("""
                {"resourceLogs": [
                  {"resource": {"attributes": [{"key": "n", "value": {"intValue": "1"}}]},
                   "scopeLogs": [{"scope": {"name": "x"}, "logRecords": [{"severityText": "a"}, {"severityText": "b"}]},
                                 {"logRecords": [{"severityText": "c"}]}]},
                  {"scopeLogs": [{"logRecords": [{"severityText": "d"}]}]}]}""");

        assertEquals(List.of("""
                        {"resource": {"attributes": {"n": 1}}, "scope": {"name": "x"}, "severityText": "a"}""", """
                        {"resource": {"attributes": {"n": 1}}, "scope": {"name": "x"}, "severityText": "b"}""", """
                        {"resource": {"attributes": {"n": 1}}, "severityText": "c"}""", """
                        {"severityText": "d"}""").stream().map(MAPPER::readTree).toList(),
                events.stream().map(OtlpLogEventsTest::message).toList());
    }

    @Test
    void aRequestWithoutRecordsHasNoEvents() {
        assertEquals(List.of(), json("{}"));
        assertEquals(List.of(), json("{\"resourceLogs\": [], \"unknown\": 1}"));
        assertEquals(List.of(), read(new byte[0], false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "{\"resourceLogs\": 5}", "{\"resourceLogs\": [", "null",
            "{\"resourceLogs\": [{\"scopeLogs\": [{\"logRecords\": [{\"traceId\": \"xyz\"}]}]}]}"})
    void aBodyThatIsNoLogsRequestIsRefused(String body) {
        assertInvalid(body.getBytes(StandardCharsets.UTF_8), true);
    }

    @Test
    void bytesThatAreNoLogsRequestAreRefused() {
        assertInvalid("{\"resourceLogs\": []}".getBytes(StandardCharsets.UTF_8), false);
    }

    /** "Each unique resource and corresponding scope should not exceed 16 KB of size." */
    @Test
    void aResourceAndItsScopeAreHeldToSixteenKilobytes() {
        assertEquals(1, protobuf(withResource("x".repeat(16 * 1024 - 100))).size());
        assertInvalid(withResource("x".repeat(16 * 1024)).toByteArray(), false);
    }

    private static ExportLogsServiceRequest withResource(String value) {
        return ExportLogsServiceRequest.newBuilder().addResourceLogs(ResourceLogs.newBuilder()
                .setResource(Resource.newBuilder().addAttributes(attribute("name", text(value))))
                .addScopeLogs(ScopeLogs.newBuilder().addLogRecords(LogRecord.newBuilder().setSeverityText("INFO"))))
                .build();
    }

    private static ExportLogsServiceRequest request() {
        AnyValue items = AnyValue.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(AnyValue.newBuilder().setIntValue(2))
                .addValues(AnyValue.newBuilder().setDoubleValue(1.5))).build();
        LogRecord record = LogRecord.newBuilder()
                .setTimeUnixNano(1_771_007_942_123_456_789L)
                .setObservedTimeUnixNano(1_771_007_943_000_000_000L)
                .setSeverityNumber(SeverityNumber.SEVERITY_NUMBER_INFO)
                .setSeverityText("INFO")
                .setTraceId(ByteString.copyFrom(HexFormat.of().parseHex(TRACE_ID)))
                .setSpanId(ByteString.copyFrom(HexFormat.of().parseHex(SPAN_ID)))
                .setFlags(1)
                .setBody(AnyValue.newBuilder().setKvlistValue(KeyValueList.newBuilder()
                        .addValues(attribute("message", text("order placed")))
                        .addValues(attribute("items", items))))
                .addAttributes(attribute("paid", AnyValue.newBuilder().setBoolValue(true).build()))
                .addAttributes(attribute("raw", AnyValue.newBuilder()
                        .setBytesValue(ByteString.copyFrom(new byte[] {1, 2})).build()))
                .build();
        return ExportLogsServiceRequest.newBuilder().addResourceLogs(ResourceLogs.newBuilder()
                .setResource(Resource.newBuilder().addAttributes(attribute("service.name", text("checkout"))))
                .addScopeLogs(ScopeLogs.newBuilder()
                        .setScope(InstrumentationScope.newBuilder().setName("app").setVersion("1.0"))
                        .addLogRecords(record))).build();
    }

    private static KeyValue attribute(String key, AnyValue value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    private static AnyValue text(String value) {
        return AnyValue.newBuilder().setStringValue(value).build();
    }

    private static List<Map<String, Object>> json(String body) {
        return read(body.getBytes(StandardCharsets.UTF_8), true);
    }

    private static List<Map<String, Object>> protobuf(ExportLogsServiceRequest request) {
        return read(request.toByteArray(), false);
    }

    private static List<Map<String, Object>> read(byte[] body, boolean json) {
        HttpLogBatch batch = new HttpLogBatch(1024 * 1024, 1024 * 1024);
        OtlpLogEvents.read(body, json, NOW, batch);
        return batch.events();
    }

    private static void assertInvalid(byte[] body, boolean json) {
        AwsException refused = assertThrows(AwsException.class, () -> read(body, json));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private static JsonNode message(Map<String, Object> event) {
        return MAPPER.readTree((String) event.get("message"));
    }
}
