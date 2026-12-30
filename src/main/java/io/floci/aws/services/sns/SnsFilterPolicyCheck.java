package io.floci.aws.services.sns;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Jackson2Values;
import io.floci.aws.core.common.XmlBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Set;

/**
 * Refuses a filter policy with an operator SNS does not have or a number it cannot compare with. AWS answers with the
 * reason of its open source matcher, event-ruler, and with the place its Jackson 2 parser has reached in the policy
 * without white space, so this walks that text with Jackson 2 as well.
 */
final class SnsFilterPolicyCheck {

    private static final JsonFactory JSON = new JsonFactory();
    private static final JsonFactory QUOTING_JSON = JsonFactory.builder()
            .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .build();
    private static final Set<String> NUMERIC_OPERATORS = Set.of("=", "<", "<=", ">", ">=");
    private static final Set<String> UPPER_BOUNDS = Set.of("<", "<=");
    private static final Set<String> NEGATED_MATCH_TYPES =
            Set.of("prefix", "suffix", "equals-ignore-case", "wildcard", "numeric");

    private final JsonParser parser;
    private final String parameter;

    private SnsFilterPolicyCheck(JsonParser parser, String parameter) {
        this.parser = parser;
        this.parameter = parameter;
    }

    /**
     * Checks {@code policy}, the value of {@code parameter} as AWS's message names it. An empty one takes the filter
     * away.
     */
    static void require(String policy, String parameter, ObjectMapper mapper) {
        if (policy == null || policy.isBlank()) {
            return;
        }
        try (JsonParser parser = JSON.createParser(policy)) {
            Jackson2Values.readFirst(parser);
        } catch (IOException e) {
            throw refusal(parameter, "failed to parse JSON. " + e.getMessage());
        }
        JsonNode document = mapper.readTree(policy);
        try (JsonParser parser = QUOTING_JSON.createParser(document.toString())) {
            SnsFilterPolicyCheck check = new SnsFilterPolicyCheck(parser, parameter);
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw check.refusal("Filter is not an object");
            }
            check.checkFields(document);
        } catch (IOException e) {
            throw refusal(parameter, "failed to parse JSON. " + e.getMessage());
        }
    }

    private void checkFields(JsonNode policy) throws IOException {
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String field = parser.currentName();
            JsonNode value = policy.get(field);
            JsonToken token = parser.nextToken();
            if (token == JsonToken.START_OBJECT) {
                checkFields(value);
            } else if (token != JsonToken.START_ARRAY) {
                throw refusal("\"" + field + "\" must be an object or an array");
            } else if (SnsService.holdsOrClauses(field, value)) {
                checkClauses(value);
            } else {
                checkRules();
            }
        }
    }

    private void checkClauses(JsonNode clauses) throws IOException {
        for (JsonNode clause : clauses) {
            parser.nextToken();
            checkFields(clause);
        }
        parser.nextToken();
        if (clauses.size() < 2) {
            throw refusal("There must have at least 2 Objects in $or relationship.");
        }
    }

    private void checkRules() throws IOException {
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (token == JsonToken.START_OBJECT) {
                JsonStreamContext rules = parser.getParsingContext().getParent();
                if (parser.nextToken() == JsonToken.FIELD_NAME) {
                    checkMatchType(parser.currentName());
                }
                while (parser.getParsingContext() != rules) {
                    parser.nextToken();
                }
            } else {
                parser.skipChildren();
            }
        }
    }

    private void checkMatchType(String type) throws IOException {
        if (!SnsService.isMatchType(type)) {
            throw refusal("Unrecognized match type " + type);
        }
        JsonToken operand = parser.nextToken();
        if ("exists".equals(type) && !operand.isBoolean()) {
            throw refusal("exists match pattern must be either true or false.");
        }
        if ("anything-but".equals(type) && operand == JsonToken.START_OBJECT
                && parser.nextToken() == JsonToken.FIELD_NAME && !NEGATED_MATCH_TYPES.contains(parser.currentName())) {
            throw refusal("Unsupported anything-but pattern: " + parser.currentName());
        }
        if ("numeric".equals(type) && operand == JsonToken.START_ARRAY) {
            checkComparisons();
        }
    }

    /** AWS reads the operand before it looks at the operator, except for the upper bound of a range. */
    private void checkComparisons() throws IOException {
        boolean range = false;
        while (parser.nextToken() == JsonToken.VALUE_STRING) {
            String operator = parser.getText();
            if (range && !UPPER_BOUNDS.contains(operator)) {
                throw refusal("Bad numeric range operator: " + operator);
            }
            JsonToken operand = parser.nextToken();
            if (!NUMERIC_OPERATORS.contains(operator)) {
                throw refusal("Unrecognized numeric range operator: " + operator);
            }
            if (!operand.isNumeric()) {
                throw refusal("Value of " + ("=".equals(operator) ? "equals" : operator) + " must be numeric");
            }
            range = operator.startsWith(">");
        }
    }

    private AwsException refusal(String reason) {
        return refusal(parameter, reason + "\n at " + parser.currentLocation());
    }

    /** The reason names what the policy holds, which an XML answer may not be able to carry. */
    private static AwsException refusal(String parameter, String reason) {
        return new AwsException("InvalidParameter", "Invalid parameter: " + parameter + ": " + XmlBuilder.cleaned(reason), 400);
    }
}
