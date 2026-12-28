package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Checks the AWS KMS requests Kinesis Data Streams makes for a stream encrypted with a KMS key, as the Amazon Kinesis
 * Data Streams Developer Guide gives them ("Permissions to use user-generated KMS keys"): a producer needs
 * {@code kms:GenerateDataKey} on the key and a consumer {@code kms:Decrypt}. Which requests an operation makes, what
 * they carry and the service Kinesis makes them through come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); {@link ForwardedRequestAuthorizer} decides them for the caller.
 *
 * <p>The caller is the signer of the request or the role an integration reads or writes the stream as
 * ({@link Caller}); the checks keep to the key's own policy and the caller's, as KMS does, so another account's key
 * needs both. With IAM enforcement on, a key KMS holds nothing under is refused: the caller is not allowed it. A key
 * KMS holds that is not enabled refuses the request in KMS's words, with IAM enforcement on or off, once the caller is
 * allowed it. With enforcement off a key KMS holds nothing under, such as a name that no key answers to, is not
 * decided: the stream was given it when KMS did not hold it, and the request that would have used it still works.
 *
 * <p>A stream encrypted with the AWS managed key {@code alias/aws/kinesis} is decided by that key's policy like any
 * other, which lets the principals of its own account use it through Kinesis without a grant of their own.
 */
@ApplicationScoped
public class KinesisKeyAuthorizer {

    private static final String ACCESS_DENIED = "KMSAccessDeniedException";
    private static final String NOT_FOUND = "KMSNotFoundException";
    private static final String DISABLED = "KMSDisabledException";
    private static final String INVALID_STATE = "KMSInvalidStateException";

    private final ForwardedRequestAuthorizer forwarded;
    private final KinesisService kinesisService;
    private final KmsService kmsService;

    @Inject
    public KinesisKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KinesisService kinesisService,
                                KmsService kmsService) {
        this.forwarded = forwarded;
        this.kinesisService = kinesisService;
        this.kmsService = kmsService;
    }

    /**
     * Checks {@code caller} for {@code operation} ({@code PutRecord}, {@code PutRecords}, {@code GetRecords} or
     * {@code SubscribeToShard}) on the stream {@code streamArn} names, which Kinesis encrypts with the stream's key. A
     * value that is no stream, or a stream with no key, is not decided.
     *
     * @throws AwsException {@code KMSAccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code KMSNotFoundException} when IAM enforcement is on and KMS holds no such key,
     *         {@code KMSDisabledException} or {@code KMSInvalidStateException} when KMS holds the key and cannot use it
     */
    public void require(Caller caller, String operation, String streamArn) {
        refusal(caller, operation, streamArn).ifPresent(refusal -> {
            throw refusal;
        });
    }

    /**
     * Why the role {@code roleArn}, which a service reads or writes the stream {@code streamArn} names as, may not use
     * the stream's key for {@code operation}, as {@link #require} refuses it; empty when the stream has no key or the
     * role may.
     */
    public Optional<String> roleRefusal(String roleArn, String operation, String streamArn) {
        return refusal(Caller.role(roleArn), operation, streamArn).map(AwsException::getMessage);
    }

    private Optional<AwsException> refusal(Caller caller, String operation, String streamArn) {
        return keyOf(streamArn).flatMap(key -> {
            Optional<AwsException> refusal = allowedRefusal(caller, operation, key, streamArn);
            return refusal.isPresent() ? refusal : usableRefusal(key, streamArn);
        });
    }

    /** The key the stream is encrypted with, as it was set; empty for a value that is no stream's ARN. */
    private Optional<String> keyOf(String streamArn) {
        return AwsArnUtils.isArnFor(streamArn, "kinesis") ? kinesisService.findStreamKey(streamArn) : Optional.empty();
    }

    /** Why the key's policy, or the caller's, does not allow what {@code operation} asks of KMS on the stream's key. */
    private Optional<AwsException> allowedRefusal(Caller caller, String operation, String key, String streamArn) {
        return switch (forwarded.decide(caller, uses(operation), key, streamArn)) {
            case Decision.Allowed allowed -> Optional.empty();
            case Decision.Refused refused -> Optional.of(new AwsException(ACCESS_DENIED, refused.message(), 400));
            case Decision.NoSuchKey missing -> Optional.of(new AwsException(NOT_FOUND,
                    "Key '" + keyArn(missing.name(), streamArn) + "' does not exist", 400));
        };
    }

    /** The key as KMS names one it does not hold: by its ARN, in the stream's account and Region for a bare key ID. */
    private static String keyArn(String name, String streamArn) {
        if (AwsArnUtils.isArn(name) || name.startsWith(KmsResourceType.ALIAS.prefix())) {
            return name;
        }
        AwsArnUtils.Arn stream = AwsArnUtils.parse(streamArn);
        return new AwsArnUtils.Arn(stream.partition(), "kms", stream.region(), stream.accountId(),
                KmsResourceType.KEY.prefix() + name).toString();
    }

    /**
     * Refuses a key KMS holds that it cannot use, as KMS answers it: Kinesis names a key that is not enabled
     * {@code KMSDisabledException} and one in any other state, such as one pending deletion,
     * {@code KMSInvalidStateException}.
     */
    private Optional<AwsException> usableRefusal(String key, String streamArn) {
        AwsArnUtils.Arn stream = AwsArnUtils.parse(streamArn);
        return kmsService.dataKeyRefusal(key, stream.accountId(), stream.region())
                .filter(refusal -> refusal.keyState() != null)
                .map(refusal -> new AwsException("DisabledException".equals(refusal.error().getErrorCode())
                        ? DISABLED : INVALID_STATE, refusal.error().getMessage(), 400));
    }

    /** What the operation asks of KMS; a table giving it nothing would leave it unchecked. */
    private static List<IamAuthorizedActions.Forwarded> uses(String operation) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("kinesis:" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }
}
