package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.SmithyValidationErrors;

import java.util.Arrays;
import java.util.List;

/** {@code CreateStack}'s {@code OnFailure}: what becomes of a stack whose creation fails. */
enum OnFailure {
    DO_NOTHING, ROLLBACK, DELETE;

    private static final List<String> VALUES = Arrays.stream(values()).map(Enum::name).toList();

    /** The action {@code value} names, ROLLBACK when the request has none. */
    static OnFailure from(String value) {
        if (value == null) {
            return ROLLBACK;
        }
        if (!VALUES.contains(value)) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notInEnum(value, "onFailure", VALUES));
        }
        return valueOf(value);
    }
}
