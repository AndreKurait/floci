package io.floci.aws.services.dsql;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The customer managed AWS KMS key a cluster is encrypted with. The principal who selects it for a cluster "must have
 * the permissions on the AWS KMS key that Aurora DSQL requires"
 * (<a href="https://docs.aws.amazon.com/aurora-dsql/latest/userguide/data-encryption.html">user guide</a>). Which of
 * them a create and an update ask for, and the encryption context each request carries, come from the generated table
 * ({@link IamAuthorizedActions#forwarded}).
 */
@ApplicationScoped
public class DsqlClusterKeys {

    private final CallerKeyRequests requests;

    @Inject
    public DsqlClusterKeys(CallerKeyRequests requests) {
        this.requests = requests;
    }

    /**
     * Has {@code caller} use the key {@code named} names, by its ID, its ARN or an alias, for the cluster
     * {@code clusterArn}.
     *
     * @param operation the request's operation, {@code CreateCluster} or {@code UpdateCluster}
     * @return the ARN of the key itself
     * @throws AwsException {@code AccessDeniedException} where the caller may not use the key, and
     *         {@code ValidationException} for one AWS KMS does not hold in the cluster's Region or cannot use, which
     *         with enforcement off a key that is not enabled is no longer, as AWS's answer for it is not known
     */
    String use(String operation, Caller caller, String named, String clusterArn) {
        try {
            return requests.requireKey("dsql:" + operation, caller, named, clusterArn);
        } catch (AwsException refusal) {
            throw switch (refusal.getErrorCode()) {
                case "AccessDeniedException" -> refusal;
                // Recorded by AWS's evaluation suite for a key's ARN on a create and an alias on an update.
                case "NotFoundException" -> new AwsException("ValidationException", "AWS KMS key " + named
                        + " not found. Verify the key ID or ARN and ensure the key exists in your AWS account and"
                        + " Region.", 400);
                default -> new AwsException("ValidationException", refusal.getMessage(), 400);
            };
        }
    }
}
