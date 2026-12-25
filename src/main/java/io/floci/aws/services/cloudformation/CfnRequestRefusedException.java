package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;

/** A request of a stack that its role or caller may not make ({@link CfnResourceAccess}), which so was not made. */
public final class CfnRequestRefusedException extends AwsException {

    public CfnRequestRefusedException(String reason) {
        super("AccessDenied", reason, 403);
    }
}
