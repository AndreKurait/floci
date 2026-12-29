package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.services.verifiedpermissions.model.PolicyStore;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.createKey;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.kms;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.store;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/** The customer managed key of a policy store with IAM enforcement off: which keys Verified Permissions can use. */
@QuarkusTest
class VerifiedPermissionsKeyIntegrationTest {

    @Inject
    VerifiedPermissionsKeys keys;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(800000000000L, 809999999999L));

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // Catches: a policy store under a key AWS KMS encrypts nothing with. "Reasons might include the key being disabled,
    // the key has an unsupported EncryptionAlgorithm, or the key has an unsupported KeyUsage type."
    @Test
    void aKeyThatCannotEncryptAPolicyStoreIsRefused() {
        String disabled = createKey(account);
        String leaving = createKey(account);
        String asymmetric;
        String hmac;
        String elsewhere;
        try (KmsClient kms = kms(account);
             KmsClient west = AwsTestClients.create(KmsClient.builder(), account, Region.US_WEST_2)) {
            kms.disableKey(disable -> disable.keyId(disabled));
            kms.scheduleKeyDeletion(schedule -> schedule.keyId(leaving).pendingWindowInDays(7));
            asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            hmac = kms.createKey(create -> create.keySpec(KeySpec.HMAC_256)
                    .keyUsage(KeyUsageType.GENERATE_VERIFY_MAC)).keyMetadata().arn();
            elsewhere = west.createKey().keyMetadata().arn();
        }
        for (String key : List.of(disabled, leaving, asymmetric, hmac)) {
            assertRefused(call("CreatePolicyStore", store(key, "")), "ValidationException",
                    "Configured AWS KMS key does not have a valid configuration");
        }
        for (String key : List.of("alias/none", elsewhere, "11111111-2222-3333-4444-555555555555")) {
            assertRefused(call("CreatePolicyStore", store(key, "")), "AccessDeniedException",
                    "Service or caller is not authorized to use the provided AWS KMS key, because the resource does not "
                            + "exist in this Region, no resource-based policies allow access, or a resource-based policy "
                            + "explicitly denies access");
        }
        call("ListPolicyStores", "{}").statusCode(200).body("policyStores", hasSize(0));
    }

    // Catches: a policy store that keeps the alias its key was named by, or loses the pairs of its encryption context,
    // and one whose request says itself which policy store it is for.
    @Test
    void aPolicyStoreKeepsItsKeyAndThePairsOfItsEncryptionContext() {
        String key = createKey(account);
        String alias = "alias/" + uniqueName("policies-");
        try (KmsClient kms = kms(account)) {
            kms.createAlias(create -> create.aliasName(alias).targetKeyId(key));
        }
        String created = call("CreatePolicyStore", store(alias, "\"policy_owner\": \"Tim\"")).statusCode(200)
                .extract().path("policyStoreId");
        call("GetPolicyStore", on(created)).statusCode(200)
                .body("encryptionState.kmsEncryptionState.key", equalTo(key))
                .body("encryptionState.kmsEncryptionState.encryptionContext", equalTo(Map.of("policy_owner", "Tim")));
        for (String reserved : List.of("aws:verifiedpermissions:policy-store-arn",
                "AWS:verifiedpermissions:policy-store-arn")) {
            assertRefused(call("CreatePolicyStore", store(key, "\"" + reserved + "\": \"other\"")),
                    "ValidationException",
                    "encryptionContext must not contain aws:verifiedpermissions:policy-store-arn.");
        }
    }

    // Catches: a policy store kept from before such a pair was refused, closed with a server error for good.
    @Test
    void aStoreKeptWithAPairOfVerifiedPermissionsOwnStaysOpen() {
        String arn = "arn:aws:verifiedpermissions::" + account + ":policy-store/PSolder0000000000000001";
        PolicyStore older = new PolicyStore("PSolder0000000000000001", arn, "OFF", "DISABLED", null, createKey(account),
                Map.of("policy_owner", "Tim", "aws:verifiedpermissions:policy-store-arn", "other",
                        "AWS:VerifiedPermissions:policy-store-arn", "other"), Map.of(), null, null, null,
                Instant.EPOCH, Instant.EPOCH);
        assertDoesNotThrow(() -> keys.require("ListPolicies", null, older, Region.US_EAST_1.id()));
    }

    // Catches: what is in a policy store read under a key that is not enabled, and a store that can no longer be seen or
    // deleted for it.
    @Test
    void whatIsInsideAPolicyStoreStaysClosedWhileItsKeyIsNotEnabled() {
        String key = createKey(account);
        String created = call("CreatePolicyStore", store(key, "")).statusCode(200).extract().path("policyStoreId");
        try (KmsClient kms = kms(account)) {
            kms.disableKey(disable -> disable.keyId(key));
            assertRefused(call("ListPolicies", on(created)), "ValidationException",
                    "Configured AWS KMS key does not have a valid configuration");
            kms.enableKey(enable -> enable.keyId(key));
            call("ListPolicies", on(created)).statusCode(200);
            kms.scheduleKeyDeletion(schedule -> schedule.keyId(key).pendingWindowInDays(7));
        }
        assertRefused(call("ListPolicies", on(created)), "ValidationException",
                "Configured AWS KMS key does not have a valid configuration");
        call("GetPolicyStore", on(created)).statusCode(200);
        call("DeletePolicyStore", on(created)).statusCode(200);
        call("ListPolicyStores", "{}").statusCode(200).body("policyStores", hasSize(0));
    }

    private static void assertRefused(ValidatableResponse response, String error, String message) {
        response.statusCode(400).body("__type", containsString(error)).body("message", equalTo(message));
    }

    private static String on(String store) {
        return "{\"policyStoreId\": \"" + store + "\"}";
    }

    private ValidatableResponse call(String action, String body) {
        return VerifiedPermissionsKeyFixture.call(RestAssured.port, auth(account, "verifiedpermissions"), action, body);
    }
}
