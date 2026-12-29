package io.floci.aws.services.s3vectors;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;

/**
 * The encryption configuration a request creating a vector bucket or index gives is checked before it is kept, and the
 * key it names must be one AWS KMS can use, for its vectors too.
 */
@QuarkusTest
class S3VectorsEncryptionConfigurationIntegrationTest {

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String REQUEST_ID = " \\(kms_request_id=[0-9a-f-]{36}\\)";
    private static final String KEY_ARN_PATTERN = "(arn:aws[-a-z0-9]*:kms:[-a-z0-9]*:[0-9]{12}:key/.+)";

    private static ValidatableResponse post(String operation, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post("/" + operation).then();
    }

    /** Gives {@code test} a client of AWS KMS for the account the requests are made in. */
    private static void withKms(Consumer<KmsClient> test) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1)) {
            test.accept(kms);
        }
    }

    private static Map<String, Object> index(String bucket, String name, Map<String, Object> more) {
        Map<String, Object> index = new HashMap<>(Map.of("vectorBucketName", bucket, "indexName", name,
                "dataType", "float32", "dimension", 2, "distanceMetric", "euclidean"));
        index.putAll(more);
        return index;
    }

    private static void refused(ValidatableResponse response, String path, String violation) {
        response.statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected. " + violation))
                .body("fieldList", hasSize(1))
                .body("fieldList[0].path", equalTo(path))
                .body("fieldList[0].message", equalTo(violation));
    }

    @Test
    void aKeyGivenOtherThanByTheArnOfAKeyIsRefusedAndNoBucketIsMade() {
        String bucket = "enc-" + UUID.randomUUID();
        String path = "/encryptionConfiguration/kmsKeyArn";
        String pattern = "Value at '" + path + "' failed to satisfy constraint: Member must satisfy regular "
                + "expression pattern: " + KEY_ARN_PATTERN;
        for (String key : new String[] {"1234abcd-12ab-34cd-56ef-1234567890ab", "alias/mine",
                "arn:aws:kms:us-east-1:123456789012:alias/mine"}) {
            refused(post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                    "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", key))), path, pattern);
        }
        refused(post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                        "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", ""))), path,
                "Value with length 0 at '" + path + "' failed to satisfy constraint: Member must have length "
                        + "between 1 and 2048, inclusive");
        refused(post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                        "encryptionConfiguration", Map.of("sseType", "AES128"))), "/encryptionConfiguration/sseType",
                "Value at '/encryptionConfiguration/sseType' failed to satisfy constraint: Member must satisfy enum "
                        + "value set: [AES256, aws:kms]");
        post("CreateVectorBucket", Map.of("vectorBucketName", bucket, "encryptionConfiguration", "aws:kms"))
                .statusCode(400)
                .body("__type", equalTo("SerializationException"));

        post("GetVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(404);
    }

    @Test
    void aBucketKeyGoesWithKmsEncryptionAndOnlyWithIt() {
        String bucket = "enc-" + UUID.randomUUID();
        for (Map<String, Object> encryption : List.<Map<String, Object>>of(
                Map.of("sseType", "AES256", "kmsKeyArn", KEY_ARN), Map.of("kmsKeyArn", KEY_ARN),
                Map.of("sseType", "aws:kms"))) {
            post("CreateVectorBucket", Map.of("vectorBucketName", bucket, "encryptionConfiguration", encryption))
                    .statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        }
        post("GetVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(404);

        withKms(kms -> {
            String key = kms.createKey().keyMetadata().arn();
            post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                    "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", key))).statusCode(200);
            try {
                post("GetVectorBucket", Map.of("vectorBucketName", bucket))
                        .statusCode(200)
                        .body("vectorBucket.encryptionConfiguration.kmsKeyArn", equalTo(key));
            } finally {
                post("DeleteVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
            }
        });
    }

    // Catches: a vector bucket or an index stored under a key AWS KMS does not hold.
    @Test
    void aKeyKmsDoesNotHoldIsRefusedAtACreate() {
        String bucket = "enc-" + UUID.randomUUID();
        Map<String, Object> encryption = Map.of("sseType", "aws:kms", "kmsKeyArn", KEY_ARN);
        post("CreateVectorBucket", Map.of("vectorBucketName", bucket, "encryptionConfiguration", encryption))
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        post("GetVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(404);

        post("CreateVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
        post("CreateIndex", index(bucket, "idx", Map.of("encryptionConfiguration", encryption)))
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        post("GetIndex", Map.of("vectorBucketName", bucket, "indexName", "idx")).statusCode(404);
        post("DeleteVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
    }

    // As AWS answered the case of its evaluation suite on a disabled key (behavioral/kms__s3vectors), but for the
    // operations on vectors, which that does not send while the key is disabled.
    @Test
    void aDisabledKeyRefusesNewBucketsAndIndexesAndEveryOperationOnVectorsUntilItIsEnabled() {
        String bucket = "enc-" + UUID.randomUUID();
        withKms(kms -> {
            String key = kms.createKey().keyMetadata().arn();
            Map<String, Object> named = Map.of("encryptionConfiguration", Map.of("sseType", "aws:kms",
                    "kmsKeyArn", key));
            Map<String, Object> vectors = Map.of("vectorBucketName", bucket, "indexName", "idx", "vectors",
                    List.of(Map.of("key", "east", "data", Map.of("float32", List.of(1f, 0f)))));
            Map<String, Object> keys = Map.of("vectorBucketName", bucket, "indexName", "idx", "keys", List.of("east"));
            Map<String, Object> bucketOnly = Map.of("vectorBucketName", bucket);
            Map<String, Object> bucketNamed = new HashMap<>(bucketOnly);
            bucketNamed.putAll(named);
            post("CreateVectorBucket", bucketNamed).statusCode(200);
            post("CreateIndex", index(bucket, "idx", Map.of())).statusCode(200);
            post("PutVectors", vectors).statusCode(200);

            kms.disableKey(disable -> disable.keyId(key));
            String disabled = key + " is disabled\\." + REQUEST_ID;
            post("CreateIndex", index(bucket, "inherited", Map.of())).statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", matchesPattern("Insufficient access to perform asynchronous indexing\\. Ensure "
                            + "that the key used to encrypt the index still exists, is active, and has a resource "
                            + "policy granting access to the S3 service principal "
                            + "'indexing\\.s3vectors\\.amazonaws\\.com'\\." + REQUEST_ID));
            post("CreateIndex", index(bucket, "explicit", named)).statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", matchesPattern(disabled));
            bucketNamed.put("vectorBucketName", bucket + "-2");
            post("CreateVectorBucket", bucketNamed).statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", matchesPattern(disabled));
            post("GetVectorBucket", Map.of("vectorBucketName", bucket + "-2")).statusCode(404);
            post("ListIndexes", bucketOnly).statusCode(200).body("indexes.indexName", equalTo(List.of("idx")));
            for (String operation : List.of("GetVectors", "DeleteVectors")) {
                post(operation, keys).statusCode(400)
                        .body("__type", equalTo("KmsDisabledException"))
                        .body("message", startsWith(key + " is disabled."));
            }
            post("PutVectors", vectors).statusCode(400).body("__type", equalTo("KmsDisabledException"));

            kms.enableKey(enable -> enable.keyId(key));
            post("CreateIndex", index(bucket, "inherited", Map.of())).statusCode(200);
            post("GetIndex", Map.of("vectorBucketName", bucket, "indexName", "inherited")).statusCode(200)
                    .body("index.encryptionConfiguration.kmsKeyArn", equalTo(key));
            post("GetVectors", keys).statusCode(200).body("vectors.key", equalTo(List.of("east")));
            for (String name : List.of("idx", "inherited")) {
                post("DeleteIndex", Map.of("vectorBucketName", bucket, "indexName", name)).statusCode(200);
            }
            post("DeleteVectorBucket", bucketOnly).statusCode(200);
        });
    }

    @Test
    void anIndexKeyIsCheckedBeforeItsBucketIsLookedFor() {
        String bucket = "enc-" + UUID.randomUUID();
        String path = "/encryptionConfiguration/kmsKeyArn";
        Map<String, Object> index = Map.of("vectorBucketName", bucket, "indexName", "idx", "dataType", "float32",
                "dimension", 2, "distanceMetric", "cosine",
                "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", "alias/mine"));
        // No bucket of that name exists, so the 400 shows the key is checked first, as the model's check is.
        refused(post("CreateIndex", index), path, "Value at '" + path + "' failed to satisfy constraint: Member "
                + "must satisfy regular expression pattern: " + KEY_ARN_PATTERN);
        post("CreateIndex", Map.of("vectorBucketName", bucket, "indexName", "idx", "dataType", "float32",
                "dimension", 2, "distanceMetric", "cosine",
                "encryptionConfiguration", Map.of("sseType", "AES256", "kmsKeyArn", KEY_ARN)))
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));

        post("CreateVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
        try {
            // As AWS answered its evaluation suite's case on an index's aws:kms without a key (behavioral/s3vectors).
            post("CreateIndex", index(bucket, "keyless", Map.of("encryptionConfiguration",
                    Map.of("sseType", "aws:kms")))).statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("kmsKeyArn must be specified when sseType is set to aws:kms"));
            post("GetIndex", Map.of("vectorBucketName", bucket, "indexName", "keyless")).statusCode(404);
            withKms(kms -> {
                String key = kms.createKey().keyMetadata().arn();
                post("CreateIndex", index(bucket, "idx", Map.of("encryptionConfiguration",
                        Map.of("sseType", "aws:kms", "kmsKeyArn", key)))).statusCode(200);
                post("GetIndex", Map.of("vectorBucketName", bucket, "indexName", "idx"))
                        .statusCode(200)
                        .body("index.encryptionConfiguration.kmsKeyArn", equalTo(key));
                post("DeleteIndex", Map.of("vectorBucketName", bucket, "indexName", "idx")).statusCode(200);
            });
        } finally {
            post("DeleteVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
        }
    }
}
