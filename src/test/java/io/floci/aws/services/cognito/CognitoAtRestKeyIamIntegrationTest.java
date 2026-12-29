package io.floci.aws.services.cognito;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

/**
 * "To use a customer managed key, your key must trust an Amazon Cognito service principal to perform encryption and
 * decryption operations on the key." The key policies here are parts of the developer guide's example
 * (https://docs.aws.amazon.com/cognito/latest/developerguide/data-protection.html), with IAM enforcement on.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CognitoAtRestKeyIamIntegrationTest {

    private static final String USE = "\"kms:Encrypt\", \"kms:Decrypt\", \"kms:ReEncrypt*\", "
            + "\"kms:GenerateDataKeyWithoutPlainText\"";
    private static final String DESCRIBE = "\"kms:DescribeKey\"";
    private static final String SERVICE = "{\"Service\": [\"cognito-idp.amazonaws.com\", "
            + "\"identitystore.amazonaws.com\"]}";
    private static final String EVERYBODY = "{\"AWS\": \"*\"}";
    private static final String THROUGH = "\"StringEquals\": {\"kms:ViaService\": \"cognito-idp.us-east-1.amazonaws.com\"}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    private final String root = auth(account, "cognito-idp");
    private final String user = uniqueName("pools-");
    private String caller;
    private String key;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createUserAndKey() {
        caller = auth(EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId(), "cognito-idp");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "pools",
                policyOf(statement("Allow", "cognito-idp:*", "*")));
        try (KmsClient kms = kms()) {
            key = kms.createKey().keyMetadata().arn();
        }
    }

    // Catches: a user pool with a key whose policy gives Cognito nothing, a refusal in other words than AWS's or one
    // that leaves the pool, and a condition of the guide's example on the pool, its account or the encryption context
    // that is not decided by the new pool's.
    @Test
    void cognitoNeedsTheKeyByTheKeysPolicy() {
        assertCognitoRefused(create(root), "kms:DescribeKey");
        keyPolicy(allowed(SERVICE, DESCRIBE, ofThisAccount("us-east-1_*")));
        assertCognitoRefused(create(root), "kms:Encrypt");
        keyPolicy(allowed(SERVICE, DESCRIBE, ofThisAccount("us-east-1_*")),
                allowed(SERVICE, USE, ofThisAccount("us-east-1_*") + ", " + context("us-west-2_*")));
        assertCognitoRefused(create(root), "kms:Encrypt");
        keyPolicy(allowed(SERVICE, DESCRIBE, "\"StringEquals\": {\"aws:SourceAccount\": \"111122223333\"}"));
        assertCognitoRefused(create(root), "kms:DescribeKey");
        call(root, "ListUserPools", "{\"MaxResults\": 10}").statusCode(200).body("UserPools", hasSize(0));

        String pool = trusting();
        String other = trusting();
        keyPolicy(allowed(SERVICE, DESCRIBE, ofThisAccount(pool)),
                allowed(SERVICE, USE, ofThisAccount(pool) + ", " + context(pool)));
        update(root, pool).statusCode(200);
        assertCognitoRefused(update(root, other), "kms:DescribeKey");
    }

    // Catches: a user pool encrypted with a key its caller may not use, by a create or an update, or a caller refused
    // whom the guide's example key policy allows the key through Cognito.
    @Test
    void whoeverNamesTheKeyNeedsItToo() {
        String cognito = allowed(SERVICE, DESCRIBE + ", " + USE, "\"StringEquals\": {\"aws:SourceAccount\": \"" + account
                + "\"}");
        keyPolicy(cognito);
        String pool = call(root, "CreateUserPool", "{\"PoolName\": \"plain\"}").statusCode(200)
                .extract().path("UserPool.Id");
        assertCallerRefused(create(caller), "kms:DescribeKey");
        assertCallerRefused(update(caller, pool), "kms:DescribeKey");
        call(root, "DescribeUserPool", "{\"UserPoolId\": \"" + pool + "\"}").statusCode(200)
                .body("UserPool.KeyConfiguration.KeyType", equalTo("AWS_OWNED_KEY"));
        call(caller, "UpdateUserPool", "{\"UserPoolId\": \"" + pool + "\", \"KeyConfiguration\": {\"KeyType\": "
                + "\"AWS_OWNED_KEY\"}}").statusCode(200);

        keyPolicy(cognito, allowed(EVERYBODY, DESCRIBE, THROUGH));
        assertCallerRefused(create(caller), "kms:Encrypt");
        keyPolicy(cognito, allowed(EVERYBODY, DESCRIBE, THROUGH),
                allowed(EVERYBODY, USE, THROUGH + ", " + context("us-east-1_*")));
        create(caller).statusCode(200).body("UserPool.KeyConfiguration.KmsKeyArn", equalTo(key));
        update(caller, pool).statusCode(200);
        call(caller, "UpdateUserPool", "{\"UserPoolId\": \"" + pool + "\", \"MfaConfiguration\": \"OFF\"}")
                .statusCode(200);
    }

    // Catches: a key AWS KMS refuses every request on, taken since everybody may use it.
    @Test
    void aDisabledKeyIsRefused() {
        String pool = trusting();
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        assertInvalid(create(root)).body("message", equalTo(key + " is disabled."));
        assertInvalid(update(root, pool)).body("message", equalTo(key + " is disabled."));
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    /** A new user pool with the key, whose policy lets Cognito use it for every pool of the account from then on. */
    private String trusting() {
        keyPolicy(allowed(SERVICE, DESCRIBE + ", " + USE, ofThisAccount("us-east-1_*")));
        return create(root).statusCode(200).extract().path("UserPool.Id");
    }

    private ValidatableResponse create(String authorization) {
        return call(authorization, "CreateUserPool", "{\"PoolName\": \"kept\", " + configuration() + "}");
    }

    private ValidatableResponse update(String authorization, String pool) {
        return call(authorization, "UpdateUserPool", "{\"UserPoolId\": \"" + pool + "\", " + configuration() + "}");
    }

    private String configuration() {
        return "\"KeyConfiguration\": {\"KeyType\": \"CUSTOMER_MANAGED_KEY\", \"KmsKeyArn\": \"" + key + "\"}";
    }

    private static ValidatableResponse call(String authorization, String action, String body) {
        return given().header("Authorization", authorization).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action).body(body).post("/").then();
    }

    private static ValidatableResponse assertInvalid(ValidatableResponse response) {
        return response.statusCode(400).body("__type", containsString("InvalidParameterException"));
    }

    private void assertCognitoRefused(ValidatableResponse response, String action) {
        assertInvalid(response).body("message", equalTo("Cognito is not authorized to perform: " + action
                + " on KMS Key " + key + " because the resource does not exist in this Region, no resource-based policies "
                + "allow access, or a resource-based policy explicitly denies access"));
    }

    private void assertCallerRefused(ValidatableResponse response, String action) {
        assertInvalid(response).body("message", startsWith("User: arn:aws:iam::" + account + ":user/" + user
                + " is not authorized to perform: " + action + " on resource: " + key));
    }

    /** Gives the key {@code statements} beside the one for the account's own administrators. */
    private void keyPolicy(String... statements) {
        String administrators = "{\"Effect\": \"Allow\", \"Principal\": {\"AWS\": \"arn:aws:iam::" + account
                + ":root\"}, \"Action\": \"kms:*\", \"Resource\": \"*\"}";
        String policy = "{\"Version\": \"2012-10-17\", \"Statement\": [" + administrators + ", "
                + String.join(", ", statements) + "]}";
        try (KmsClient kms = kms()) {
            kms.putKeyPolicy(put -> put.keyId(key).policyName("default").policy(policy));
        }
    }

    private static String allowed(String principal, String actions, String conditions) {
        return "{\"Effect\": \"Allow\", \"Principal\": " + principal + ", \"Action\": [" + actions
                + "], \"Resource\": \"*\", \"Condition\": {" + conditions + "}}";
    }

    private String ofThisAccount(String pool) {
        return "\"ArnLike\": {\"aws:SourceArn\": \"" + poolArn(pool) + "\"}, \"StringEquals\": {\"aws:SourceAccount\": \""
                + account + "\"}";
    }

    private String context(String pool) {
        return "\"StringLike\": {\"kms:EncryptionContext:aws:cognito-idp:userpool-arn\": \"" + poolArn(pool) + "\"}";
    }

    private String poolArn(String pool) {
        return "arn:aws:cognito-idp:us-east-1:" + account + ":userpool/" + pool;
    }
}
