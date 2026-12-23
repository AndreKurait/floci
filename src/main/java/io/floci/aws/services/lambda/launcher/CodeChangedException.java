package io.floci.aws.services.lambda.launcher;

import io.floci.aws.services.lambda.model.LambdaFunction;

/** A deployment replaced a function's code while it was copied, so the copy is a part of it, or of two deployments. */
final class CodeChangedException extends RuntimeException {

    CodeChangedException(LambdaFunction fn, Throwable cause) {
        super("The code of function '" + fn.getFunctionName() + "' changed while it was copied; try again", cause);
    }
}
