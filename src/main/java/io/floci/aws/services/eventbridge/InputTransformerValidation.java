package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.Target;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What is JSON to an input transformer, and what PutTargets refuses in one. */
final class InputTransformerValidation {

    static final String RESERVED_VARIABLES = "aws.events.";
    private static final Set<String> RESERVED = Set.of(RESERVED_VARIABLES + "rule-arn",
            RESERVED_VARIABLES + "rule-name", RESERVED_VARIABLES + "event.ingestion-time",
            RESERVED_VARIABLES + "event", RESERVED_VARIABLES + "event.json");
    private static final Pattern VARIABLE = Pattern.compile("<([A-Za-z0-9._-]+)>");
    private static final Pattern UNSUPPORTED_BRACKET = Pattern.compile("\\[(?!(?:\\d+|\\*)])");

    // AWS's refusal quotes the text, which Jackson gives only when asked
    private static final ObjectReader READER = new ObjectMapper().reader()
            .with(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION);

    private InputTransformerValidation() {}

    static void validate(Target target) {
        InputTransformer transformer = target.getInputTransformer();
        if (transformer == null || transformer.getInputTemplate() == null) {
            return;
        }
        for (String path : transformer.getInputPathsMap().values()) {
            if (!path.startsWith("$") || UNSUPPORTED_BRACKET.matcher(path).find()) {
                throw invalid("InputPath for target " + target.getId() + " is invalid.");
            }
        }
        Matcher variables = VARIABLE.matcher(transformer.getInputTemplate());
        while (variables.find()) {
            String name = variables.group(1);
            if (!transformer.getInputPathsMap().containsKey(name) && !RESERVED.contains(name)) {
                throw invalid("InputTemplate for target " + target.getId() + " contains invalid placeholder "
                        + name + ".");
            }
        }
        // EventBridge reads the template with every variable as null
        try {
            requireJson(variables.replaceAll("null"));
        } catch (JacksonException e) {
            throw invalid("Invalid InputTemplate for target " + target.getId() + " : " + e.getLocation() + ".");
        }
    }

    /** {@code text} may be several JSON values: a text template of several lines is one string for each line. */
    static void requireJson(String text) throws JacksonException {
        try (JsonParser parser = READER.createParser(text)) {
            while (parser.nextToken() != null) {
                // a value that is not JSON fails here
            }
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
