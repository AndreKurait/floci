package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.athena.model.EncryptionConfiguration;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;

import java.util.List;
import java.util.Map;

/**
 * The encryption a query's results are written with. "When you encrypt query results, Athena encrypts all objects
 * written by the query. This includes the results of statements like INSERT INTO, UPDATE" (Athena user guide,
 * "Encrypt Athena query results stored in Amazon S3"). {@code CSE_KMS}, which encrypts before anything is sent to S3,
 * is kept but not done.
 */
final class AthenaResultEncryption {

    private static final String SSE_S3 = "SSE_S3";
    private static final String SSE_KMS = "SSE_KMS";
    private static final List<String> OPTIONS = List.of(SSE_S3, SSE_KMS, "CSE_KMS");
    /** The key S3 uses for a write that asks for SSE-KMS and names none. */
    private static final String S3_MANAGED_KEY = KmsResourceType.ALIAS.resource("aws/s3");

    private final IamConditionContextResolver conditions;
    private final S3Service s3;
    private final RegionResolver regions;

    AthenaResultEncryption(IamConditionContextResolver conditions, S3Service s3, RegionResolver regions) {
        this.conditions = conditions;
        this.s3 = s3;
        this.regions = regions;
    }

    /** A copy of {@code requested}, null for none, once its option is one of the API's. */
    static EncryptionConfiguration accepted(EncryptionConfiguration requested) {
        if (requested == null) {
            return null;
        }
        String option = requested.getEncryptionOption();
        if (option == null || !OPTIONS.contains(option)) {
            throw new AwsException("InvalidRequestException",
                    "EncryptionOption must be one of " + String.join(", ", OPTIONS) + ".", 400);
        }
        return new EncryptionConfiguration(option, requested.getKmsKey());
    }

    /** Whether what is written with {@code encryption} needs a KMS key. */
    static boolean usesKey(EncryptionConfiguration encryption) {
        return encryption != null && SSE_KMS.equals(encryption.getEncryptionOption());
    }

    /** What a result Floci writes itself asks S3 for. */
    static PutObjectOptions options(EncryptionConfiguration encryption) {
        PutObjectOptions options = new PutObjectOptions();
        String algorithm = algorithm(encryption);
        return algorithm == null ? options
                : options.withServerSideEncryption(algorithm).withSseKmsKeyId(key(encryption));
    }

    /**
     * What the query engine is told of {@code encryption}: it can ask S3 for a KMS key only, so what it writes with
     * {@code SSE_S3} has its bucket's encryption. Null for nothing.
     */
    static EncryptionConfiguration ofEngine(EncryptionConfiguration encryption) {
        if (!usesKey(encryption)) {
            return null;
        }
        String key = key(encryption);
        return new EncryptionConfiguration(SSE_KMS, key == null ? S3_MANAGED_KEY : key);
    }

    /** The setup that makes the engine send the key of {@code encryption}, one of {@link #ofEngine}, with each write. */
    static String engineSetup(EncryptionConfiguration encryption) {
        return encryption == null ? ""
                : "SET s3_kms_key_id = " + FlociDuckClient.literal(encryption.getKmsKey()) + ";\n";
    }

    /** The condition keys of a write to {@code bucket} with {@code encryption}, its key as the ARN S3 finds for it. */
    Map<String, List<String>> conditions(EncryptionConfiguration encryption, String bucket) {
        String algorithm = algorithm(encryption);
        return algorithm == null ? Map.of() : conditions.withFoundResourceArns("s3:PutObject",
                S3ObjectActions.encryptionConditions(algorithm, key(encryption)), regions.getAccountId(),
                s3.findBucketRegion(bucket).orElseGet(regions::getRegion));
    }

    private static String algorithm(EncryptionConfiguration encryption) {
        return switch (encryption == null ? "" : encryption.getEncryptionOption()) {
            case SSE_S3 -> "AES256";
            case SSE_KMS -> "aws:kms";
            default -> null;
        };
    }

    private static String key(EncryptionConfiguration encryption) {
        String key = usesKey(encryption) ? encryption.getKmsKey() : null;
        return key == null || key.isBlank() ? null : key;
    }
}
