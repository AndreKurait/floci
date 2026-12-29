package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.DeliveryStreamEncryptionConfiguration;
import io.floci.aws.services.kms.KmsResourceType;
import tools.jackson.databind.JsonNode;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The server-side encryption of a delivery stream, as {@code CreateDeliveryStream} and
 * {@code StartDeliveryStreamEncryption} take it in {@code DeliveryStreamEncryptionConfigurationInput}.
 */
public final class StreamEncryption {

    /** The request member, and the property of a stack's delivery stream. */
    public static final String INPUT = "DeliveryStreamEncryptionConfigurationInput";
    private static final String AWS_OWNED = "AWS_OWNED_CMK";
    private static final String CUSTOMER_MANAGED = "CUSTOMER_MANAGED_CMK";
    private static final String ENABLED = "ENABLED";
    /**
     * botocore's {@code AWSKMSKeyARNForSSE} shape: a KMS <em>key</em> ARN, not an alias and
     * not a bare key id. Accepting anything else would let DescribeDeliveryStream report an
     * encryption key that could never exist, where real AWS rejects the call outright.
     */
    private static final Pattern KEY_ARN_PATTERN = Pattern.compile(
            "arn:.*:kms:[a-zA-Z0-9\\-]+:\\d{12}:" // partition-literal[arn-regex]: accepts any partition id
                    + KmsResourceType.KEY.prefix() + "[a-zA-Z_0-9+=,.@\\-_/]+");
    private static final int KEY_ARN_MAX_LENGTH = 512;

    private StreamEncryption() {}

    /**
     * The encryption {@code input} asks for, once checked; empty where the request leaves the member out.
     *
     * @throws AwsException {@code InvalidArgumentException} for another key type, a customer managed key that is not
     *         named, or a name that is no key's ARN
     */
    public static Optional<DeliveryStreamEncryptionConfiguration> requested(JsonNode input) {
        if (input == null || input.isNull()) {
            return Optional.empty();
        }
        String keyType = JsonNodes.asText(input.path("KeyType"), "");
        String keyArn = JsonNodes.asText(input.path("KeyARN"), "");
        if (keyType.isBlank()) {
            throw invalid("KeyType is required.");
        }
        if (!AWS_OWNED.equals(keyType) && !CUSTOMER_MANAGED.equals(keyType)) {
            throw invalid("KeyType must be AWS_OWNED_CMK or CUSTOMER_MANAGED_CMK.");
        }
        boolean customerManaged = CUSTOMER_MANAGED.equals(keyType);
        if (customerManaged && keyArn.isBlank()) {
            throw invalid("KeyARN has to be specified when KeyType is CUSTOMER_MANAGED_CMK");
        }
        if (!keyArn.isBlank() && (keyArn.length() > KEY_ARN_MAX_LENGTH || !KEY_ARN_PATTERN.matcher(keyArn).matches())) {
            throw invalid("KeyARN is not a valid KMS key ARN: " + keyArn);
        }
        return Optional.of(new DeliveryStreamEncryptionConfiguration(keyType, customerManaged ? keyArn : null, ENABLED));
    }

    /** What StartDeliveryStreamEncryption turns on for a request that names no key: "The default setting is AWS_OWNED_CMK". */
    static DeliveryStreamEncryptionConfiguration byDefault() {
        return new DeliveryStreamEncryptionConfiguration(AWS_OWNED, null, ENABLED);
    }

    /** Whether the records {@code stream} takes are encrypted, as {@code PutRecord} answers it. */
    static boolean encrypts(DeliveryStreamDescription stream) {
        DeliveryStreamEncryptionConfiguration stored = stream.getDeliveryStreamEncryptionConfiguration();
        return stored != null && ENABLED.equals(stored.getStatus());
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidArgumentException", message, 400);
    }
}
