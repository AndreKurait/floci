package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the value of a property says of the requests its handler makes for it. */
class CfnPropertyValuesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            '5'                                   | '7'                                   | GIVE
            ''                                    | '7'                                   | GIVE
            '7'                                   | ''                                    | REMOVE
            '{"a": "1"}'                          | ''                                    | REMOVE
            '{"general_log": "off"}'              | ''                                    | REMOVE
            '{}'                                  | ''                                    | TAKE
            '[]'                                  | ''                                    | TAKE
            'true'                                | 'false'                               | DROP
            ''                                    | 'false'                               | TAKE
            'true'                                | ''                                    | REMOVE
            'false'                               | ''                                    | TAKE
            '"ENABLED"'                           | '"DISABLED"'                          | DROP
            '["a"]'                               | ''                                    | DROP
            'false'                               | 'true'                                | GIVE
            '"DISABLED"'                          | '"ENABLED"'                           | GIVE
            '{"Webhook": true}'                   | '{"Webhook": false}'                  | TAKE
            '{"a": "1"}'                          | '{"a": "2"}'                          | GIVE
            '{"a": "1", "b": "2"}'                | '{"a": "1"}'                          | TAKE
            '{"a": "1"}'                          | '{"a": "1", "b": "2"}'                | GIVE
            '["a"]'                               | '["a", "b"]'                          | GIVE
            '["a", "b"]'                          | '["b"]'                               | DROP
            '["a"]'                               | '["b"]'                               | GIVE DROP
            '["a", "b"]'                          | '["b", "a"]'                          | GIVE
            '[{"Id": "a", "Port": 1}]'            | '[{"Id": "a", "Port": 2}]'            | GIVE
            '[{"Id": "a"}, {"Id": "b"}]'          | '[{"Id": "a", "Port": 2}]'            | GIVE DROP
            '[{"Port": 1}]'                       | '[{"Port": 2}]'                       | GIVE
            '[{"Id": "a", "RoleArn": "r"}]'       | '[{"Id": "b", "RoleArn": "r"}]'       | GIVE DROP
            '[{"Id": "a", "Arn": "q"}]'           | '[{"Id": "b", "Arn": "q"}]'           | GIVE DROP
            '[{"PolicyArn": "a", "To": 1}]'       | '[{"PolicyArn": "a", "To": 2}]'       | GIVE
            '[{"PolicyArn": "a"}]'                | '[{"PolicyArn": "b"}]'                | GIVE DROP
            '[{"PolicyArn": "a", "To": 1}]'       | '[{"PolicyArn": "a"}]'                | GIVE
            '[{"Port": 1}, {"Port": 2}]'          | '[{"Port": 2}]'                       | DROP
            """)
    void aChangeGivesTakesOrDropsWhatItsValuesSay(String prior, String current, String grants) {
        assertEquals(Arrays.stream(grants.split(" ")).map(Grant::valueOf).toList(),
                CfnPropertyValues.change(read(prior), read(current)));
    }

    /** The values a list property gives, as {@link CloudFormationTemplateEngine#resolveStringList} gives a resource. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            '["a", "b"]'            | '["a", "b"]'
            '["a", ["b", "c"]]'     | '["a", "b", "c"]'
            '["a", "", " ", null]'  | '["a"]'
            '"a,b"'                 | '["a", "b"]'
            '"a"'                   | '["a"]'
            '""'                    | '[]'
            '["a,b"]'               | '["a,b"]'
            '7'                     | '[7]'
            """)
    void aListHasTheEntriesTheResourceIsMadeWith(String value, String entries) {
        assertEquals(read(entries), CfnPropertyValues.entries(read(value)));
    }

    @Test
    void aPropertyWithNoValueListsNothing() {
        assertNull(CfnPropertyValues.entries(null));
        assertNull(CfnPropertyValues.entries(read("null")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1]", "{\"Interval\": 30}", "{\"TopicArn\": \"a\", \"Enabled\": true}",
            "\"{\\\"Statement\\\": []}\""})
    void aListOrAStructureSetsSomething(String value) {
        assertTrue(CfnPropertyValues.sets(read(value)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "\"STANDARD\"", "true", "[]", "{}", "{\"Status\": \"ENABLED\"}",
            "{\"Status\": \"Suspended\", \"Days\": 3}", "\"{not json\""})
    void aPlainValueAndASwitchMayBeWhatTheResourceHasAnyway(String value) {
        assertFalse(CfnPropertyValues.sets(read(value)));
    }

    @Test
    void aPartOfAPropertyIsKnownByTheEntryItIsIn() {
        String part = "Replicas[Region]/Stream/Policy";
        JsonNode replicas = read("""
                [{"Region": "a", "Stream": {"Policy": 1, "View": 2}}, {"Region": "b", "Stream": {}}, {"Region": "c"},
                 {"Region": "a", "Stream": {"Policy": 3}}]""");

        assertEquals("Replicas", CfnPropertyValues.property(part));
        Map<String, JsonNode> found = CfnPropertyValues.part(part, replicas);
        assertEquals(List.of("/a", "/b", "/a/3"), List.copyOf(found.keySet()));
        assertEquals("[1, null, 3]", found.values().toString());
        assertEquals(read("""
                [{"Region": "a", "Stream": {"View": 2}}, {"Region": "b", "Stream": {}}, {"Region": "c"},
                 {"Region": "a", "Stream": {}}]"""), CfnPropertyValues.without(List.of(part), replicas));
        assertEquals(Map.of(), CfnPropertyValues.part(part, null));
        assertNull(CfnPropertyValues.without(List.of(part), null));
    }

    private static JsonNode read(String json) {
        return json == null || json.isEmpty() ? null : JacksonConfig.jsonMapper().readTree(json);
    }
}
