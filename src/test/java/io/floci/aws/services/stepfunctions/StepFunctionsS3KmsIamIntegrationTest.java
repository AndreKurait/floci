package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static io.floci.aws.testing.StepFunctionsTestClient.trusting;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code s3:putObject} task whose object is encrypted with a KMS key asks the role it runs as for
 * {@code kms:GenerateDataKey} on the key, as S3 asks the caller of a direct {@code PutObject} ("If you use a KMS key
 * ... the requester must have permission to use kms:GenerateDataKey", S3 user guide, "Protecting data with server-side
 * encryption with AWS KMS keys"). The role's policies and the key's own policy decide it, with the encryption context
 * S3 sends KMS. The execution has no caller to ask for it, so a refusal here is the role's and a grant is too.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsS3KmsIamIntegrationTest {
    private static final String ACCOUNT = "418273645092";
    private static final String REGION = "us-east-1";
    private static final String KEY = "orders/a.txt";
    private static final String S3_ARN_CONTEXT = "kms:EncryptionContext:aws:s3:arn";
    private static final String GENERATE = "kms:GenerateDataKey";

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String bucket;
    private String kmsKey;
    private String objectArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createBucketAndKey() {
        bucket = sfn().bucket(ACCOUNT, REGION, "sfn-kms-");
        kmsKey = sfn().customerManagedKey(ACCOUNT);
        objectArn = "arn:aws:s3:::" + bucket + "/" + KEY;
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:putObject", "aws-sdk:s3:putObject"})
    void aPutEncryptedWithAKeyNeedsThePermissionToGenerateADataKeyToo(String integration) throws Exception {
        Map<String, Object> task = put(integration, Map.of("ServerSideEncryption", "aws:kms", "SSEKMSKeyId", kmsKey));

        Response refused = run(task, allow(objectArn, "s3:PutObject"));
        assertFailed(refused, "S3.AccessDenied");
        String cause = refused.jsonPath().getString("cause");
        assertTrue(cause.contains(GENERATE) && cause.contains(kmsKey), cause);
        assertEquals(404, object().statusCode());

        Response allowed = run(task, grantingTheKey(null));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        assertEncryptedWith(kmsKey);
    }

    /** The policies read the ARN of the key a put names by its ID, as those of a direct put do. */
    @ParameterizedTest
    @ValueSource(strings = {"Allow", "Deny"})
    void aPolicyNamingTheKeyByItsArnHoldsForAPutNamingItByItsId(String effect) throws Exception {
        Map<String, Object> task = put("s3:putObject", Map.of("ServerSideEncryption", "aws:kms",
                "SSEKMSKeyId", kmsKey.substring(kmsKey.lastIndexOf('/') + 1)));
        Map<String, Object> withTheKey = Map.of("Effect", effect, "Action", "s3:PutObject", "Resource", objectArn,
                "Condition", Map.of("StringEquals",
                        Map.of("s3:x-amz-server-side-encryption-aws-kms-key-id", kmsKey)));
        boolean allowed = "Allow".equals(effect);

        Response completed = run(task, policy(List.of(withTheKey, Map.of("Effect", "Allow",
                "Action", allowed ? List.of(GENERATE) : List.of(GENERATE, "s3:PutObject"), "Resource", "*"))));

        if (allowed) {
            assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
            assertEncryptedWith(kmsKey);
        } else {
            assertFailed(completed, "S3.AccessDeniedException");
            assertEquals(404, object().statusCode());
        }
    }

    @Test
    void aPutNotEncryptedWithAKeyAsksForNoKey() throws Exception {
        Map<String, Object> task = put("s3:putObject", Map.of("ServerSideEncryption", "AES256"));

        Response completed = run(task, allow(objectArn, "s3:PutObject"));

        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals("AES256", object().header("x-amz-server-side-encryption"));
    }

    @Test
    void theKeysOwnPolicyRefusesARoleItsPoliciesAllow() throws Exception {
        String role = role(grantingTheKey(null));
        sfn().kms(ACCOUNT, "PutKeyPolicy", Map.of("KeyId", kmsKey, "PolicyName", "default", "Policy", policy(List.of(
                Map.of("Effect", "Allow", "Principal", Map.of("AWS", "arn:aws:iam::" + ACCOUNT + ":root"),
                        "Action", "kms:*", "Resource", "*"),
                Map.of("Effect", "Deny", "Principal", Map.of("AWS", role), "Action", GENERATE, "Resource", "*")))));

        Response refused = runAs(put("s3:putObject", Map.of("ServerSideEncryption", "aws:kms", "SSEKMSKeyId", kmsKey)),
                role);

        assertFailed(refused, "S3.AccessDenied");
        assertTrue(refused.jsonPath().getString("cause").contains("explicit deny in a resource-based policy"),
                refused.asString());
        assertEquals(404, object().statusCode());
    }

    /**
     * The key S3 asks KMS about is the bucket's default when the put names none, as it is for a direct put, so the role
     * needs it then too.
     */
    @Test
    void aBucketsDefaultKeyIsAskedForToo() throws Exception {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3")).queryParam("encryption", "")
                .body("<ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>"
                        + "<SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>" + kmsKey + "</KMSMasterKeyID>"
                        + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
                .put("/" + bucket).then().statusCode(200);
        Map<String, Object> task = put("s3:putObject", Map.of());

        Response refused = run(task, allow(objectArn, "s3:PutObject"));
        assertFailed(refused, "S3.AccessDenied");
        assertTrue(refused.jsonPath().getString("cause").contains(GENERATE), refused.asString());
        assertEquals(404, object().statusCode());

        Response allowed = run(task, grantingTheKey(null));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        assertEncryptedWith(kmsKey);
    }

    /**
     * S3 sends the object's ARN as the encryption context {@code aws:s3:arn}, or the bucket's with a bucket key, so a
     * grant limited to either holds for the put that sends it and not for the other.
     */
    @ParameterizedTest
    @CsvSource({"false, false, true", "false, true, false", "true, false, false", "true, true, true"})
    void aGrantOnTheS3ArnEncryptionContextHoldsForTheArnTheKeyRequestCarries(boolean bucketKey, boolean grantOnBucket,
                                                                        boolean allowed) throws Exception {
        Map<String, Object> task = put("s3:putObject", Map.of("ServerSideEncryption", "aws:kms",
                "SSEKMSKeyId", kmsKey, "BucketKeyEnabled", bucketKey));
        String arn = grantOnBucket ? "arn:aws:s3:::" + bucket : objectArn;

        Response completed = run(task, grantingTheKey(Map.of("StringEquals", Map.of(S3_ARN_CONTEXT, arn))));

        assertOutcome(completed, allowed);
    }

    @ParameterizedTest
    @CsvSource({"s3.us-east-1.amazonaws.com, true", "states.us-east-1.amazonaws.com, false"})
    void aGrantOnTheServiceTheRequestComesThroughHoldsForS3Alone(String service, boolean allowed) throws Exception {
        Map<String, Object> task = put("s3:putObject", Map.of("ServerSideEncryption", "aws:kms", "SSEKMSKeyId", kmsKey));

        Response completed = run(task, grantingTheKey(Map.of("StringEquals", Map.of("kms:ViaService", service))));

        assertOutcome(completed, allowed);
    }

    @ParameterizedTest
    @CsvSource({"orders, true", "returns, false"})
    void anEncryptionContextTheTaskProvidesReachesTheGrant(String purpose, boolean allowed) throws Exception {
        String context = Base64.getEncoder().encodeToString("{\"purpose\":\"orders\"}".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> task = put("s3:putObject", Map.of("ServerSideEncryption", "aws:kms", "SSEKMSKeyId", kmsKey,
                "SSEKMSEncryptionContext", context));

        Response completed = run(task, grantingTheKey(
                Map.of("StringEquals", Map.of("kms:EncryptionContext:purpose", purpose))));

        assertOutcome(completed, allowed);
    }

    @Test
    void theKeyIsAskedForAsTheCredentialsRoleNotTheExecutionRole() throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(put("s3:putObject",
                Map.of("ServerSideEncryption", "aws:kms", "SSEKMSKeyId", kmsKey)));
        String everything = policy(List.of(Map.of("Effect", "Allow",
                "Action", List.of("sts:AssumeRole", "s3:PutObject", GENERATE), "Resource", "*")));

        String generousExecutionRole = role(STATES_TRUST, everything);
        String keylessTaskRole = role(trusting(generousExecutionRole), allow(objectArn, "s3:PutObject"));
        task.put("Credentials", Map.of("RoleArn", keylessTaskRole));
        Response refused = runAs(task, generousExecutionRole);
        assertFailed(refused, "S3.AccessDenied");
        String cause = refused.jsonPath().getString("cause");
        assertTrue(cause.contains(keylessTaskRole.substring(keylessTaskRole.lastIndexOf('/') + 1)), cause);
        assertEquals(404, object().statusCode());

        String modestExecutionRole = role(STATES_TRUST, allow("*", "sts:AssumeRole"));
        task.put("Credentials", Map.of("RoleArn", role(trusting(modestExecutionRole), grantingTheKey(null))));
        Response allowed = runAs(task, modestExecutionRole);
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        assertEncryptedWith(kmsKey);
    }

    /**
     * A put that names the account it expects to own the bucket fails with {@code AccessDenied} when another account
     * does, as it does when sent to the endpoint with {@code x-amz-expected-bucket-owner}, whatever the role allows.
     */
    @Test
    void aPutThatExpectsAnotherAccountToOwnTheBucketIsRefusedWhateverTheRoleAllows() throws Exception {
        Map<String, Object> task = put("s3:putObject", Map.of("ExpectedBucketOwner", "111122223333"));

        Response refused = run(task, policy(List.of(Map.of("Effect", "Allow", "Action", "s3:*", "Resource", "*"))));

        assertFailed(refused, "S3.AccessDenied");
        assertEquals(404, object().statusCode());
    }

    @Test
    void aPutThatExpectsTheAccountThatOwnsTheBucketIsStored() throws Exception {
        Map<String, Object> task = put("s3:putObject", Map.of("ExpectedBucketOwner", ACCOUNT));

        Response completed = run(task, allow(objectArn, "s3:PutObject"));

        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals(200, object().statusCode());
    }

    private void assertOutcome(Response completed, boolean allowed) {
        if (allowed) {
            assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
            assertEquals(200, object().statusCode());
        } else {
            assertFailed(completed, "S3.AccessDenied");
            assertTrue(completed.jsonPath().getString("cause").contains(GENERATE), completed.asString());
            assertEquals(404, object().statusCode());
        }
    }

    private void assertEncryptedWith(String key) {
        Response stored = object();
        assertEquals(200, stored.statusCode(), stored.asString());
        assertEquals("hello", stored.asString());
        assertEquals("aws:kms", stored.header("x-amz-server-side-encryption"));
        assertEquals(key, stored.header("x-amz-server-side-encryption-aws-kms-key-id"));
    }

    /** A policy allowing the put and {@code kms:GenerateDataKey} on the key, under {@code condition} if given. */
    private String grantingTheKey(Map<String, Object> condition) {
        Map<String, Object> generate = new LinkedHashMap<>(Map.of("Effect", "Allow", "Action", GENERATE,
                "Resource", kmsKey));
        if (condition != null) {
            generate.put("Condition", condition);
        }
        return policy(List.of(Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", objectArn), generate));
    }

    private Map<String, Object> put(String integration, Map<String, Object> more) {
        Map<String, Object> arguments = new LinkedHashMap<>(Map.of("Bucket", bucket, "Key", KEY, "Body", "hello"));
        arguments.putAll(more);
        return Map.of("Type", "Task", "Resource", "arn:aws:states:::" + integration, "Parameters", arguments,
                "End", true);
    }

    private String role(String policy) {
        return role(STATES_TRUST, policy);
    }

    private String role(String trust, String policy) {
        return sfn().role(ACCOUNT, "sfn-kms-", trust, policy);
    }

    private Response run(Map<String, Object> task, String policy) throws Exception {
        return runAs(task, role(policy));
    }

    private Response runAs(Map<String, Object> task, String role) throws Exception {
        String machine = sfn().machine(ACCOUNT, "sfn-kms-", task, role);
        return sfn().terminal(ACCOUNT, sfn().start(ACCOUNT, machine, "{}"), 10);
    }

    private Response object() {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"))
                .urlEncodingEnabled(false).get("/" + bucket + "/" + KEY);
    }

    private static void assertFailed(Response completed, String error) {
        assertEquals("FAILED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals(error, completed.jsonPath().getString("error"), completed.asString());
    }

    private StepFunctionsTestClient sfn() {
        return new StepFunctionsTestClient(baseUri.getPort(), cleanup);
    }
}
