package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.Target;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.core.common.SmithyValidationErrors.Violations.QUOTED;

/** What is JSON to a target's input, and what PutTargets refuses in an Input and an InputTransformer. */
final class InputTransformerValidation {

    static final String RESERVED_VARIABLES = "aws.events.";
    private static final Set<String> RESERVED = Set.of(RESERVED_VARIABLES + "rule-arn",
            RESERVED_VARIABLES + "rule-name", RESERVED_VARIABLES + "event.ingestion-time",
            RESERVED_VARIABLES + "event", RESERVED_VARIABLES + "event.json");
    private static final int MAX_PATHS = 100;
    private static final int MAX_LENGTH = 256;
    private static final int MAX_TEMPLATE_LENGTH = 8192;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9\\_\\-]+");
    private static final Pattern VARIABLE = Pattern.compile("<([A-Za-z0-9._-]+)>");
    private static final Pattern UNSUPPORTED_BRACKET = Pattern.compile("\\[(?!(?:\\d+|\\*)])");

    // AWS's refusal quotes the text, which Jackson gives only when asked
    private static final ObjectReader READER = new ObjectMapper().reader()
            .with(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION);

    private InputTransformerValidation() {}

    /** The sizes and names of the API model, checked over the whole request before anything else of a target. */
    static void requireModel(List<Target> targets) {
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            InputTransformer transformer = targets.get(i).getInputTransformer();
            if (transformer != null) {
                addViolations(violations, "targets." + (i + 1) + ".member.inputTransformer.", transformer);
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static void addViolations(List<String> violations, String member, InputTransformer transformer) {
        Map<String, String> paths = transformer.getInputPathsMap();
        String field = member + "inputPathsMap";
        if (paths.size() > MAX_PATHS) {
            violations.add(QUOTED.sizeOutOfRange(field, paths.toString(), paths.size(), 0, MAX_PATHS));
        }
        if (paths.keySet().stream().anyMatch(name -> name.length() > MAX_LENGTH || !NAME.matcher(name).matches())) {
            violations.add(QUOTED.mapKeys(field, paths.toString(),
                    SmithyValidationErrors.constraintSet(1, MAX_LENGTH, NAME.pattern(), null)));
        }
        if (paths.values().stream().anyMatch(path -> path.length() > MAX_LENGTH)) {
            violations.add(QUOTED.mapValues(field, paths.toString(),
                    List.of("Member must have length less than or equal to " + MAX_LENGTH,
                            "Member must have length greater than or equal to 0")));
        }
        String template = transformer.getInputTemplate();
        String violation = template == null ? QUOTED.notNull(member + "inputTemplate")
                : QUOTED.lengthOutOfRange(member + "inputTemplate", template, 1, MAX_TEMPLATE_LENGTH);
        if (violation != null) {
            violations.add(violation);
        }
    }

    static void validate(Target target) {
        if (target.getInput() != null) {
            try {
                requireJson(target.getInput());
            } catch (JacksonException e) {
                throw invalid("JSON syntax error in input for target " + target.getId() + ": " + e.getLocation());
            }
        }
        InputTransformer transformer = target.getInputTransformer();
        if (transformer == null) {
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
