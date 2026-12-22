package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;

/**
 * Who an integration calls an AWS service as, for a check the service makes of its caller on a resource of its own,
 * such as Step Functions on a customer managed key: the role its credentials name, the signer of the request where they
 * pass the caller through, and otherwise API Gateway itself, as {@link ApiGatewayIntegrationAuthorizer} decides the
 * call.
 */
public record IntegrationCaller(Caller caller) {

    /**
     * @param credentials        the integration's credentials, with its stage variables resolved, or null or blank
     * @param verifiedCredential the credential an {@code AWS_IAM} method verified the signature of, or null
     * @param sourceArn          the execute-api ARN of the request
     * @param accountId          the account that owns the API
     */
    public static IntegrationCaller of(String credentials, String verifiedCredential, String sourceArn,
                                       String accountId) {
        boolean passesThrough = ApiGatewayIntegrationAuthorizer.passesCallerThrough(credentials);
        if (passesThrough && verifiedCredential != null) {
            return new IntegrationCaller(Caller.signer(
                    AccountResolver.SIGV4_SCHEME + " Credential=" + verifiedCredential));
        }
        return new IntegrationCaller(credentials == null || credentials.isBlank() || passesThrough
                ? Caller.service(ApiGatewayIntegrationAuthorizer.SERVICE, sourceArn, accountId)
                : Caller.role(credentials));
    }

    /** The role the integration's credentials name, or null. */
    public String roleArn() {
        return caller instanceof Caller.Role role ? role.roleArn() : null;
    }

    /**
     * The credential the request was signed with, in the form
     * {@link io.floci.aws.core.common.IamEnforcementFilter#requestAuthorization} gives one, where the credentials pass
     * the caller through, or null.
     */
    public String authorization() {
        return caller instanceof Caller.Signer signer ? signer.authorization() : null;
    }
}
