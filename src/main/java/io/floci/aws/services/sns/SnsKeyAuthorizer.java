package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Checks the AWS KMS requests SNS makes for a topic encrypted with a KMS key, as the Amazon SNS Developer Guide gives
 * them ("Key management"): a publisher needs {@code kms:GenerateDataKey*} and {@code kms:Decrypt} on the key, a service
 * that publishes to the topic for its own account (S3, EventBridge, CloudWatch alarms) the same actions in the key's
 * policy. Which requests an operation makes, what they carry and the service SNS makes them through come from the
 * generated table ({@link IamAuthorizedActions#forwarded}); {@link ForwardedRequestAuthorizer} decides them for the
 * caller.
 *
 * <p>The caller is the signer of the request, the role an integration calls as or the service that publishes for its
 * own account ({@link Caller}); the checks keep to the key's own policy and the caller's, as KMS does, so another
 * account's key needs both. With IAM enforcement on, a key KMS holds nothing under is refused: the caller is not
 * allowed it. A key KMS holds that is not enabled refuses a publish in KMS's words, with IAM enforcement on or off,
 * once the caller is allowed it. With enforcement off a key KMS holds nothing under, such as a name that no key answers
 * to, is not decided: the topic was given it when KMS did not hold it, and the request that would have used it still
 * works.
 *
 * <p>The guide says SNS reuses a data key for up to five minutes and does not say that a request answered from a data
 * key it holds skips the caller's permissions, so every publish is checked. A topic encrypted with the AWS managed key
 * {@code alias/aws/sns} is decided by that key's policy like any other, which lets the principals of its own account
 * use it through SNS.
 */
@ApplicationScoped
public class SnsKeyAuthorizer {

    private static final String PUBLISH = "Publish";
    private static final String ACCESS_DENIED = "KMSAccessDenied";
    private static final String NOT_FOUND = "KMSNotFound";
    private static final String DISABLED = "KMSDisabled";
    private static final String INVALID_STATE = "KMSInvalidState";

    private final ForwardedRequestAuthorizer forwarded;
    private final SnsService snsService;
    private final KmsService kmsService;

    @Inject
    public SnsKeyAuthorizer(ForwardedRequestAuthorizer forwarded, SnsService snsService, KmsService kmsService) {
        this.forwarded = forwarded;
        this.snsService = snsService;
        this.kmsService = kmsService;
    }

    /**
     * Checks {@code caller} for a publish to the topic {@code topicArn} names, which SNS encrypts with the topic's key.
     * A value that is no topic, or a topic with no key, is not decided.
     *
     * @throws AwsException {@code KMSAccessDenied} when the caller's policies or the key's refuse it,
     *         {@code KMSNotFound} when IAM enforcement is on and KMS holds no such key, {@code KMSDisabled} or
     *         {@code KMSInvalidState} when KMS holds the key and cannot use it
     */
    public void requireProducer(Caller caller, String topicArn) {
        refusal(caller, topicArn).ifPresent(refusal -> {
            throw refusal;
        });
    }

    /**
     * Why the role {@code roleArn}, which a service publishes to the topic {@code topicArn} names as, may not use the
     * topic's key, as {@link #requireProducer} refuses it; empty when the topic has no key or the role may.
     */
    public Optional<String> roleProducerRefusal(String roleArn, String topicArn) {
        return refusal(Caller.role(roleArn), topicArn).map(AwsException::getMessage);
    }

    /**
     * Why the service {@code service}, such as {@code s3}, may not publish to the topic {@code topicArn} names for
     * {@code sourceArn}, owned by {@code sourceAccount}: the key the topic is encrypted with, a customer managed key
     * or the AWS managed one, has a policy that does not allow the service principal the actions of a publish, or is
     * not enabled (disabled, pending deletion), as a publish refuses it, with IAM enforcement on or off. Empty when the
     * topic has no key to check or the service may.
     */
    public Optional<String> serviceRefusal(String service, String topicArn, String sourceArn, String sourceAccount) {
        return refusal(Caller.service(service, sourceArn, sourceAccount), topicArn).map(AwsException::getMessage);
    }

    /**
     * Why SNS may not replay the messages of the topic {@code topicArn} names that it archived under {@code key}: the
     * key's policy does not allow SNS the actions of a publish, which are those the guide's "Grant decrypt permissions
     * to Amazon SNS" gives it, or the key is not enabled. The AWS managed key of the topic's account is SNS's own,
     * whose policy nobody can change, and only has to be enabled.
     */
    public Optional<String> archiveRefusal(String topicArn, String key) {
        AwsArnUtils.Arn topic = AwsArnUtils.parse(topicArn);
        boolean ownKey = kmsService.findKeyArnOfAccount(key, topic.accountId(), topic.region())
                .filter(arn -> kmsService.isAwsManagedKeyOf(arn, "sns", topic.accountId())).isPresent();
        Optional<AwsException> refusal = ownKey ? usableRefusal(key, topicArn)
                : refusal(Caller.service("sns", topicArn, topic.accountId()), key, topicArn);
        return refusal.map(AwsException::getMessage);
    }

    private Optional<AwsException> refusal(Caller caller, String topicArn) {
        return keyOf(topicArn).flatMap(key -> refusal(caller, key, topicArn));
    }

    private Optional<AwsException> refusal(Caller caller, String key, String topicArn) {
        Optional<AwsException> refusal = allowedRefusal(caller, key, topicArn);
        return refusal.isPresent() ? refusal : usableRefusal(key, topicArn);
    }

    /** The key the topic is encrypted with, as it was set; empty for a value that is no topic's ARN. */
    private Optional<String> keyOf(String topicArn) {
        return AwsArnUtils.isArnFor(topicArn, "sns") ? snsService.findTopicKey(topicArn) : Optional.empty();
    }

    /** Why the key's policy, or the caller's, does not allow what a publish asks of KMS on the topic's key. */
    private Optional<AwsException> allowedRefusal(Caller caller, String key, String topicArn) {
        return switch (forwarded.decide(caller, uses(), key, topicArn)) {
            case Decision.Allowed allowed -> Optional.empty();
            case Decision.Refused refused -> Optional.of(new AwsException(ACCESS_DENIED, refused.message(), 400));
            case Decision.NoSuchKey missing -> Optional.of(new AwsException(NOT_FOUND,
                    "Key '" + missing.name() + "' does not exist", 400));
        };
    }

    /**
     * Refuses a key KMS holds that it cannot generate a data key with, as KMS answers it: SNS names a key that is not
     * enabled {@code KMSDisabled} and one in any other state, such as one pending deletion, {@code KMSInvalidState}.
     */
    private Optional<AwsException> usableRefusal(String key, String topicArn) {
        AwsArnUtils.Arn topic = AwsArnUtils.parse(topicArn);
        return kmsService.dataKeyRefusal(key, topic.accountId(), topic.region())
                .filter(refusal -> refusal.keyState() != null)
                .map(refusal -> new AwsException("DisabledException".equals(refusal.error().getErrorCode())
                        ? DISABLED : INVALID_STATE, refusal.error().getMessage(), 400));
    }

    /** What a publish asks of KMS; a table giving it nothing would leave it unchecked. */
    private static List<IamAuthorizedActions.Forwarded> uses() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("sns:" + PUBLISH);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + PUBLISH);
        }
        return uses;
    }
}
