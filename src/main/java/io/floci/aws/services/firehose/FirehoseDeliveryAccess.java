package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.s3.S3ResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What Firehose's own writes need under IAM enforcement. A delivery stream writes to its S3 destination as the
 * destination's role, as on AWS: Firehose assumes the role, so its trust policy has to allow
 * {@code firehose.amazonaws.com} for this stream, with {@code aws:SourceArn} the stream, {@code aws:SourceAccount}
 * its account and {@code sts:ExternalId} the account, as the trust policy in the Firehose developer guide's
 * "Grant Firehose access to an Amazon S3 destination" conditions it; and the role's policies, its permissions boundary,
 * the account's service control policies and the bucket's policy have to allow {@code s3:PutObject} on the object.
 * floci-duck, which converts a batch in Floci's staging bucket, gets a session that reaches only that batch's staging
 * objects. A delivery stream that reads a Kinesis stream reads it as the source's role, which has to trust Firehose as
 * the destination's role does, be allowed the Kinesis actions the developer guide's source-role policy lists, and be
 * allowed to use the stream's KMS key when the stream is encrypted. With IAM enforcement off nothing but a key KMS
 * cannot use is checked.
 */
@ApplicationScoped
public class FirehoseDeliveryAccess {

    static final String SERVICE = "firehose";
    /**
     * The Kinesis actions a poll of a source stream performs: the ones of the Firehose developer guide's source-role
     * policy for a Kinesis data stream that Floci's poll calls, which does not list the stream's shards.
     */
    static final List<String> SOURCE_ACTIONS = List.of("kinesis:DescribeStream", "kinesis:GetShardIterator",
            "kinesis:GetRecords");
    /** How long the session floci-duck converts one batch with lives at most. */
    static final Duration STAGING_SESSION_LIFETIME = Duration.ofMinutes(15);

    private final ServiceRoleCallAuthorizer roles;
    private final IamEnforcementFilter enforcement;
    private final KinesisKeyAuthorizer streamKeys;

    @Inject
    public FirehoseDeliveryAccess(ServiceRoleCallAuthorizer roles, IamEnforcementFilter enforcement,
                                  KinesisKeyAuthorizer streamKeys) {
        this.roles = roles;
        this.enforcement = enforcement;
        this.streamKeys = Objects.requireNonNull(streamKeys);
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
     * Refuses a read of the Kinesis stream {@code streamArn} for {@code stream} that {@code roleArn}, the role of its
     * source, may not make: Firehose assumes the role, so its trust policy has to allow {@code firehose.amazonaws.com}
     * for this stream as it does for an S3 destination's role, and the role's policies, its permissions boundary, the
     * account's service control policies and, for another account's stream, the stream's resource policy have to allow
     * each of {@link #SOURCE_ACTIONS} on the stream. A delivery stream with no role is refused.
     *
     * @throws IllegalStateException naming the stream, the role and the action, so nothing is read and the next poll
     *                               tries again, as it does for a source stream that does not exist
     */
    public void requireSourceRead(DeliveryStreamDescription stream, String roleArn, String streamArn) {
        if (!enforcement.enforces()) {
            return;
        }
        String account = stream.getAccountId();
        for (String action : SOURCE_ACTIONS) {
            Decision decision = roles.authorizeWithResourceKeys(SERVICE, roleArn == null ? "" : roleArn, action,
                    streamArn, stream.getDeliveryStreamARN(), account, Map.of("sts:ExternalId", List.of(account)));
            if (decision != Decision.ALLOW) {
                throw new IllegalStateException("Firehose cannot read " + streamArn + ": the role " + roleArn
                        + " does not let " + ServicePrincipals.of(SERVICE) + " perform " + action + " on it");
            }
        }
    }

    /**
     * Refuses a read of the Kinesis stream {@code streamArn} that {@code roleArn}, the role of the delivery stream's
     * source, may not make: when the stream is encrypted the role has to be allowed {@code kms:Decrypt} on its key, as
     * the consumers of the stream are. A stream with no key, or a key the role may use, is not refused.
     *
     * @throws IllegalStateException naming the stream and the reason, so nothing is read and the next poll tries again,
     *                               as it does for a source stream that does not exist
     */
    public void requireSourceKey(String roleArn, String streamArn) {
        Optional<String> refusal = streamKeys.roleRefusal(roleArn, "GetRecords", streamArn);
        if (refusal.isPresent()) {
            throw new IllegalStateException("Firehose cannot read " + streamArn + " as the role " + roleArn + ": "
                    + refusal.get());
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
