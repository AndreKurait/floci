package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsArnUtils;
import jakarta.ws.rs.container.ContainerRequestContext;


/** Which requests of the shared tag path name a scheduling policy, for the handler and for IAM. */
public final class BatchSchedulingPolicyTarget {

    private BatchSchedulingPolicyTarget() {}

    /** Includes malformed policy selectors so they cannot fall through to an older Batch resource. */
    public static boolean isPolicySelector(String value) {
        if (!AwsArnUtils.isArn(value)) {
            return false;
        }
        return AwsArnUtils.parse(value).resource().startsWith(BatchResourceType.SCHEDULING_POLICY.stem());
    }

    /** The same decoded path parameter injected into the matched shared tag controller. */
    public static String taggedArn(ContainerRequestContext request) {
        return request == null || request.getUriInfo() == null || request.getUriInfo().getPathParameters() == null
                ? null : request.getUriInfo().getPathParameters().getFirst("arn");
    }
}
