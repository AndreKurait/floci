package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.model.Target;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.ObjectReader;

import java.util.Objects;
import java.util.stream.Stream;

/** What PutTargets refuses in the input a target sets for what it gets. */
final class TargetInputs {

    // AWS's refusal quotes the text, which Jackson gives only when asked
    private static final ObjectReader READER = JacksonConfig.jsonMapper().reader()
            .with(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION);

    private TargetInputs() {}

    static void validate(Target target) {
        long inputs = Stream.of(target.getInput(), target.getInputPath(), target.getInputTransformer())
                .filter(Objects::nonNull).count();
        if (inputs > 1) {
            throw EventBridgeErrors.moreThanOneInput(target.getId());
        }
        if (target.getInput() != null) {
            try {
                requireJson(target.getInput());
            } catch (JacksonException e) {
                throw EventBridgeErrors.inputNotJson(target.getId(), e.getLocation());
            }
        }
    }

    /** {@code text} may be several JSON values. */
    private static void requireJson(String text) throws JacksonException {
        try (JsonParser parser = READER.createParser(text)) {
            while (parser.nextToken() != null) {
                // a value that is not JSON fails here
            }
        }
    }
}
