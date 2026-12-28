package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemTagsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STACK_NAME = "aws:cloudformation:stack-name";

    @Test
    void aKeyIsGivenOnlyByTheThreadThatWritesAndOnlyWhileItDoes() throws InterruptedException {
        SystemTags.during(Set.of(STACK_NAME), () -> {
            assertTrue(SystemTags.given(STACK_NAME));
            assertFalse(SystemTags.given("aws:other"));
            assertFalse(SystemTags.given(null));
            SystemTags.during(Set.of(), () -> assertFalse(SystemTags.given(STACK_NAME)));
            assertTrue(SystemTags.given(STACK_NAME));
        });
        assertFalse(SystemTags.given(STACK_NAME));

        assertThrows(IllegalStateException.class, () -> SystemTags.during(Set.of(STACK_NAME), () -> {
            throw new IllegalStateException();
        }));
        assertFalse(SystemTags.given(STACK_NAME));

        boolean[] elsewhere = {true};
        SystemTags.during(Set.of(STACK_NAME), () -> {
            Thread other = Thread.ofVirtual().start(() -> elsewhere[0] = SystemTags.given(STACK_NAME));
            assertDoesNotInterrupt(other);
        });
        assertFalse(elsewhere[0]);
    }

    private static void assertDoesNotInterrupt(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Tags": [{"Key": "aws:cloudformation:stack-name", "Value": "s"}, {"Key": "a", "Value": "b"}]} | {"Tags": [{"Key": "a", "Value": "b"}]}
            {"Name": "n", "tags": [{"key": "aws:cloudformation:stack-name", "value": "s"}]} | {"Name": "n"}
            {"Name": "n", "Tags": {"aws:cloudformation:stack-name": "s", "a": "b"}} | {"Name": "n", "Tags": {"a": "b"}}
            {"Bucket": "b", "Tagging": {"TagSet": [{"Key": "aws:cloudformation:stack-name", "Value": "s"}]}} | {"Bucket": "b"}
            {"Tags": [{"Key": "aws:other", "Value": "s"}], "Rules": [], "Text": ""} | {"Tags": [{"Key": "aws:other", "Value": "s"}], "Rules": [], "Text": ""}
            """)
    void aRequestIsAskedForWithoutThem(String request, String asked) {
        JsonNode body = MAPPER.readTree(request);

        SystemTags.during(Set.of(STACK_NAME), () -> assertEquals(MAPPER.readTree(asked), SystemTags.without(body)));

        assertEquals(MAPPER.readTree(request), body);
        assertEquals(body, SystemTags.without(body));
    }

    @Test
    void aRequestThatGivesNothingElseIsNotAskedFor() {
        JsonNode own = MAPPER.readTree("{\"ResourceArn\": \"arn\", \"Tags\": {\"" + STACK_NAME + "\": \"s\"}}");
        JsonNode others = MAPPER.readTree("{\"ResourceArn\": \"arn\", \"Tags\": {\"" + STACK_NAME
                + "\": \"s\", \"a\": \"b\"}}");

        SystemTags.during(Set.of(STACK_NAME), () -> {
            assertTrue(SystemTags.only("wafv2:TagResource", own));
            assertFalse(SystemTags.only("wafv2:CreateIPSet", own));
            assertFalse(SystemTags.only("wafv2:TagResource", others));
        });
        assertFalse(SystemTags.only("wafv2:TagResource", own));
    }

    @Test
    void theyDoNotCountTowardsTheTagsAResourceCanHave() {
        assertEquals(1, SystemTags.counted(Map.of(STACK_NAME, "s", "AWS:other", "o", "a", "b")));
        assertEquals(1, SystemTags.counted(MAPPER.readTree("{\"" + STACK_NAME + "\": \"s\", \"a\": \"b\"}")));
        assertEquals(3, SystemTags.counted(MAPPER.readTree("[{\"Key\": \"" + STACK_NAME
                + "\"}, {\"key\": \"a\"}, {\"Key\": \"awsome\"}, {}]")));
    }

    @Test
    void theGivenOnesAreCountedOnlyWhileTheyAre() {
        JsonNode list = MAPPER.readTree("[{\"Key\": \"" + STACK_NAME + "\"}, {\"key\": \"" + STACK_NAME
                + "\"}, {\"Key\": \"aws:other\"}, {\"Key\": \"a\"}, \"" + STACK_NAME + "\"]");
        JsonNode map = MAPPER.readTree("{\"" + STACK_NAME + "\": \"s\", \"a\": \"b\"}");

        SystemTags.during(Set.of(STACK_NAME), () -> {
            assertEquals(2, SystemTags.givenIn(list));
            assertEquals(1, SystemTags.givenIn(map));
        });
        assertEquals(0, SystemTags.givenIn(list));
        assertEquals(0, SystemTags.givenIn(map));
    }
}
