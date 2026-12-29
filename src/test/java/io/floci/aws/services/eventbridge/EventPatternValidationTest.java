package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventPatternValidationTest {

    private static final String REASON = "Event pattern is not valid. Reason: ";
    private static final String LARGE = "9007199254740993";

    /** The reason and the column AWS answers for each. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{ not valid | 3 | Unexpected character ('n' (code 110)): was expecting double-quote to start field name",
            "[\"orders\"] | 2 | Filter is not an object",
            "\"orders\" | 2 | Filter is not an object",
            "{\"source\": \"aws.ecs\"} | 13 | \"source\" must be an object or an array",
            "{\"source\": [{\"bogus-op\": \"x\"}]} | 27 | Unrecognized match type bogus-op",
            "{\"detail\": {\"lastStatus\": []}} | 29 | Empty arrays are not allowed",
            "{\"detail\": {\"group\": [{\"prefix\": 5}]}} | 35 | prefix match pattern must be a string",
            "{\"detail\": {\"s\": [{\"suffix\": 5}]}} | 31 | suffix match pattern must be a string",
            "{\"detail\": {\"s\": [{\"prefix\": {}}]}} | 32 | Prefix expression name not found",
            "{\"detail\": {\"s\": [{\"suffix\": {}}]}} | 32 | Suffix expression name not found",
            "{\"detail\": {\"s\": [{\"prefix\": {\"equals-ignore-case\": 5}}]}} | 54 "
                    + "| equals-ignore-case match pattern must be a string",
            "{\"detail\": {\"s\": [{\"equals-ignore-case\": 5}]}} | 43 "
                    + "| equals-ignore-case match pattern must be a string",
            "{\"detail\": {\"s\": [{\"cidr\": 5}]}} | 29 | prefix match pattern must be a string",
            "{\"detail\": {\"s\": [{\"cidr\": null}]}} | 32 | prefix match pattern must be a string",
            "{\"detail\": {\"s\": [{\"cidr\": [\"10.1.0.0/16\"]}]}} | 29 | prefix match pattern must be a string",
            "{\"detail\": {\"n\": [{\"exists\": \"true\"}]}} | 31 | exists match pattern must be either true or false.",
            "{\"detail\": {\"s\": [{\"wildcard\": 5}]}} | 33 | wildcard match pattern must be a string",
            "{\"detail\": {\"s\": [{\"wildcard\": \"a\\\\b\"}]}} | 38 | Invalid escape character at pos 2",
            "{\"detail\": {\"s\": [{\"wildcard\": \"a**b\"}]}} | 38 | Consecutive wildcard characters at pos 2",
            "{\"detail\": {\"s\": [{\"wildcard\": \"***\"}]}} | 37 | Consecutive wildcard characters at pos 1",
            "{\"detail\": {\"n\": [{\"numeric\": [\"bogus\", 1]}]}} | 42 | Unrecognized numeric range operator: bogus",
            "{\"detail\": {\"n\": [{\"numeric\": [\">\"]}]}} | 36 | Value of > must be numeric",
            "{\"detail\": {\"s\": [{\"numeric\": [\">\", \"5\"]}]}} | 38 | Value of > must be numeric",
            "{\"detail\": {\"n\": [{\"numeric\": [\"=\", Infinity]}]}} | 45 | Non-standard token 'Infinity': "
                    + "enable `JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS` to allow",
            "{\"detail\": {\"n\": [{\"numeric\": [\"=\", " + LARGE + "]}]}} | 54 | Cannot compare number : " + LARGE,
            "{\"detail\": {\"n\": [{\"numeric\": [\"=\", -" + LARGE + "]}]}} | 55 | Cannot compare number : -" + LARGE,
            "{\"detail\": {\"metric\": [{\"numeric\": [\">=\", 0, \"<\", " + LARGE + "]}]}} | 68 "
                    + "| Cannot compare number : " + LARGE,
            "{\"detail\": {\"q\": [{\"anything-but\": [" + LARGE + ", 9007199254740995]}]}} | 53 "
                    + "| Cannot compare number : " + LARGE,
            "{\"detail\": {\"s\": [{\"anything-but\": null}]}} | 40 "
                    + "| Value of anything-but must be an array or single string/number value.",
            "{\"detail\": {\"s\": [{\"anything-but\": {}}]}} | 38 | Anything-But expression name not found",
            "{\"detail\": {\"s\": [{\"anything-but\": []}]}} | 38 "
                    + "| Inside anything but list, either all values are number or string, mixed type is not supported",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"exists\": true}}]}} | 51 "
                    + "| Unsupported anything-but pattern: exists",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"cidr\": \"10.0.0.0/8\"}}]}} | 46 "
                    + "| Unsupported anything-but pattern: cidr",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"suffix\": \"\"}}]}} | 49 | Null prefix/suffix not allowed",
            "{\"detail\": {\"stopCode\": [{\"anything-but\": {\"prefix\": 5}}]}} | 55 "
                    + "| prefix/suffix match pattern must be a string",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"suffix\": {\"x\": \"y\"}}}]}} | 48 "
                    + "| Value of anything-but must be an array or single string/number value.",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"wildcard\": [\"a**b\"]}}]}} | 57 "
                    + "| Consecutive wildcard characters at pos 2",
            "{\"$or\": [{\"source\": [\"orders\"]}]} | 33 | There must have at least 2 Objects in $or relationship."
    })
    void aRefusalNamesItsReasonAndItsPlace(String pattern, int column, String reason) {
        String expected = REASON + reason + at(pattern, column);
        assertRefused(expected, () -> EventPatternValidation.require(pattern));
        if (!pattern.startsWith("{\"$or\"") && !pattern.contains("{\"suffix\": {\"x\"")
                && !pattern.contains("\"anything-but\": {\"wildcard\"")) {
            assertRefused(expected, () -> EventPatternValidation.requireOfRule("r", pattern));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "{\"detail\": {\"s\": [{\"anything-but\": {\"prefix\": [\"a\", 1]}}]}}; 54 "
                    + "; prefix/suffix match pattern must be a string",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"equals-ignore-case\": [\"a\", 1]}}]}}; 66; Inside "
                    + "anything-but/equals-ignore-case list, number|start|null|boolean is not supported.",
            "{\"detail\": {\"s\": [{\"anything-but\": [null]}]}}; 41 "
                    + "; Inside anything but list, start|null|boolean is not supported."
    })
    void aWrongTypeInAListNamesItsPlaceTwice(String pattern, int column, String reason) {
        String at = at(pattern, column);
        assertRefused(REASON + reason + at + at, () -> EventPatternValidation.require(pattern));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"detail\": {\"s\": [{\"cidr\": \"abc\"}]}} | Malformed CIDR, one '/' required",
            "{\"detail\": {\"s\": [{\"cidr\": \"10.0.0.0/32\"}]}} | IPv4 mask bits must be < 32",
            "{\"detail\": {\"s\": [{\"cidr\": \"2001:db8::/129\"}]}} | IPv6 mask bits must be < 128",
            "{\"detail\": {\"q\": [{\"anything-but\": " + LARGE + "}]}} | Cannot compare number : " + LARGE
    })
    void someReasonsNameNoPlace(String pattern, String reason) {
        assertRefused(REASON + reason, () -> EventPatternValidation.require(pattern));
        assertRefused(REASON + reason, () -> EventPatternValidation.requireOfRule("r", pattern));
    }

    /** PutRule answers with the reason of the grammar before {@code $or}, unless one of the two takes the pattern. */
    @Test
    void aRuleIsReadByBothGrammars() {
        String single = "{\"$or\": [{\"detail\": {\"k\": [\"zz\"]}}]}";
        assertRefused(REASON + "Unrecognized match type detail" + at(single, 22),
                () -> EventPatternValidation.requireOfRule("r", single));
        String ignoreCase = "{\"detail\": {\"k\": [{\"anything-but\": {\"equals-ignore-case\": [\"a\", 1]}}]}}";
        String at = at(ignoreCase, 66);
        assertRefused(REASON + "Inside anything-but/ignore-case list, number|start|null|boolean is not supported."
                + at + at, () -> EventPatternValidation.requireOfRule("r", ignoreCase));
        String wildcard = "{\"detail\": {\"k\": [{\"anything-but\": {\"wildcard\": 5}}]}}";
        assertRefused(REASON + "Unsupported anything-but pattern: wildcard" + at(wildcard, 50),
                () -> EventPatternValidation.requireOfRule("r", wildcard));
        assertDoesNotThrow(() -> EventPatternValidation.requireOfRule("r", wildcard.replace("5", "\"5*\"")));
        assertDoesNotThrow(() -> EventPatternValidation.requireOfRule("r", "{\"$or\": [\"a\"]}"));
    }

    @Test
    void aRulesPatternHoldsAtMost2048Characters() {
        String pattern = "{\"source\":[\"" + "y".repeat(2048 - 15) + "\"]}";
        assertDoesNotThrow(() -> EventPatternValidation.requireOfRule("orders", pattern));
        assertRefused("Parameter EventPattern for rule orders exceeds limit of 2048.",
                () -> EventPatternValidation.requireOfRule("orders", pattern + " "));
    }

    @Test
    void theBranchesOfAllOrsMultiplyToAtMost1000() {
        assertDoesNotThrow(() -> EventPatternValidation.require(ors(40, 25)));
        assertRefused(REASON + "Or operator is producing over 1000 rule combinations",
                () -> EventPatternValidation.require(ors(41, 25)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"source\": [\"a\", 1, 1.5e3, true, null, \"10.0.0.1\"]}",
            "{\"detail\": {\"a\": {\"b\": [{\"exists\": false}]}, \"n\": [{\"numeric\": [\">\", 0, \"<=\", 5]}, 3]}}",
            "{\"detail\": {\"s\": [{\"anything-but\": [5, 6]}, {\"anything-but\": \"x\"}, {\"anything-but\": 5}]}}",
            "{\"detail\": {\"s\": [{\"anything-but\": {\"prefix\": [\"a\", \"b\"]}}, "
                    + "{\"anything-but\": {\"suffix\": \"c\"}}]}}",
            "{\"detail\": {\"s\": [{\"prefix\": {\"equals-ignore-case\": \"a\"}}, {\"suffix\": \"\"}]}}",
            "{\"detail\": {\"s\": [{\"wildcard\": \"a\\\\*b*\\\\\\\\\"}, "
                    + "{\"cidr\": \"10.0.0.0/31\"}, {\"cidr\": \"::/0\"}]}}",
            "{\"detail\": {\"n\": [" + LARGE + "]}}",
            "{\"$or\": [{\"source\": [\"a\"]}, {\"detail\": {\"$or\": [{\"a\": [1]}, {\"b\": [2]}]}}]}"
    })
    void whatAwsTakesIsTaken(String pattern) {
        assertDoesNotThrow(() -> EventPatternValidation.require(pattern));
        assertDoesNotThrow(() -> EventPatternValidation.requireOfRule("r", pattern));
    }

    private static String ors(int sources, int types) {
        return "{\"$or\": [" + branches("source", sources) + "], \"detail\": {\"$or\": ["
                + branches("type", types) + "]}}";
    }

    private static String branches(String field, int count) {
        return IntStream.range(0, count).mapToObj(i -> "{\"" + field + "\": [\"" + i + "\"]}")
                .collect(Collectors.joining(","));
    }

    private static String at(String pattern, int column) {
        return "\n at [Source: (String)\"" + pattern + "\"; line: 1, column: " + column + "]";
    }

    private static void assertRefused(String expected, Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("InvalidEventPatternException", e.getErrorCode());
        assertEquals(expected, e.getMessage());
    }
}
