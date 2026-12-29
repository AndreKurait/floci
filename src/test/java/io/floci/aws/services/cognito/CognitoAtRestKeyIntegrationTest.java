package io.floci.aws.services.cognito;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

/**
 * The customer managed key a user pool is encrypted at rest with, as the developer guide and AWS's recorded answers have
 * it (https://docs.aws.amazon.com/cognito/latest/developerguide/data-protection.html): "Amazon Cognito supports only
 * symmetric KMS keys in the same AWS Region as your user pool" and "You can configure user pool encryption only with a
 * KMS key ARN, not an alias."
 */
@QuarkusTest
class CognitoAtRestKeyIntegrationTest {

    private static final Map<String, String> AWS_OWNED = Map.of("KeyType", "AWS_OWNED_KEY");

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // Catches: a key that is dropped, one an update that doesn't name it takes away, or one that cannot be given up.
    @Test
    void aUserPoolKeepsItsKeyUntilAnUpdateNamesAnother() {
        String plain = create("").statusCode(200).body("UserPool.KeyConfiguration", equalTo(AWS_OWNED))
                .extract().path("UserPool.Id");
        assertKey(plain, AWS_OWNED);

        String key = key(Region.US_EAST_1);
        String pool = create(customerManaged(key)).statusCode(200).extract().path("UserPool.Id");
        Map<String, String> managed = Map.of("KeyType", "CUSTOMER_MANAGED_KEY", "KmsKeyArn", key);
        assertKey(pool, managed);
        update(pool, "\"MfaConfiguration\": \"OFF\"").statusCode(200);
        assertKey(pool, managed);
        update(pool, "\"KeyConfiguration\": {\"KeyType\": \"AWS_OWNED_KEY\"}").statusCode(200);
        assertKey(pool, AWS_OWNED);
        update(plain, customerManaged(key)).statusCode(200);
        assertKey(plain, managed);
    }

    // Catches: a key Cognito refuses taken, or refused in other words than AWS's, or a refused request that takes hold.
    @Test
    void aKeyThatIsNoSymmetricOneOfTheRegionIsRefused() {
        String key = key(Region.US_EAST_1);
        String elsewhere = key(Region.US_WEST_2);
        String rsa;
        String alias;
        try (KmsClient kms = kms(Region.US_EAST_1)) {
            rsa = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.ENCRYPT_DECRYPT))
                    .keyMetadata().arn();
            kms.createAlias(create -> create.aliasName("alias/pools").targetKeyId(key));
            alias = kms.listAliases(list -> list.keyId(key)).aliases().getFirst().aliasArn();
        }
        String missing = key.substring(0, key.lastIndexOf('/') + 1) + "11111111-2222-3333-4444-555555555555";
        String pool = create("").statusCode(200).extract().path("UserPool.Id");
        Map<String, String> refusals = Map.of(
                rsa, "KMS Key " + rsa + " does not meet expected KeySpec:SYMMETRIC_DEFAULT.",
                elsewhere, "KMS Key " + elsewhere + " does not exist",
                missing, "KMS Key " + missing + " does not exist",
                alias, "KMS key " + alias + " is an alias. Specify the ARN of the KMS key instead.");
        refusals.forEach((refused, message) -> {
            assertInvalid(create(customerManaged(refused))).body("message", equalTo(message));
            assertInvalid(update(pool, customerManaged(refused))).body("message", equalTo(message));
        });
        assertKey(pool, AWS_OWNED);
        call("ListUserPools", "{\"MaxResults\": 10}").statusCode(200).body("UserPools", hasSize(1));
    }

    // Catches: a request the API reference has no such member value for, taken for one with an AWS owned key.
    @Test
    void aKeyConfigurationTheApiReferenceHasNotIsRefused() {
        assertInvalid(create("\"KeyConfiguration\": {\"KeyType\": \"OTHER\"}")).body("message",
                startsWith("1 validation error detected: Value 'OTHER' at 'keyConfiguration.keyType' failed"));
        assertInvalid(create(customerManaged("11111111-2222-3333-4444-555555555555"))).body("message",
                containsString("at 'keyConfiguration.kmsKeyArn' failed to satisfy constraint"));
    }

    // Catches: a refusal of a key that is not enabled, which no AWS source has for a request nobody checks.
    @Test
    void aDisabledKeyIsTakenWithoutIamEnforcement() {
        String key = key(Region.US_EAST_1);
        try (KmsClient kms = kms(Region.US_EAST_1)) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        create(customerManaged(key)).statusCode(200).body("UserPool.KeyConfiguration.KmsKeyArn", equalTo(key));
    }

    private String key(Region region) {
        try (KmsClient kms = kms(region)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private KmsClient kms(Region region) {
        return AwsTestClients.create(KmsClient.builder(), account, region);
    }

    private static String customerManaged(String key) {
        return "\"KeyConfiguration\": {\"KeyType\": \"CUSTOMER_MANAGED_KEY\", \"KmsKeyArn\": \"" + key + "\"}";
    }

    private void assertKey(String pool, Map<String, String> configuration) {
        call("DescribeUserPool", "{\"UserPoolId\": \"" + pool + "\"}").statusCode(200)
                .body("UserPool.KeyConfiguration", equalTo(configuration));
    }

    private static ValidatableResponse assertInvalid(ValidatableResponse response) {
        return response.statusCode(400).body("__type", containsString("InvalidParameterException"));
    }

    private ValidatableResponse create(String settings) {
        return call("CreateUserPool", "{\"PoolName\": \"kept\"" + (settings.isEmpty() ? "" : ", " + settings) + "}");
    }

    private ValidatableResponse update(String pool, String settings) {
        return call("UpdateUserPool", "{\"UserPoolId\": \"" + pool + "\", " + settings + "}");
    }

    private ValidatableResponse call(String action, String body) {
        return given().header("Authorization", auth(account, "cognito-idp"))
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action).body(body).post("/").then();
    }
}
