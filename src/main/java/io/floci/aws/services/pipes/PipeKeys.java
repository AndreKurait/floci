package io.floci.aws.services.pipes;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The customer managed AWS KMS key a pipe's data is encrypted with. The example key policy that "provides the required
 * permissions for a pipe" allows them to the pipe's execution role
 * (<a href="https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-pipes-cmkey.html">EventBridge User
 * Guide</a>), so with IAM enforcement on the role is asked for them, and not whoever creates or updates the pipe. Which
 * they are, and the encryption context, come from the generated table ({@link IamAuthorizedActions#roleKey}). Pipes
 * makes the requests with the credentials of the role, so they come through no other service.
 */
@ApplicationScoped
public class PipeKeys {

    private final CallerKeyRequests requests;
    private final PipesExecutionRole executionRole;

    @Inject
    public PipeKeys(CallerKeyRequests requests, PipesExecutionRole executionRole) {
        this.requests = requests;
        this.executionRole = executionRole;
    }

    /**
     * Checks that the pipe {@code pipeArn} can use the key {@code key} names, by its ID, its ARN or an alias, as the
     * role {@code roleArn}.
     *
     * @throws AwsException {@code ValidationException} for a key AWS KMS does not hold in the pipe's Region or cannot
     *         encrypt with, and where Pipes may not assume the role or the role may not use the key. With enforcement
     *         off a key that is not enabled is taken, as AWS's answer for it is not known
     */
    void requireUsable(String key, String roleArn, String pipeArn) {
        executionRole.assumeRefusal(roleArn, pipeArn).ifPresent(reason -> {
            throw refused(reason);
        });
        try {
            requests.requireKey(IamAuthorizedActions.roleKey("pipes:" + PipesResourceType.PIPE.stem()),
                    Caller.directRole(roleArn), key, pipeArn);
        } catch (AwsException refusal) {
            // Recorded by AWS's evaluation suite for the ARN of a key that is not there.
            throw refused("NotFoundException".equals(refusal.getErrorCode())
                    ? "The provided KMS Key does not exist." : refusal.getMessage());
        }
    }

    private static AwsException refused(String reason) {
        return new AwsException("ValidationException", reason, 400);
    }
}
