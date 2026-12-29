package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;

/**
 * A request of a stack that its role or caller may not make ({@link CfnResourceAccess}), which so was not made. Its
 * message is the reason the stack gives the resource ({@link CfnHandlerRefusals#reported}).
 */
public final class CfnRequestRefusedException extends AwsException {

    /** As {@link CfnHandlerRefusals#reported} takes them. */
    public CfnRequestRefusedException(String resourceType, String operation, String refusal) {
        super("AccessDenied", CfnHandlerRefusals.reported(resourceType, operation, refusal), 403);
    }
}
