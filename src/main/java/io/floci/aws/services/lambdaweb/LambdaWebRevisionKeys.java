package io.floci.aws.services.lambdaweb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * The customer managed AWS KMS key a revision's code and environment variables are encrypted with
 * (<a href="https://docs.aws.amazon.com/lambda/latest/dg/web-functions-encryption.html">developer guide</a>). Lambda
 * validates it when the revision is created: whoever creates the revision needs the permissions the guide lists, and
 * the key's policy has to let Lambda itself decrypt for the environments it starts later: "Lambda also makes a dry-run
 * Decrypt call as lambda.amazonaws.com to confirm the service principal can use the key." Both come from the generated
 * table ({@link IamAuthorizedActions#forwarded}, {@link IamAuthorizedActions#grantedTo}). The guide doesn't give the
 * answer to a missing permission, so its code and text are Floci's choice.
 */
@ApplicationScoped
public class LambdaWebRevisionKeys {

    private static final Logger LOG = Logger.getLogger(LambdaWebRevisionKeys.class);
    private static final String LAMBDA = "lambda";

    private final CallerKeyRequests requests;
    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    public LambdaWebRevisionKeys(CallerKeyRequests requests, ForwardedRequestAuthorizer forwarded) {
        this.requests = requests;
        this.forwarded = forwarded;
    }

    /**
     * Has {@code caller} use {@code key} for the new revision {@code revisionArn}, and requires that Lambda can
     * decrypt with it for that revision.
     *
     * @param operation the request's operation, {@code CreateWebFunction} or {@code CreateWebFunctionRevision}
     * @throws AwsException an access denial where the caller or Lambda lacks a permission on the key, and
     *         {@code ValidationException} for a key AWS KMS does not hold or cannot encrypt with
     */
    void use(String operation, Caller caller, String key, String revisionArn) {
        try {
            requests.requireDataKey(LAMBDA + ":" + operation, caller, key, revisionArn);
        } catch (AwsException refusal) {
            throw "AccessDeniedException".equals(refusal.getErrorCode())
                    ? new LambdaWebAccessDeniedException(refusal.getMessage())
                    : new AwsException("ValidationException", refusal.getMessage(), 400);
        }
        Caller lambda = Caller.service(LAMBDA, revisionArn, AwsArnUtils.parse(revisionArn).accountId());
        if (forwarded.decide(lambda, launching(operation), key, revisionArn) instanceof Decision.Refused refused) {
            throw new LambdaWebAccessDeniedException(refused.message());
        }
    }

    /**
     * Whether {@code caller} sees what {@code key} encrypts of the revision {@code revisionArn}: "For
     * GetWebFunctionRevision, Lambda calls Decrypt with the caller's credentials", which AWS KMS refuses a caller
     * without the permission, and everyone where the key is gone or not enabled.
     */
    boolean decrypts(Caller caller, String key, String revisionArn) {
        try {
            requests.requireDataKey(LAMBDA + ":GetWebFunctionRevision", caller, key, revisionArn);
            return true;
        } catch (AwsException refusal) {
            LOG.debugv("The environment variables of {0} stay encrypted: {1}", revisionArn, refusal.getMessage());
            return false;
        }
    }

    /** What Lambda asks of AWS KMS as itself: of the creator's requests, those the guide's key policy allows it. */
    private static List<Forwarded> launching(String operation) {
        List<String> granted = IamAuthorizedActions.grantedTo(LAMBDA, "kms");
        List<Forwarded> uses = IamAuthorizedActions.forwarded(LAMBDA + ":" + operation).stream()
                .filter(use -> granted.contains(use.action())).toList();
        if (uses.size() != granted.size() || uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + LAMBDA + " the key actions " + granted
                    + ", which are not those of " + operation);
        }
        return uses;
    }
}
