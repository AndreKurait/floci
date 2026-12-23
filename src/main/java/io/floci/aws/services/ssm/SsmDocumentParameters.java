package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DeadlineCharSequence;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The rules a document sets for the value of one of its parameters: {@code allowedValues}, {@code allowedPattern}
 * and the {@code min}/{@code max} lengths. A caller who may run only one document is held to them, because the
 * document places the value in its commands.
 *
 * @see <a href="https://docs.aws.amazon.com/systems-manager/latest/userguide/documents-syntax-data-elements-parameters.html">
 *     Data elements and parameters</a>
 */
public final class SsmDocumentParameters {
    private static final long PATTERN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(1);

    private SsmDocumentParameters() {
    }

    /** Refuses with {@code InvalidParameters} what {@link #refusal} names. */
    public static void requireAllowed(String name, JsonNode definition, List<String> values) {
        refusal(name, definition, values).ifPresent(message -> {
            throw new AwsException("InvalidParameters", message, 400);
        });
    }

    /**
     * Why the definition does not allow the values, or empty. Every item of a {@code StringList} is held to the rules,
     * and a pattern has to match the whole value, so text around a match is refused too.
     */
    static Optional<String> refusal(String name, JsonNode definition, List<String> values) {
        JsonNode allowedValues = definition.path("allowedValues");
        if (!allowedValues.isMissingNode() && !allowedValues.isArray()) {
            throw invalidDocument("Parameter \"" + name + "\" has invalid allowedValues.");
        }
        String violated = "StringList".equalsIgnoreCase(JsonNodes.asText(definition.path("type")))
                ? violatedLength(definition, values.size(), "minItems", "maxItems") : null;
        for (String value : values) {
            if (allowedValues.isArray()
                    && allowedValues.valueStream().noneMatch(allowed -> value.equals(JsonNodes.asText(allowed)))) {
                return Optional.of("Parameter \"" + name + "\" has value \"" + value + "\" outside its allowedValues.");
            }
            violated = violated == null ? violatedLength(definition, value.length(), "minChars", "maxChars") : violated;
        }
        if (violated != null) {
            return Optional.of("Parameter \"" + name + "\" violates " + violated + ".");
        }
        String allowedPattern = JsonNodes.asText(definition.path("allowedPattern"));
        return firstUnmatched(name, allowedPattern, values).map(value -> "Parameter \"" + name + "\" has value \""
                + value + "\" not matching \"" + allowedPattern + "\".");
    }

    private static String violatedLength(JsonNode definition, int length, String min, String max) {
        if (length < JsonNodes.asInt(definition.path(min), 0)) {
            return min;
        }
        return length > JsonNodes.asInt(definition.path(max), Integer.MAX_VALUE) ? max : null;
    }

    private static Optional<String> firstUnmatched(String name, String allowedPattern, List<String> values) {
        if (allowedPattern.isEmpty()) {
            return Optional.empty();
        }
        try {
            Pattern pattern = Pattern.compile(allowedPattern);
            long deadline = System.nanoTime() + PATTERN_TIMEOUT_NANOS;
            return values.stream().filter(value -> !pattern.matcher(
                    new DeadlineCharSequence(value, deadline, "AllowedPattern timed out")).matches()).findFirst();
        } catch (PatternSyntaxException | IllegalStateException e) {
            throw invalidDocument("Parameter \"" + name + "\" has an invalid or overly complex allowedPattern.");
        }
    }

    private static AwsException invalidDocument(String message) {
        return new AwsException("InvalidDocument", message, 400);
    }
}
