package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Checks the AWS KMS requests Lambda makes for the filter criteria of an event source mapping that has a customer
 * managed key, as the caller of the operation: {@code kms:DescribeKey} and {@code kms:GenerateDataKey} to encrypt them
 * and {@code kms:Decrypt} to give them in plaintext (Lambda Developer Guide, "Encryption of filter criteria"). Which
 * requests an operation makes, and the encryption context they carry, come from the generated table
 * ({@link IamAuthorizedActions#forwarded}). With IAM enforcement off nobody is asked, and only a key KMS holds in a
 * state it does not use is refused.
 */
@ApplicationScoped
public class EventSourceMappingKeyAuthorizer {

    private static final String EVENT_SOURCE_ARN = "aws:lambda:EventSourceArn";
    private static final Set<String> ENCRYPT = Set.of("kms:DescribeKey", "kms:GenerateDataKey");
    private static final Set<String> DECRYPT = Set.of("kms:Decrypt");
    private static final String NOT_FOUND = "NotFoundException";

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kmsService;

    @Inject
    public EventSourceMappingKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kmsService) {
        this.forwarded = forwarded;
        this.kmsService = kmsService;
    }

    /**
     * What a mapping's filter criteria are encrypted with: the key, null for none of its own, and the function and
     * event source whose ARNs are the encryption context, the second null for a self-managed Kafka cluster.
     */
    record Encryption(String key, String functionArn, String eventSourceArn) {

        static Encryption of(EventSourceMapping mapping) {
            return new Encryption(mapping.getKmsKeyArn(), mapping.getFunctionArn(), mapping.getEventSourceArn());
        }
    }

    /**
     * What a response gives in place of the filter criteria: "The KMS exception that resulted from filter criteria
     * encryption or decryption", and its message.
     */
    public record FilterCriteriaError(String errorCode, String message) {
    }

    /**
     * The key a mapping records for {@code key}: the key an alias ARN names now, as the alias may point at another one
     * by the time the criteria are read, and {@code key} itself for one KMS holds nothing under.
     */
    String recordedKey(String key, String functionArn) {
        AwsArnUtils.Arn function = AwsArnUtils.parse(functionArn);
        return kmsService.findKeyArnOfAccount(key, function.accountId(), function.region()).orElse(key);
    }

    /**
     * Checks {@code caller} for {@code operation} encrypting the filter criteria as {@code encryption} says.
     *
     * @throws AwsException when the caller may not use the key, or KMS does not
     */
    void requireEncryptable(Caller caller, String operation, Encryption encryption) {
        require(caller, operation, ENCRYPT, encryption);
    }

    /**
     * Checks {@code caller} for {@code operation} encrypting the criteria {@code encryption} was used for in another
     * way or not at all, which takes them out of its key.
     *
     * @throws AwsException when the caller may not use the key, or KMS does not
     */
    void requireDecryptable(Caller caller, String operation, Encryption encryption) {
        require(caller, operation, DECRYPT, encryption);
    }

    /**
     * Why filter criteria encrypted as {@code encryption} says are not for {@code caller} in the response of
     * {@code operation}, empty when they are.
     */
    Optional<FilterCriteriaError> readRefusal(Caller caller, String operation, Encryption encryption) {
        return refusal(caller, operation, DECRYPT, encryption);
    }

    private void require(Caller caller, String operation, Set<String> actions, Encryption encryption) {
        refusal(caller, operation, actions, encryption).ifPresent(refusal -> {
            if ("AccessDeniedException".equals(refusal.errorCode())) {
                throw new AwsException(refusal.errorCode(), refusal.message(), 403);
            }
            throw new AwsException("InvalidParameterValueException",
                    "Lambda was unable to use the AWS KMS key for the filter criteria: " + refusal.message(), 400);
        });
    }

    private Optional<FilterCriteriaError> refusal(Caller caller, String operation, Set<String> actions,
                                                  Encryption encryption) {
        List<Forwarded> uses = uses(operation, actions);
        String source = encryption.eventSourceArn() == null ? "" : encryption.eventSourceArn();
        return switch (forwarded.decide(caller, uses, encryption.key(), encryption.functionArn(),
                Map.of(EVENT_SOURCE_ARN, source))) {
            case Decision.Allowed allowed -> keyRefusal(encryption);
            case Decision.Refused refused ->
                    Optional.of(new FilterCriteriaError("AccessDeniedException", refused.message()));
            case Decision.NoSuchKey missing ->
                    Optional.of(new FilterCriteriaError(NOT_FOUND, "Key '" + missing.name() + "' does not exist"));
        };
    }

    /**
     * What KMS refuses every caller with, for the key's state or kind. A key it holds nothing under is left to the
     * check above, so that a mapping can name a placeholder with IAM enforcement off, as a function can.
     */
    private Optional<FilterCriteriaError> keyRefusal(Encryption encryption) {
        AwsArnUtils.Arn function = AwsArnUtils.parse(encryption.functionArn());
        return kmsService.dataKeyRefusal(encryption.key(), function.accountId(), function.region())
                .map(KmsService.KeyRefusal::error)
                .filter(error -> !NOT_FOUND.equals(error.getErrorCode()))
                .map(error -> new FilterCriteriaError(error.getErrorCode(), error.getMessage()));
    }

    /** What {@code operation} asks of KMS among {@code actions}; a table giving it none would leave it unchecked. */
    private static List<Forwarded> uses(String operation, Set<String> actions) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded("lambda:" + operation).stream()
                .filter(use -> actions.contains(use.action()))
                .toList();
        if (uses.size() != actions.size()) {
            throw new IllegalStateException("The generated IAM table does not give " + operation + " " + actions);
        }
        return uses;
    }
}
