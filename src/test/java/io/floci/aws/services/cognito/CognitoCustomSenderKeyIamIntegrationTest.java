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
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * "The IAM principal that creates or updates your user pool creates a one-time grant against the KMS key that Amazon
 * Cognito uses to encrypt the code. Grant this principal CreateGrant permissions for your KMS key"
 * (https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-custom-sender-triggers.html), with IAM
 * enforcement on.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CognitoCustomSenderKeyIamIntegrationTest {

    private static final String REFUSED = "Encountered error when CreateGrant was attempted on the input KMS key - ";
    private static final String GRANT = "kms:CreateGrant";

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
        try (KmsClient kms = kms()) {
            key = kms.createKey().keyMetadata().arn();
        }
    }

    // Catches: a user pool whose codes are encrypted with a key its creator may not use, a refused create that leaves
    // the pool, or a kms:ViaService of another service or Region taken for Cognito's.
    @Test
    void whoeverCreatesAUserPoolNeedsTheGrantOnItsCustomSendersKey() {
        allow();
        assertDenied(create(caller, "CustomEmailSender"));
        assertDenied(create(caller, "CustomSMSSender"));
        for (String other : new String[] {"cognito-idp.us-west-2.amazonaws.com", "lambda.us-east-1.amazonaws.com"}) {
            allow(conditioned("\"StringEquals\": {\"kms:ViaService\": \"" + other + "\"}"));
            assertDenied(create(caller, "CustomEmailSender"));
        }
        call(root, "ListUserPools", "{\"MaxResults\": 10}").statusCode(200).body("UserPools", hasSize(0));

        allow(conditioned("\"StringEquals\": {\"kms:ViaService\": \"cognito-idp.us-east-1.amazonaws.com\"}"));
        create(caller, "CustomEmailSender").statusCode(200).body("UserPool.LambdaConfig.KMSKeyID", equalTo(key));
    }

    // Catches: the condition of the guide's example key policy decided without the user pool's ID, or one on what the
    // guide doesn't say of the grant taken for met.
    @Test
    void theGrantHoldsTheUserPoolsId() {
        String pool = create(root, "CustomEmailSender").statusCode(200).extract().path("UserPool.Id");
        String other = create(root, "CustomEmailSender").statusCode(200).extract().path("UserPool.Id");

        allow(conditioned("\"StringEquals\": {\"kms:EncryptionContext:userpool-id\": \"" + pool + "\"}"));
        update(caller, pool, sender("CustomEmailSender")).statusCode(200);
        assertDenied(update(caller, other, sender("CustomEmailSender")));
        assertDenied(create(caller, "CustomEmailSender"));

        allow(conditioned("\"StringLike\": {\"kms:EncryptionContext:userpool-id\": \"us-east-1_*\"}"));
        create(caller, "CustomEmailSender").statusCode(200);
        allow(conditioned("\"ForAllValues:StringEquals\": {\"kms:GrantOperations\": [\"Encrypt\"]}"));
        assertDenied(create(caller, "CustomEmailSender"));
    }

    // Catches: an update that gives a user pool a key its caller may not use, or one without a custom sender asked for
    // a key it doesn't use.
    @Test
    void whoeverUpdatesAUserPoolNeedsTheGrantOnlyForACustomSender() {
        String pool = call(root, "CreateUserPool", "{\"PoolName\": \"plain\"}").statusCode(200)
                .extract().path("UserPool.Id");
        allow();
        assertDenied(update(caller, pool, sender("CustomSMSSender")));
        call(root, "DescribeUserPool", "{\"UserPoolId\": \"" + pool + "\"}").statusCode(200)
                .body("UserPool.LambdaConfig.KMSKeyID", nullValue());
        update(caller, pool, "\"PreSignUp\": \"" + function() + "\"").statusCode(200);
        call(caller, "UpdateUserPool", "{\"UserPoolId\": \"" + pool + "\", \"MfaConfiguration\": \"OFF\"}")
                .statusCode(200);

        allow(statement("Allow", GRANT, key));
        update(caller, pool, sender("CustomSMSSender")).statusCode(200);
        call(root, "DescribeUserPool", "{\"UserPoolId\": \"" + pool + "\"}").statusCode(200)
                .body("UserPool.LambdaConfig.KMSKeyID", equalTo(key));
    }

    // Catches: a grant AWS KMS refuses whoever asks for it, taken since the caller may ask for it.
    @Test
    void aKeyThatTakesNoGrantIsRefusedWhoeverAsks() {
        String pool = create(root, "CustomEmailSender").statusCode(200).extract().path("UserPool.Id");
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(key));
            for (ValidatableResponse refused : new ValidatableResponse[] {create(root, "CustomEmailSender"),
                    update(root, pool, sender("CustomEmailSender"))}) {
                refused.statusCode(400).body("__type", containsString("InvalidParameterException"))
                        .body("message", equalTo(REFUSED + key + " is disabled."));
            }
            kms.enableKey(enable -> enable.keyId(key));
        }
        update(root, pool, sender("CustomEmailSender")).statusCode(200);
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    private ValidatableResponse create(String authorization, String trigger) {
        return call(authorization, "CreateUserPool",
                "{\"PoolName\": \"codes\", \"LambdaConfig\": {" + sender(trigger) + "}}");
    }

    private ValidatableResponse update(String authorization, String pool, String lambdaConfig) {
        return call(authorization, "UpdateUserPool",
                "{\"UserPoolId\": \"" + pool + "\", \"LambdaConfig\": {" + lambdaConfig + "}}");
    }

    private String sender(String trigger) {
        return """
                "KMSKeyID": "%s", "%s": {"LambdaVersion": "V1_0", "LambdaArn": "%s"}"""
                .formatted(key, trigger, function());
    }

    private String function() {
        return "arn:aws:lambda:us-east-1:" + account + ":function:sender";
    }

    private static ValidatableResponse call(String authorization, String action, String body) {
        return given().header("Authorization", authorization).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action).body(body).post("/").then();
    }

    private void assertDenied(ValidatableResponse response) {
        response.statusCode(400).body("__type", containsString("InvalidParameterException"))
                .body("message", startsWith(REFUSED + "User: arn:aws:iam::" + account + ":user/" + user
                        + " is not authorized to perform: " + GRANT + " on resource: " + key));
    }

    private String conditioned(String condition) {
        String allowed = statement("Allow", GRANT, key);
        return allowed.substring(0, allowed.lastIndexOf('}')) + ",\"Condition\":{" + condition + "}}";
    }

    /** Gives the calling user Cognito's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "cognito-idp:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "pools",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
