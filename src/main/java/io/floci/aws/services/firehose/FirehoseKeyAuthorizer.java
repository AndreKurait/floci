package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.DeliveryStreamEncryptionConfiguration;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * Checks the AWS KMS requests Amazon Data Firehose makes for a delivery stream encrypted with a customer managed key,
 * as its developer guide gives them
 * (<a href="https://docs.aws.amazon.com/firehose/latest/dev/encryption.html#sse-with-direct-put">Server-side
 * encryption with Direct PUT or other data sources</a>): {@code kms:CreateGrant} of who creates the stream or starts
 * its encryption, and {@code kms:GenerateDataKey} and {@code kms:Decrypt} of who puts records into it, both by the
 * caller's policies and the key's. Which requests an operation makes come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); {@link ForwardedRequestAuthorizer} decides them for the caller, the signer
 * of the request or the role another service puts the records as ({@link Caller}).
 *
 * <p>With IAM enforcement on, a key AWS KMS holds nothing under is refused. One it holds and cannot use refuses the
 * request with enforcement on or off. With enforcement off a key AWS KMS holds nothing under is not decided.
 */
@ApplicationScoped
public class FirehoseKeyAuthorizer {

    private static final Logger LOG = Logger.getLogger(FirehoseKeyAuthorizer.class);

    private static final String FIREHOSE = "firehose";
    private static final String UNUSABLE = "InvalidKMSResourceException";
    /** AWS's refusal of a grant on a key that does not allow it (recorded by its evaluation suite). */
    private static final String NO_GRANT = "AccessDenied by KMS while using the CMK. Check the key policy to ensure "
            + "that the KMS grant related apis are allowed. Try again after the key policy has the right permissions.";

    private final ForwardedRequestAuthorizer forwarded;
    private final FirehoseService streams;
    private final KmsService kms;

    @Inject
    public FirehoseKeyAuthorizer(ForwardedRequestAuthorizer forwarded, FirehoseService streams, KmsService kms) {
        this.forwarded = forwarded;
        this.streams = streams;
        this.kms = kms;
    }

    /**
     * Checks {@code caller} for {@code operation}, {@code CreateDeliveryStream} or
     * {@code StartDeliveryStreamEncryption}, which has Firehose create a grant on the key of {@code encryption} for the
     * stream {@code streamArn}. Nothing is asked for no encryption, or one with the key AWS owns.
     *
     * @throws AwsException {@code InvalidKMSResourceException} where the caller may not or AWS KMS cannot use the key
     */
    public void requireGrant(Caller caller, String operation, DeliveryStreamEncryptionConfiguration encryption,
                             String streamArn) {
        if (encryption == null || encryption.getKeyArn() == null) {
            return;
        }
        String key = encryption.getKeyArn();
        switch (forwarded.decide(caller, uses(operation), key, streamArn)) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw refusal(streamArn, key, refused.message(), NO_GRANT);
            case Decision.NoSuchKey missing -> {
                // AWS KMS tells no other account that it holds no such key.
                boolean own = AwsArnUtils.parse(key).accountId().equals(AwsArnUtils.parse(streamArn).accountId());
                throw refusal(streamArn, key, missing(key), own ? missing(key) : NO_GRANT);
            }
        }
        unusable(key, streamArn).ifPresent(refusal -> {
            throw refusal;
        });
    }

    /**
     * Checks {@code caller} for {@code operation}, {@code PutRecord} or {@code PutRecordBatch}, on the key the stream
     * {@code streamArn} is encrypted with. A value that is no stream's ARN, or a stream without such a key, is not
     * decided.
     *
     * @throws AwsException {@code InvalidKMSResourceException} where the caller may not or AWS KMS cannot use the key
     */
    public void requirePut(Caller caller, String operation, String streamArn) {
        refusal(caller, operation, streamArn).ifPresent(refusal -> {
            throw refusal;
        });
    }

    /**
     * Why the role {@code roleArn}, which a service puts records into the stream {@code streamArn} as, may not use the
     * stream's key for {@code operation}, as {@link #requirePut} refuses it; empty where it may or the stream has none.
     */
    public Optional<String> roleRefusal(String roleArn, String operation, String streamArn) {
        return refusal(Caller.role(roleArn), operation, streamArn).map(AwsException::getMessage);
    }

    private Optional<AwsException> refusal(Caller caller, String operation, String streamArn) {
        return streams.findStreamKey(streamArn).flatMap(key ->
                switch (forwarded.decide(caller, uses(operation), key, streamArn)) {
                    case Decision.Allowed allowed -> unusable(key, streamArn);
                    case Decision.Refused refused ->
                            Optional.of(refusal(streamArn, key, refused.message(), refused.message()));
                    case Decision.NoSuchKey missing ->
                            Optional.of(refusal(streamArn, key, missing(key), missing(key)));
                });
    }

    /** AWS KMS's refusal of a key it holds, one that is not enabled or no symmetric encryption key. */
    private Optional<AwsException> unusable(String key, String streamArn) {
        AwsArnUtils.Arn stream = AwsArnUtils.parse(streamArn);
        return kms.dataKeyRefusal(key, stream.accountId(), stream.region())
                .filter(refusal -> !"NotFoundException".equals(refusal.error().getErrorCode()))
                .map(refusal -> refusal(streamArn, key, refusal.error().getMessage(), refusal.error().getMessage()));
    }

    /** What {@code operation} asks of KMS; a table giving it nothing would leave it unchecked. */
    private static List<Forwarded> uses(String operation) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(FIREHOSE + ":" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }

    private static String missing(String key) {
        return "Key '" + key + "' does not exist";
    }

    private static AwsException refusal(String streamArn, String key, String reason, String message) {
        LOG.infov("The KMS key {0} cannot be used for {1}: {2}", key, streamArn, reason);
        return new AwsException(UNUSABLE, message, 400);
    }
}
