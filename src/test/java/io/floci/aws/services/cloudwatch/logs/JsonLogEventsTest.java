package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The events the HLC, NDJSON and structured JSON endpoints of CloudWatch Logs read of a request's body. */
class JsonLogEventsTest {

    private static final long NOW = 1_770_000_000_000L;

    @FunctionalInterface
    private interface Format {

        void read(byte[] body, long now, HttpLogBatch batch);
    }

    @Test
    void theCollectorReadsAnObjectAnArrayAndObjectsOneAfterTheOther() {
        assertEquals(List.of(event(NOW, "{\"event\":\"a\"}")), collector("{\"event\": \"a\"}"));
        assertEquals(List.of(event(NOW, "{\"event\":\"a\"}"), event(NOW, "{\"event\":\"b\"}")),
                collector("[{\"event\": \"a\"}, {\"event\": \"b\"}]"));
        assertEquals(List.of(event(NOW, "{\"event\":\"a\"}"), event(NOW, "{\"event\":\"b\"}"),
                event(NOW, "{\"event\":\"c\"}")), collector("{\"event\":\"a\"}{\"event\":\"b\"}\n{\"event\":\"c\"}"));
    }

    @Test
    void theCollectorReadsTheEventsOfAnEventThatIsAnArrayOfThem() {
        assertEquals(List.of(event(1_486_683_865_000L, "{\"time\":1486683865,\"event\":{\"message\":\"a\"}}"),
                        event(NOW, "{\"event\":\"b\"}")),
                collector("{\"event\": [{\"time\": 1486683865, \"event\": {\"message\": \"a\"}},"
                        + " {\"event\": \"b\"}]}"));
        assertEquals(List.of(event(NOW, "{\"event\":[1,2]}")), collector("{\"event\": [1, 2]}"));
    }

    /** The time of the HLC format is in seconds, with a fraction for the milliseconds. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            1486683865          | 1486683865000
            1486683865.123      | 1486683865123
            "1486683865.500"    | 1486683865500
            1.486683865e9       | 1486683865000
            "yesterday"         | 1770000000000
            -5                  | 1770000000000
            1e999999999         | 1770000000000
            null                | 1770000000000
            true                | 1770000000000
            """)
    void theCollectorsTimeIsInSeconds(String time, long expected) {
        assertEquals(List.of(expected), timestamps(collector("{\"time\": " + time + ", \"event\": \"a\"}")));
    }

    @Test
    void theCollectorSkipsWhatHasNoEvent() {
        assertEquals(List.of(event(NOW, "{\"event\":\"a\"}")),
                collector("[{\"message\": \"none\"}, 5, {\"event\": \"a\"}]"));
        assertEquals(List.of(), collector("{\"message\": \"none\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "{\"event\": ", "event=a", "{\"event\": \"a\"} trailing"})
    void theCollectorRefusesABodyThatIsNoJson(String body) {
        assertRefused(JsonLogEvents::collector, body);
    }

    @Test
    void eachLineIsAValueAndAnArraysElementsAreEvents() {
        assertEquals(List.of(event(1_771_007_942_000L, "{\"timestamp\":1771007942000,\"message\":\"a\"}"),
                        event(NOW, "{\"message\":\"b\"}"), event(NOW, "plain text"), event(NOW, "42"),
                        event(NOW, "{\"message\":\"c\"}"), event(5, "{\"timestamp\":5}")),
                lines("""
                        {"timestamp": 1771007942000, "message": "a"}
                        {"message": "b"}

                        "plain text"
                        42
                        [{"message": "c"}, {"timestamp": 5}]
                        """));
    }

    @Test
    void aLineThatIsNoJsonIsSkippedUnlessEveryLineIs() {
        assertEquals(List.of(event(NOW, "{\"a\":1}"), event(NOW, "{\"b\":2}")),
                lines("{\"a\":1}\r\n{broken\r\n{\"x\":1} {\"y\":2}\r\n{\"b\":2}"));
        AwsException refused = assertRefused(JsonLogEvents::lines, "{broken\nnot json\n");
        assertEquals("All events were invalid", refused.getMessage());
        assertEquals(List.of(), lines("\n \n"));
        assertEquals(List.of(), lines(""));
    }

    @Test
    void structuredJsonIsAnObjectOrTheObjectsOfAnArray() {
        assertEquals(List.of(event(7, "{\"timestamp\":7,\"message\":\"a\"}")),
                structured("{\"timestamp\": 7, \"message\": \"a\"}"));
        assertEquals(List.of(event(NOW, "{\"message\":\"a\"}"), event(NOW, "{\"message\":\"b\"}")),
                structured("[{\"message\": \"a\"}, \"text\", 4, null, {\"message\": \"b\"}]"));
        assertEquals(List.of(), structured("\"text\""));
        assertEquals(List.of(event(NOW, "{\"a\":1}")), structured("{\"a\":1}\n{\"b\":2}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"a\":", "a=1"})
    void structuredJsonRefusesABodyThatIsNone(String body) {
        assertRefused(JsonLogEvents::structured, body);
    }

    @Test
    void aTimestampIsANumberOfMilliseconds() {
        assertEquals(List.of(NOW, 9L, 9L, NOW, NOW), timestamps(structured("""
                [{"timestamp": "9"}, {"timestamp": 9}, {"timestamp": 9.7}, {"timestamp": -1},
                 {"timestamp": 9223372036854775808}]""")));
    }

    /** A number is stored with the digits it was sent with. */
    @Test
    void aNumberKeepsItsDigits() {
        assertEquals(List.of(event(NOW, "{\"a\":1.10,\"b\":12345678901234567890.123456789}")),
                structured("{\"a\": 1.10, \"b\": 12345678901234567890.123456789}"));
    }

    @Test
    void aRequestIsHeldToTheLimitsOfItsEndpoint() {
        assertEquals(1, structured("{\"a\":\"" + "x".repeat(256 * 1024 - 8) + "\"}").size());
        assertEquals("Log event too large: 262145 bytes exceeds limit of 262144",
                assertRefused(JsonLogEvents::structured, "{\"a\":\"" + "x".repeat(256 * 1024 - 7) + "\"}")
                        .getMessage());
        assertEquals(10_000, lines("1\n".repeat(10_000)).size());
        assertRefused(JsonLogEvents::lines, "1\n".repeat(10_001));
        // Five events of 200,000 bytes are within 1 MB, but not with a sixth.
        String line = "\"" + "x".repeat(200_000) + "\"\n";
        assertEquals(5, lines(line.repeat(5)).size());
        assertRefused(JsonLogEvents::lines, line.repeat(6));
    }

    /** 26 bytes are counted for each event besides its own. */
    @Test
    void theSizeOfARequestCountsTwentySixBytesForEachEvent() {
        HttpLogBatch batch = new HttpLogBatch(100, 100);
        batch.add(1, "x".repeat(24));
        batch.add(2, "\u00e9".repeat(12));
        assertEquals(List.of(event(1, "x".repeat(24)), event(2, "\u00e9".repeat(12))), batch.events());
        assertThrows(AwsException.class, () -> batch.add(3, ""));
    }

    private static List<Map<String, Object>> collector(String body) {
        return read(JsonLogEvents::collector, body);
    }

    private static List<Map<String, Object>> lines(String body) {
        return read(JsonLogEvents::lines, body);
    }

    private static List<Map<String, Object>> structured(String body) {
        return read(JsonLogEvents::structured, body);
    }

    private static List<Map<String, Object>> read(Format format, String body) {
        HttpLogBatch batch = new HttpLogBatch(256 * 1024, 1024 * 1024);
        format.read(body.getBytes(StandardCharsets.UTF_8), NOW, batch);
        return batch.events();
    }

    private static AwsException assertRefused(Format format, String body) {
        AwsException refused = assertThrows(AwsException.class, () -> read(format, body));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        return refused;
    }

    private static List<Object> timestamps(List<Map<String, Object>> events) {
        return events.stream().map(event -> event.get("timestamp")).toList();
    }

    private static Map<String, Object> event(long timestamp, String message) {
        return Map.of("timestamp", timestamp, "message", message);
    }
}
