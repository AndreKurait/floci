package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The AWS KMS key that Cognito encrypts the codes of a user pool's custom sender triggers with
 * (<a href="https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-custom-sender-triggers.html">
 * developer guide</a>). "The IAM principal that creates or updates your user pool creates a one-time grant against the
 * KMS key that Amazon Cognito uses to encrypt the code. Grant this principal CreateGrant permissions for your KMS key."
 * What the request for the grant carries comes from the generated table
 * ({@link io.floci.aws.services.iam.IamAuthorizedActions#forwarded(String)}). Floci keeps no grant.
 */
@ApplicationScoped
public class CognitoCustomSenderKeys {

    private final CallerKeyRequests requests;
    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    public CognitoCustomSenderKeys(CallerKeyRequests requests, ForwardedRequestAuthorizer forwarded) {
        this.requests = requests;
        this.forwarded = forwarded;
    }

    /**
     * Has {@code caller} create the grant on {@code key} for the new user pool {@code poolArn}. Measured with a key that
     * is not there (eu-west-1, 2026-10-16): CreateUserPool fails with the grant. By AWS KMS's page on key states
     * CreateGrant fails for a disabled key and one pending deletion too.
     *
     * @throws AwsException {@code InvalidParameterException} with what AWS KMS answers
     */
    void create(Caller caller, String key, String poolArn) {
        grant("cognito-idp:CreateUserPool", caller, key, poolArn);
    }

    /**
     * Has {@code caller} create the grant on {@code key} for the user pool {@code poolArn} it updates, with IAM
     * enforcement on. No AWS source gives UpdateUserPool's answer to a key that cannot take the grant, so with it off
     * the key is taken.
     *
     * @throws AwsException {@code InvalidParameterException} with what AWS KMS answers
     */
    void update(Caller caller, String key, String poolArn) {
        if (forwarded.enforces()) {
            grant("cognito-idp:UpdateUserPool", caller, key, poolArn);
        }
    }

    private void grant(String operation, Caller caller, String key, String poolArn) {
        try {
            requests.requireDataKey(operation, caller, key, poolArn);
        } catch (AwsException refusal) {
            throw new AwsException("InvalidParameterException", "Encountered error when CreateGrant was attempted on"
                    + " the input KMS key - " + refusal.getMessage(), 400);
        }
    }
}
