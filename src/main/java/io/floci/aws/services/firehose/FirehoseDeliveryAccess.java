package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3ResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * What Firehose's own writes need under IAM enforcement. A delivery stream writes to its S3 destination as the
 * destination's role, as on AWS: Firehose assumes the role, so its trust policy has to allow
 * {@code firehose.amazonaws.com} for this stream, with {@code aws:SourceArn} the stream, {@code aws:SourceAccount}
 * its account and {@code sts:ExternalId} the account, as the trust policy in the Firehose developer guide's
 * "Grant Firehose access to an Amazon S3 destination" conditions it; and the role's policies, its permissions boundary,
 * the account's service control policies and the bucket's policy have to allow {@code s3:PutObject} on the object.
 * floci-duck, which converts a batch in Floci's staging bucket, gets a session that reaches only that batch's staging
 * objects. With IAM enforcement off nothing is checked.
 */
@ApplicationScoped
public class FirehoseDeliveryAccess {

    static final String SERVICE = "firehose";
    /** How long the session floci-duck converts one batch with lives at most. */
    static final Duration STAGING_SESSION_LIFETIME = Duration.ofMinutes(15);

    private final ServiceRoleCallAuthorizer roles;
    private final IamEnforcementFilter enforcement;

    @Inject
    public FirehoseDeliveryAccess(ServiceRoleCallAuthorizer roles, IamEnforcementFilter enforcement) {
        this.roles = roles;
        this.enforcement = enforcement;
    }

    /** Whether IAM enforcement is on, so Firehose's writes are its roles'. */
    public boolean enforces() {
        return enforcement.enforces();
    }

    /**
     * Refuses a write of {@code key} to {@code bucket} that {@code roleArn}, the role of the destination the write
     * serves, may not make for {@code stream}.
     *
     * @throws IllegalStateException naming the object and the role when it may not, so the batch stays buffered and is
     *                               retried, as Firehose retries a delivery S3 refuses
     */
    public void requirePut(DeliveryStreamDescription stream, String roleArn, String bucket, String key) {
        if (!enforcement.enforces()) {
            return;
        }
        String account = stream.getAccountId();
        String objectArn = S3ResourceArns.object(AwsArnUtils.parse(stream.getDeliveryStreamARN()).partition(),
                bucket, key);
        Decision decision = roles.authorizeWithResourceKeys(SERVICE, roleArn == null ? "" : roleArn, "s3:PutObject",
                objectArn, stream.getDeliveryStreamARN(), account, Map.of("sts:ExternalId", List.of(account)));
        if (decision != Decision.ALLOW) {
            throw new IllegalStateException("Firehose cannot write s3://" + bucket + "/" + key + ": the role "
                    + roleArn + " does not let " + ServicePrincipals.of(SERVICE) + " perform s3:PutObject on "
                    + objectArn);
        }
    }

    /**
     * The session floci-duck converts one batch of {@code stream} with, reading {@code readKey} and writing
     * {@code writeKey} of {@code stagingBucket} and nothing else; null with IAM enforcement off, when floci-duck signs as
     * the account as before. The caller ends it ({@link #endStagingSession}).
     */
    public IamService.ForwardAccessCredentials stagingSession(DeliveryStreamDescription stream, String stagingBucket,
                                                              String readKey, String writeKey) {
        if (!enforcement.enforces()) {
            return null;
        }
        String account = stream.getAccountId();
        return enforcement.forwardAccessSession(account, account, ServicePrincipals.of(SERVICE),
                List.of(stagingBucket + "/" + readKey), List.of(stagingBucket + "/" + writeKey),
                STAGING_SESSION_LIFETIME);
    }

    /** Ends a session {@link #stagingSession} minted for {@code stream}. */
    public void endStagingSession(DeliveryStreamDescription stream, IamService.ForwardAccessCredentials session) {
        if (session != null) {
            enforcement.endForwardAccessSession(stream.getAccountId(), session.accessKeyId());
        }
    }
}
