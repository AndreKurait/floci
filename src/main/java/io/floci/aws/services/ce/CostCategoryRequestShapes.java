package io.floci.aws.services.ce;

import io.floci.aws.core.common.RequestConstraintCheck;
import tools.jackson.databind.JsonNode;

/** Checks the requests of cost categories against the constraints {@code tools/aws/regen_ce_shapes.py} generates. */
final class CostCategoryRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/ce-request-shapes.json", "Cost Explorer request shapes",
            RequestConstraintCheck.standardMessages("ValidationException"));

    private CostCategoryRequestShapes() {
    }

    static void check(String operation, JsonNode request) {
        CHECK.check(operation, request);
    }
}
