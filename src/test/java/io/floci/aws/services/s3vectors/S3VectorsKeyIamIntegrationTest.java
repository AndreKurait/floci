package io.floci.aws.services.s3vectors;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.EncryptionConfiguration;
import software.amazon.awssdk.services.s3vectors.model.IndexSummary;
import software.amazon.awssdk.services.s3vectors.model.ListOutputVector;
import software.amazon.awssdk.services.s3vectors.model.PutInputVector;
import software.amazon.awssdk.services.s3vectors.model.VectorBucketSummary;
import software.amazon.awssdk.services.s3vectors.model.VectorData;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A vector bucket or index encrypted with a customer managed key needs the AWS KMS permissions the S3 user guide lists
 * (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-data-encryption.html): the caller's to create it
 * and to read or write its vectors, and in the key's policy the one of the service principal that maintains an index.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3VectorsKeyIamIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String REQUEST_ID = " \\(kms_request_id=[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\)";
    private static final String NOT_INDEXABLE = "Insufficient access to perform asynchronous indexing. ";

    /** The operations the guide requires kms:Decrypt for, on the index {@code vectors/index} holding {@code east}. */
    enum OnVectors {
        PUT {
            @Override
            void send(S3VectorsClient vectors) {
                vectors.putVectors(request -> request.vectorBucketName("vectors").indexName("index")
                        .vectors(vector("north", 0f, 1f)));
            }
        },
        GET {
            @Override
            void send(S3VectorsClient vectors) {
                vectors.getVectors(request -> request.vectorBucketName("vectors").indexName("index").keys("east"));
            }
        },
        QUERY {
            @Override
            void send(S3VectorsClient vectors) {
                vectors.queryVectors(request -> request.vectorBucketName("vectors").indexName("index").topK(1)
                        .queryVector(VectorData.fromFloat32(List.of(1f, 0f))));
            }
        },
        LIST {
            @Override
            void send(S3VectorsClient vectors) {
                vectors.listVectors(request -> request.vectorBucketName("vectors").indexName("index"));
            }
        },
        DELETE {
            @Override
            void send(S3VectorsClient vectors) {
                vectors.deleteVectors(request -> request.vectorBucketName("vectors").indexName("index").keys("east"));
            }
        };

        abstract void send(S3VectorsClient vectors);
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(790000000000L, 799999999999L));
    private final String user = uniqueName("vectors-");
    private S3VectorsClient root;
    private S3VectorsClient caller;
    private KmsClient kms;

    @BeforeEach
    void open() {
        root = AwsTestClients.create(S3VectorsClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        caller = AwsTestClients.create(S3VectorsClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION);
    }

    @AfterEach
    void close() {
        root.close();
        caller.close();
        kms.close();
    }

    // Catches: a vector bucket made under a key its creator may not encrypt with, one that asks for the permission
    // with another kms:ViaService or encryption context than the guide's key policy, or one a refused request leaves.
    @Test
    void aVectorBucketUnderAKeyNeedsTheRightToEncryptWithIt() {
        String key = key(maintained("bucket/*"));
        allow(statement("Allow", "kms:Decrypt", key));
        assertRefused(() -> bucket(caller, key), "kms:GenerateDataKey");
        String all = statement("Allow", "kms:GenerateDataKey", key);
        allow(all, unlessThrough("s3vectors.us-west-2.amazonaws.com"));
        assertRefused(() -> bucket(caller, key), "kms:GenerateDataKey");
        allow(asTheGuide("aws:s3:arn", "kms:GenerateDataKey"));
        assertRefused(() -> bucket(caller, key), "kms:GenerateDataKey");
        assertEquals(List.of(), buckets());

        allow(asTheGuide("aws:s3vectors:arn", "kms:GenerateDataKey"));
        bucket(caller, key);
        assertEquals(List.of("vectors"), buckets());
    }

    // Catches: a permission of AWS's create handler not asked for on the key an index names.
    @Test
    void anIndexThatNamesItsKeyNeedsTheRightToEncryptAndDecryptWithIt() {
        String key = key(maintained("bucket/*"));
        bucket(root, null);
        allow(statement("Allow", "kms:GenerateDataKey", key));
        assertRefused(() -> index(caller, encryption(key)), "kms:Decrypt");
        allow(statement("Allow", "kms:Decrypt", key));
        assertRefused(() -> index(caller, encryption(key)), "kms:GenerateDataKey");
        assertEquals(List.of(), indexes());

        allow(asTheGuide("aws:s3vectors:resource-id", "kms:GenerateDataKey", "kms:Decrypt"));
        index(caller, encryption(key));
        assertEquals(List.of("index"), indexes());
    }

    // Catches: an index under a key S3 Vectors may not use itself, whether the index names it or takes its bucket's,
    // or a permission asked of the caller for the latter.
    @Test
    void theServicePrincipalNeedsTheKeyOfAnIndex() {
        String key = key();
        bucket(root, key);
        allow();
        assertRefused(() -> index(caller, null), NOT_INDEXABLE);
        assertRefused(() -> index(root, encryption(key)), NOT_INDEXABLE);
        policyOfKey(key, maintained("bucket/another*"));
        assertRefused(() -> index(caller, null), NOT_INDEXABLE);
        policyOfKey(key, maintained("bucket/*").replace(account + "\"}", "111122223333\"}"));
        assertRefused(() -> index(caller, null), NOT_INDEXABLE);
        policyOfKey(key, maintained("bucket/*").replace("aws:s3vectors:arn", "aws:s3:arn")
                .replace("aws:s3vectors:resource-id", "aws:s3:id"));
        assertRefused(() -> index(caller, null), NOT_INDEXABLE);
        assertEquals(List.of(), indexes());

        policyOfKey(key, maintained("bucket/*"));
        index(caller, null);
        assertEquals(key, root.getIndex(request -> request.vectorBucketName("vectors").indexName("index")).index()
                .encryptionConfiguration().kmsKeyArn());
    }

    // Catches: an operation on the vectors of an encrypted index that works, or changes something, for who may not
    // decrypt with its key.
    @ParameterizedTest
    @EnumSource
    void anOperationOnVectorsNeedsTheRightToDecryptWithTheKeyOfTheIndex(OnVectors operation) {
        String key = key(maintained("bucket/*"));
        storeOneVector(key);
        allow(statement("Allow", "kms:GenerateDataKey", key));
        assertRefused(() -> operation.send(caller), "kms:Decrypt");
        allow("""
                {"Effect":"Allow","Action":"kms:Decrypt","Resource":"*","Condition":{
                 "StringLike":{"kms:EncryptionContext:aws:s3vectors:arn":"*"}}}""");
        assertRefused(() -> operation.send(caller), "kms:Decrypt");
        assertEquals(List.of("east"), vectors());

        allow(asTheGuide("aws:s3vectors:arn", "kms:Decrypt"));
        operation.send(caller);
        assertEquals(switch (operation) {
            case PUT -> List.of("east", "north");
            case DELETE -> List.of();
            default -> List.of("east");
        }, vectors());
    }

    // Catches: vectors read or written under a key that is no longer usable, or refused with an error the operation
    // does not have.
    @ParameterizedTest
    @EnumSource
    void aKeyThatIsNotEnabledRefusesAnOperationOnVectors(OnVectors operation) {
        String key = key(maintained("bucket/*"));
        storeOneVector(key);
        allow(statement("Allow", "kms:Decrypt", key));
        kms.disableKey(request -> request.keyId(key));
        assertUnusable(operation, "KmsDisabledException", key + " is disabled.");
        kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        assertUnusable(operation, "KmsInvalidStateException", key + " is pending deletion.");
        kms.cancelKeyDeletion(request -> request.keyId(key));
        kms.enableKey(request -> request.keyId(key));
        assertEquals(List.of("east"), vectors());
        operation.send(caller);
    }

    // Catches: a permission on a key asked for where S3's own encryption needs none, or for an index that has it in a
    // bucket with a key.
    @Test
    void s3sOwnEncryptionNeedsNoKey() {
        allow();
        bucket(root, key(maintained("bucket/*")));
        index(caller, EncryptionConfiguration.builder().sseType("AES256").build());
        for (OnVectors operation : OnVectors.values()) {
            operation.send(caller);
        }
        assertEquals(List.of("north"), vectors());
    }

    private void assertUnusable(OnVectors operation, String error, String message) {
        boolean list = operation == OnVectors.LIST;
        AwsServiceException refused = AwsSdkErrors.assertAwsError(list ? "AccessDeniedException" : error,
                list ? 403 : 400, () -> operation.send(caller));
        assertThat(refused.awsErrorDetails().errorMessage(), startsWith(message + " (kms_request_id="));
    }

    private static void assertRefused(Runnable request, String reason) {
        String message = AwsSdkErrors.assertAwsError("AccessDeniedException", 403, request::run).awsErrorDetails()
                .errorMessage();
        assertThat(message, containsString(reason));
        assertThat(message, matchesPattern(".*" + REQUEST_ID));
    }

    private void storeOneVector(String key) {
        bucket(root, key);
        index(root, null);
        root.putVectors(request -> request.vectorBucketName("vectors").indexName("index")
                .vectors(vector("east", 1f, 0f)));
    }

    private static PutInputVector vector(String key, float x, float y) {
        return PutInputVector.builder().key(key).data(VectorData.fromFloat32(List.of(x, y))).build();
    }

    private static void bucket(S3VectorsClient client, String key) {
        client.createVectorBucket(request -> request.vectorBucketName("vectors")
                .encryptionConfiguration(key == null ? null : encryption(key)));
    }

    private static void index(S3VectorsClient client, EncryptionConfiguration encryption) {
        client.createIndex(request -> request.vectorBucketName("vectors").indexName("index").dataType("float32")
                .dimension(2).distanceMetric("euclidean").encryptionConfiguration(encryption));
    }

    private static EncryptionConfiguration encryption(String key) {
        return EncryptionConfiguration.builder().sseType("aws:kms").kmsKeyArn(key).build();
    }

    private List<String> buckets() {
        return root.listVectorBuckets(request -> { }).vectorBuckets().stream()
                .map(VectorBucketSummary::vectorBucketName).toList();
    }

    private List<String> indexes() {
        return root.listIndexes(request -> request.vectorBucketName("vectors")).indexes().stream()
                .map(IndexSummary::indexName).toList();
    }

    private List<String> vectors() {
        return root.listVectors(request -> request.vectorBucketName("vectors").indexName("index")).vectors().stream()
                .map(ListOutputVector::key).toList();
    }

    /** A new key of the account, whose policy has {@code statements} beside the account's own. */
    private String key(String... statements) {
        String key = kms.createKey().keyMetadata().arn();
        policyOfKey(key, statements);
        return key;
    }

    private void policyOfKey(String key, String... statements) {
        String own = """
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                .formatted(account);
        kms.putKeyPolicy(request -> request.keyId(key).policyName("default").policy(policyOf(
                statements.length == 0 ? own : own + "," + String.join(",", statements))));
    }

    /** The statement of the guide's key policy for S3 Vectors itself, for the {@code sources} of the account. */
    private String maintained(String sources) {
        return """
                {"Effect":"Allow","Principal":{"Service":"indexing.s3vectors.amazonaws.com"},"Action":"kms:Decrypt",
                 "Resource":"*","Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:s3vectors:us-east-1:%s:%s"},
                 "ForAnyValue:StringEquals":{"kms:EncryptionContextKeys":[
                  "aws:s3vectors:arn","aws:s3vectors:resource-id"]},
                 "StringEquals":{"aws:SourceAccount":"%s"}}}""".formatted(account, sources, account);
    }

    /** What the statement of the guide's key policy for an application allows, for one {@code context} key. */
    private static String asTheGuide(String context, String... actions) {
        return """
                {"Effect":"Allow","Action":["%s"],"Resource":"*","Condition":{
                 "StringEquals":{"kms:ViaService":"s3vectors.us-east-1.amazonaws.com"},
                 "ForAnyValue:StringEquals":{"kms:EncryptionContextKeys":["%s"]}}}""".formatted(
                String.join("\",\"", actions), context);
    }

    private static String unlessThrough(String service) {
        return """
                {"Effect":"Deny","Action":"kms:*","Resource":"*",
                 "Condition":{"StringNotEquals":{"kms:ViaService":"%s"}}}""".formatted(service);
    }

    /** Gives the calling user S3 Vectors' own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "s3vectors:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "vectors",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
