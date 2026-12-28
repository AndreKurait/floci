package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.appconfig.model.Validator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads the Validators of a configuration profile and runs the inline ones. */
final class AppConfigValidators {
    private static final int MAX_VALIDATORS = 2;
    private static final int MAX_CONTENT_LENGTH = 32768;

    private AppConfigValidators() {
    }

    /** The Validators of a request or of a template; null when it gives none. */
    static List<Validator> parse(Object value, String profileType) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> entries) || entries.size() > MAX_VALIDATORS) {
            throw invalid("Validators must be a list of at most " + MAX_VALIDATORS + " validators.");
        }
        List<Validator> validators = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> fields)
                    || !(fields.get("Type") instanceof String type)
                    || !(fields.get("Content") instanceof String content)
                    || content.length() > MAX_CONTENT_LENGTH) {
                throw invalid("Each validator requires a Type and string Content of at most "
                        + MAX_CONTENT_LENGTH + " characters.");
            }
            switch (type) {
                case Validator.JSON_SCHEMA -> {
                    if ("AWS.AppConfig.FeatureFlags".equals(profileType)) {
                        throw invalid("JSON_SCHEMA validators require a free form configuration profile.");
                    }
                }
                case Validator.LAMBDA -> {
                    // Preserve the declaration, but never report successful validation without invoking it.
                }
                default -> throw invalid("Validator Type must be JSON_SCHEMA or LAMBDA.");
            }
            validators.add(new Validator(type, content));
        }
        return validators.isEmpty() ? null : List.copyOf(validators);
    }

    static void validate(List<Validator> validators, byte[] content) {
        if (validators == null || validators.isEmpty()) {
            return;
        }
        if (validators.stream().anyMatch(validator -> !Validator.JSON_SCHEMA.equals(validator.type()))) {
            throw invalid("Lambda configuration validation is not currently supported.");
        }
        validators.forEach(validator -> JsonSchemaValidation.check(validator.content(), content));
    }

    private static AwsException invalid(String message) {
        return new AwsException("BadRequestException", message, 400);
    }
}
