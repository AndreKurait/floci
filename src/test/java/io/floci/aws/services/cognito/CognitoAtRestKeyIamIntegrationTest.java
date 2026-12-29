package io.floci.aws.services.cognito;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KeyCaller;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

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
    private static final String THROUGH = "\"StringEquals\": "
            + "{\"kms:ViaService\": \"cognito-idp.us-east-1.amazonaws.com\"}";

    @RegisterExtension
    final KeyCaller user = new KeyCaller("cognito-idp:*");

    private final String account = user.account();
    private final String root = user.rootAuth("cognito-idp");
    private String caller;
    private String key;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createUserAndKey() {
        caller = user.auth("cognito-idp");
        key = user.key();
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
        String cognito = allowed(SERVICE, DESCRIBE + ", " + USE,
                "\"StringEquals\": {\"aws:SourceAccount\": \"" + account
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
        user.disable(key);
        assertInvalid(create(root)).body("message", equalTo(key + " is disabled."));
        assertInvalid(update(root, pool)).body("message", equalTo(key + " is disabled."));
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
                + " on KMS Key " + key + " because the resource does not exist in this Region, no resource-based "
                + "policies allow access, or a resource-based policy explicitly denies access"));
    }

    private void assertCallerRefused(ValidatableResponse response, String action) {
        assertInvalid(response).body("message", startsWith("User: " + user.userArn()
                + " is not authorized to perform: " + action + " on resource: " + key));
    }

    /** Gives the key {@code statements} beside the one for the account's own administrators. */
    private void keyPolicy(String... statements) {
        user.setKeyPolicy(key, statements);
    }

    private static String allowed(String principal, String actions, String conditions) {
        return "{\"Effect\": \"Allow\", \"Principal\": " + principal + ", \"Action\": [" + actions
                + "], \"Resource\": \"*\", \"Condition\": {" + conditions + "}}";
    }

    private String ofThisAccount(String pool) {
        return "\"ArnLike\": {\"aws:SourceArn\": \"" + poolArn(pool) + "\"}, "
                + "\"StringEquals\": {\"aws:SourceAccount\": \"" + account + "\"}";
    }

    private String context(String pool) {
        return "\"StringLike\": {\"kms:EncryptionContext:aws:cognito-idp:userpool-arn\": \"" + poolArn(pool) + "\"}";
    }

    private String poolArn(String pool) {
        return "arn:aws:cognito-idp:us-east-1:" + account + ":userpool/" + pool;
    }
}
