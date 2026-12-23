package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * What an environment's customer managed key asks of the caller who creates it. The Amazon MWAA user guide: "To use a
 * customer managed key, the IAM principal must have permission to access AWS KMS resources using the key stored in your
 * account", and the four grants "Amazon MWAA creates" on it, which {@link MwaaKmsKey} makes. Which requests those are,
 * the members each carries and the Service Reference's key for the endpoint they come through come from the generated
 * table ({@link IamAuthorizedActions#forwarded}); only the key is the environment's to name.
 */
@ApplicationScoped
class MwaaEnvironmentKeys {

    /** The Service Reference's name of Amazon MWAA, the namespace of its actions in the generated table. */
    private static final String NAMESPACE = "airflow";

    /** The operation whose request names an environment's customer managed key: no other has the member. */
    private static final String CREATE_ENVIRONMENT = "CreateEnvironment";

    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    MwaaEnvironmentKeys(ForwardedRequestAuthorizer forwarded) {
        this.forwarded = forwarded;
    }

    /**
     * Checks the caller {@code authorization} names for each request {@code CreateEnvironment} has Amazon MWAA make to
     * AWS KMS for the key {@code kmsKey} names, in the order the table gives them. Nothing for a request naming no key,
     * and nothing with IAM enforcement off. No page names the error Amazon MWAA answers a caller its key refuses with,
     * so it is the {@code AccessDeniedException} that AWS KMS's own refusal carries, which the model does not list for
     * CreateEnvironment: unmeasured against AWS.
     *
     * @param kmsKey the {@code KmsKey} member as the request gives it, an ID or an ARN, read in the account and Region
     *               of the environment
     * @param environmentArn the environment the key is for, whose Region Amazon MWAA sends the requests from
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where the caller's policies or the
     *         key's refuse one of the requests, or IAM cannot tell the caller
     */
    void authorize(String kmsKey, String environmentArn, String authorization) {
        if (kmsKey == null) {
            return;
        }
        switch (forwarded.decide(Caller.signer(authorization), uses(), kmsKey, environmentArn)) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw new AwsException("AccessDeniedException", refused.message(), 403);
            // The key check that follows answers a key AWS KMS holds nothing under as the model gives it.
            case Decision.NoSuchKey missing -> { }
        }
    }

    /** What an environment's creation has Amazon MWAA ask of AWS KMS; a table giving it nothing would skip the key. */
    private static List<Forwarded> uses() {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(NAMESPACE + ":" + CREATE_ENVIRONMENT);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + CREATE_ENVIRONMENT
                    + " no request to AWS KMS");
        }
        return uses;
    }
}
