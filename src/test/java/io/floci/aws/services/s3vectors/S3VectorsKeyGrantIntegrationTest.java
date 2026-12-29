package io.floci.aws.services.s3vectors;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantOperation;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A vector index under another account's key that grants alone allow: the caller's to create the bucket, and one to a role
 * of the account KMS lists as the service that maintains the index.
 */
@QuarkusTest
@TestProfile(S3VectorsKeyGrantIntegrationTest.Profile.class)
class S3VectorsKeyGrantIntegrationTest {

    private static final String INDEXING_ACCOUNT = "000000000441";
    private static final String CREATE_BUCKET = "/CreateVectorBucket";
    private static final String CREATE_INDEX = "/CreateIndex";

    public static class Profile extends IamEnforcedServiceSettingsProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.kms.listed-grantee-service-principals",
                    INDEXING_ACCOUNT + "=indexing.s3vectors.amazonaws.com");
            return overrides;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = account("79");
    private final String user = uniqueName("vectors-");
    private final String indexer = "arn:aws:iam::" + INDEXING_ACCOUNT + ":role/indexer";
    private EnforcementFixtures.UserCredentials caller;
    private KmsClient kms;
    private String key;
    private String userArn;

    @BeforeEach
    void open() {
        kms = AwsTestClients.create(KmsClient.builder(), account("78"), Region.US_EAST_1);
        key = kms.createKey().keyMetadata().arn();
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        userArn = "arn:aws:iam::" + account + ":user/" + user;
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "vectors",
                policyOf(statement("Allow", "s3vectors:*", "*")));
    }

    @AfterEach
    void close() {
        kms.close();
    }

    // Catches: an index its service may not maintain, one refused although a grant to the service's own role lets it,
    // or a grant to a role of an account that is not the service's taken for it.
    @Test
    void aGrantToTheServicesRoleLetsItMaintainAnIndex() {
        grant(key, userArn, GrantOperation.GENERATE_DATA_KEY);
        send(CREATE_BUCKET, bucket()).statusCode(200);
        send(CREATE_INDEX, index()).statusCode(403).body("message", containsString("asynchronous indexing"));
        grant(key, "arn:aws:iam::000000000442:role/indexer", GrantOperation.DECRYPT);
        send(CREATE_INDEX, index()).statusCode(403);
        grant(key, indexer, GrantOperation.ENCRYPT);
        send(CREATE_INDEX, index()).statusCode(403);

        grant(key, indexer, GrantOperation.DECRYPT);
        send(CREATE_INDEX, index()).statusCode(200);
    }

    // Catches: another principal of the service's account that a grant to its role lets use the key.
    @Test
    void aGrantToTheServicesRoleGivesTheRestOfItsAccountNothing() {
        String name = uniqueName("indexer-");
        String auth = auth(INDEXING_ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials grantee =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth, name);
        EnforcementFixtures.UserCredentials other =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth, name + "2");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth, name + "2", "kms",
                policyOf(statement("Allow", "kms:*", "*")));
        grant(key, "arn:aws:iam::" + INDEXING_ACCOUNT + ":user/" + name, GrantOperation.DECRYPT);
        SdkBytes sealed = kms.encrypt(request -> request.keyId(key)
                .plaintext(SdkBytes.fromUtf8String("vector"))).ciphertextBlob();

        assertEquals("vector", decrypt(grantee, sealed));
        KmsException refused = assertThrows(KmsException.class, () -> decrypt(other, sealed));
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
    }

    private String decrypt(EnforcementFixtures.UserCredentials user, SdkBytes sealed) {
        try (KmsClient client = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1)) {
            return client.decrypt(request -> request.keyId(key).ciphertextBlob(sealed))
                    .plaintext().asUtf8String();
        }
    }

    private static String account(String prefix) {
        return prefix + ThreadLocalRandom.current().nextLong(1000000000L, 9999999999L);
    }

    private void grant(String key, String grantee, GrantOperation operation) {
        kms.createGrant(request -> request.keyId(key).granteePrincipal(grantee).operations(operation));
    }

    private Map<String, Object> bucket() {
        return Map.of("vectorBucketName", "vectors", "encryptionConfiguration",
                Map.of("sseType", "aws:kms", "kmsKeyArn", key));
    }

    private static Map<String, Object> index() {
        return Map.of("vectorBucketName", "vectors", "indexName", "index", "dataType", "float32", "dimension", 2,
                "distanceMetric", "euclidean");
    }

    private ValidatableResponse send(String operation, Map<String, Object> body) {
        return given().header("Authorization", auth(caller.accessKeyId(), "s3vectors")).contentType("application/json")
                .body(body).post(operation).then();
    }
}
