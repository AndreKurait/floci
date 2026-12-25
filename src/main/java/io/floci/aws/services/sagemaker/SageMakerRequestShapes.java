package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Checks the requests of the operations {@code tools/aws/regen_sagemaker_shapes.py} vendors against the constraints
 * of SageMaker's model.
 */
final class SageMakerRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/sagemaker-request-shapes.json", "SageMaker request shapes",
            RequestConstraintCheck.standardMessages("ValidationException"));

    private SageMakerRequestShapes() {
    }

    static void check(String operation, JsonNode request) {
        if (!CHECK.canWord(operation)) {
            // A List call's times can't be quoted, so it is answered with the first constraint it breaks.
            CHECK.check(operation, request);
            return;
        }
        List<String> violations = CHECK.violations(operation, request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }
}
