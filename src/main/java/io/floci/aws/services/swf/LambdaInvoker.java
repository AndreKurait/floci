package io.floci.aws.services.swf;

import java.util.Optional;

/**
 * The slice of Lambda invocation SWF needs, so {@link SwfService} depends on a two-method
 * seam rather than on {@code LambdaService} itself.
 *
 * <p>This keeps the service unit-testable without a Docker daemon or the Lambda container
 * stack: {@code SwfServiceTest} supplies a stub, while at runtime {@link SwfLambdaInvoker}
 * delegates to the real Lambda service and its containers.
 */
interface LambdaInvoker {

    /**
     * Why SWF may not assume {@code role}, the {@code lambdaRole} of an execution in the domain
     * {@code domainArn}, or empty when it may.
     */
    Optional<String> roleRefusal(String role, String domainArn);

    /**
     * Invokes {@code functionName} synchronously, in the account and Region of the domain
     * {@code domainArn} and as {@code role}, and returns its response.
     *
     * @throws io.floci.aws.core.common.AwsException if the function cannot be
     *         resolved or invoked, or the role may not invoke it, so the caller can record the
     *         AWS error code as the LambdaFunctionFailed {@code reason}
     */
    LambdaInvocationResult invoke(String role, String domainArn, String functionName, byte[] payload);
}
