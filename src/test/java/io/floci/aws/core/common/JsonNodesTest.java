package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The defaulted accessors and {@code documentText} against what Jackson 2.22.4 (the version main used) returned for the
 * same JSON. A JSON null and a missing value both read as the supplied default, so the defaults here are non-zero and
 * {@code true}. {@code asText} differs from Jackson 2 in one value: a null member of a request is one left out.
 */
class JsonNodesTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        // json | asInt(7) | asLong(7) | asDouble(7.5) | asBoolean(true) | asText("d") | documentText()
        "null         | 7           | 7          | 7.5    | true  | d       | null",
        "`\"abc\"`    | 7           | 7          | 7.5    | true  | abc     | abc",
        "`\"12\"`     | 12          | 12         | 12.0   | true  | 12      | 12",
        "`\" 1.9 \"`  | 1           | 1          | 1.9    | true  | ` 1.9 ` | ` 1.9 `",
        "`\"\"`       | 7           | 7          | 7.5    | true  | ``      | ``",
        "true         | 1           | 1          | 1.0    | true  | true    | true",
        "false        | 0           | 0          | 0.0    | false | false   | false",
        "2.7          | 2           | 2          | 2.7    | true  | 2.7     | 2.7",
        "3000000000   | -1294967296 | 3000000000 | 3.0E9  | true  | 3000000000 | 3000000000",
        "{}           | 7           | 7          | 7.5    | true  | ``      | ``",
        "[1]          | 7           | 7          | 7.5    | true  | ``      | ``",
    })
    void defaultedAccessorsMatchJackson2(String json, int asInt, long asLong, double asDouble, boolean asBoolean,
            String asTextDefault, String documentText) {
        JsonNode node = JacksonConfig.jsonMapper().readTree("{\"v\":" + json + "}").get("v");
        assertEquals(asInt, JsonNodes.asInt(node, 7));
        assertEquals(asLong, JsonNodes.asLong(node, 7L));
        assertEquals(asDouble, JsonNodes.asDouble(node, 7.5));
        assertEquals(asBoolean, JsonNodes.asBoolean(node, true));
        assertEquals(asTextDefault, JsonNodes.asText(node, "d"));
        assertEquals(documentText, JsonNodes.documentText(node));
        assertEquals(node.isNull() ? "" : documentText, JsonNodes.asText(node));
    }

    @ParameterizedTest(name = "missing value")
    @CsvSource(delimiter = '|', value = {"7 | 7 | 7.5 | true | d"})
    void aMissingValueReadsAsTheDefault(int asInt, long asLong, double asDouble, boolean asBoolean,
            String asTextDefault) {
        JsonNode missing = JacksonConfig.jsonMapper().readTree("{}").path("v");
        assertEquals(asInt, JsonNodes.asInt(missing, 7));
        assertEquals(asLong, JsonNodes.asLong(missing, 7L));
        assertEquals(asDouble, JsonNodes.asDouble(missing, 7.5));
        assertEquals(asBoolean, JsonNodes.asBoolean(missing, true));
        assertEquals(asTextDefault, JsonNodes.asText(missing, "d"));
        assertEquals("", JsonNodes.asText(missing));
        assertEquals("", JsonNodes.documentText(missing));
    }

    @Test
    void theMembersOfARequestLoseTheirOwnNullsAlone() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String kept = "{\"map\":{\"key\":null},\"list\":[null,{\"key\":null}],\"text\":\"\"}";
        String request = "{\"none\":null," + kept.substring(1);

        assertEquals(mapper.readValue(kept, Map.class), JsonNodes.members(mapper, request));
        assertEquals(mapper.readValue(kept, Map.class), JsonNodes.members(mapper, mapper.readTree(request)));
    }

    @Test
    void textsOfAListAndAnObjectKeepTheirOrderAndAreNoneForAnyOtherNode() {
        JsonNode node = JacksonConfig.jsonMapper()
                .readTree("{\"list\":[\"b\",1,true],\"object\":{\"z\":1,\"a\":\"x\"},\"text\":\"t\",\"none\":null}");

        assertEquals(List.of("b", "1", "true"), JsonNodes.asTexts(node.path("list")));
        assertEquals("{z=1, a=x}", JsonNodes.asTextMap(node.path("object")).toString());
        for (String other : List.of("text", "none", "missing")) {
            assertEquals(List.of(), JsonNodes.asTexts(node.path(other)));
            assertEquals(Map.of(), JsonNodes.asTextMap(node.path(other)));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"a\":null,\"b\":\"\",\"c\":0}       | {\"b\":\"\",\"c\":0}",
        "{\"a\":{\"b\":null,\"c\":{\"d\":null}}} | {\"a\":{\"c\":{}}}",
        "{\"a\":[null,{\"b\":null},[null]]}   | {\"a\":[null,{},[null]]}",
        "null                              | null",
    })
    void aCopyWithoutNullsKeepsThoseOfAList(String json, String expected) {
        JsonNode node = JacksonConfig.jsonMapper().readTree(json);
        String before = node.toString();

        assertEquals(expected, JsonNodes.withoutNulls(node).toString());
        assertEquals(before, node.toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"a\":null,\"b\":[null,{\"c\":null}]}             | {\"b\":[null,{}]}",
        "{\"tags\":{\"k\":null},\"a\":{\"tags\":{\"k\":null}}} | {\"tags\":{\"k\":null},\"a\":{\"tags\":{\"k\":null}}}",
        "{\"tags\":null,\"a\":[{\"tags\":{\"k\":null}}]}      | {\"a\":[{\"tags\":{\"k\":null}}]}",
        "{\"tags\":{\"k\":{\"b\":null}}}                   | {\"tags\":{\"k\":{}}}",
        "{\"tags\":{\"tags\":{\"b\":null}}}                | {\"tags\":{\"tags\":{}}}",
    })
    void aRequestWithoutNullsKeepsThoseOfAListAndOfTheMapsNamed(String json, String expected) {
        assertEquals(expected, JsonNodes.dropNulls(JacksonConfig.jsonMapper().readTree(json), "tags").toString());
    }
}
