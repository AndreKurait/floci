package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsResourceType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * The customer managed AWS KMS key a user pool is encrypted at rest with
 * (<a href="https://docs.aws.amazon.com/cognito/latest/developerguide/data-protection.html">developer guide</a>).
 * "To use a customer managed key, your key must trust an Amazon Cognito service principal to perform encryption and
 * decryption operations on the key." The guide's example key policy allows whoever calls Amazon Cognito the same through
 * it, and AWS's create and update handlers of AWS::Cognito::UserPool need those permissions. Which they are, and the
 * encryption context they are used with, comes from the generated table
 * ({@link IamAuthorizedActions#atRestKey(String)}).
 */
@ApplicationScoped
public class CognitoAtRestKeys {

    private static final Logger LOG = Logger.getLogger(CognitoAtRestKeys.class);
    private static final String COGNITO = "cognito-idp";

    private final CallerKeyRequests requests;
    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    public CognitoAtRestKeys(CallerKeyRequests requests, ForwardedRequestAuthorizer forwarded) {
        this.requests = requests;
        this.forwarded = forwarded;
    }

    /**
     * Checks that the user pool {@code poolArn} can be encrypted with {@code key}, by Amazon Cognito and by
     * {@code caller}, whose {@code operation} names it. AWS's answers to an alias, to a key that is not in the user
     * pool's Region or not symmetric, and to one Amazon Cognito may not use are recorded. Its answer to a disabled key
     * or one pending deletion is not, so with IAM enforcement off, where nobody makes a request to AWS KMS, such a key is
     * taken.
     *
     * @param operation {@code CreateUserPool} or {@code UpdateUserPool}
     * @throws AwsException {@code InvalidParameterException}
     */
    void requireUsable(String operation, Caller caller, String key, String poolArn) {
        List<Forwarded> uses = IamAuthorizedActions.atRestKey(COGNITO + ":" + operation);
        AwsArnUtils.Arn named = AwsArnUtils.parse(key);
        AwsArnUtils.Arn pool = AwsArnUtils.parse(poolArn);
        if (named.resource().startsWith(KmsResourceType.ALIAS.prefix())) {
            throw invalid("KMS key " + key + " is an alias. Specify the ARN of the KMS key instead.");
        }
        if (!AwsArnUtils.isArnFor(key, "kms") || !pool.region().equals(named.region())) {
            throw missing(key);
        }
        Caller cognito = Caller.service(COGNITO, poolArn, pool.accountId());
        for (Forwarded use : uses) {
            if (forwarded.decide(cognito, List.of(use), key, poolArn) instanceof Decision.Refused refused) {
                LOG.infov("{0} of {1} is refused: {2}", operation, poolArn, refused.message());
                throw invalid("Cognito is not authorized to perform: " + use.action() + " on KMS Key " + key
                        + " because the resource does not exist in this Region, no resource-based policies allow access, "
                        + "or a resource-based policy explicitly denies access");
            }
        }
        try {
            requests.requireKey(uses, caller, key, poolArn);
        } catch (AwsException refusal) {
            throw switch (refusal.getErrorCode()) {
                case "NotFoundException" -> missing(key);
                case "InvalidKeyUsageException" ->
                        invalid("KMS Key " + key + " does not meet expected KeySpec:SYMMETRIC_DEFAULT.");
                default -> invalid(refusal.getMessage());
            };
        }
    }

    private static AwsException missing(String key) {
        return invalid("KMS Key " + key + " does not exist");
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
