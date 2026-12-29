package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * "You need to add the following policy to the IAM user or role that you are using to setup memory"
 * (https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/storage-encryption.html). With IAM enforcement on, a
 * memory whose creator may not use its key is refused, and nothing of it is kept.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockAgentCoreMemoryKeyIamIntegrationTest {

    private static final List<String> NEEDED = List.of("kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey",
            "kms:GenerateDataKey", "kms:GenerateDataKeyWithoutPlaintext", "kms:ReEncryptFrom", "kms:ReEncryptTo");

    @RegisterExtension
    final KeyCaller caller = new KeyCaller("bedrock-agentcore:*");

    private String key;

    @BeforeEach
    void open() {
        key = caller.key();
    }

    // Catches: a permission of the guide's policy that is not asked for, or asked for with another service's
    // kms:ViaService, or a refused request that leaves a memory.
    @Test
    void aMemoryUnderAKeyNeedsThePermissionsTheGuideLists() {
        for (String missing : NEEDED) {
            caller.allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(create(key), missing);
        }
        String guide = statement("Allow", List.of("kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey",
                "kms:GenerateDataKey", "kms:GenerateDataKeyWithoutPlaintext", "kms:ReEncrypt*"), "*");
        caller.allow(through(guide, "bedrock-agentcore.us-west-2.amazonaws.com"));
        assertRefused(create(key), NEEDED.getFirst());
        caller.allow(through(guide, "bedrock-agentcore.us-east-1.amazonaws.com"));
        create(key).statusCode(202).body("memory.encryptionKeyArn", equalTo(key));
    }

    // Catches: a key's own policy, or its state, passed over because the caller's policies allow everything; and a
    // state told to a caller who may not use the key.
    @Test
    void aKeyThatRefusesTheGrantIsAnsweredAlikeWhateverTheReason() {
        caller.allow(statement("Allow", "kms:*", "*"));
        KmsClient kms = caller.admin(KmsClient.builder());
        kms.disableKey(disable -> disable.keyId(key));
        assertRefused(create(key), NEEDED.getFirst());
        caller.allow();
        assertRefused(create(key), NEEDED.getFirst());
        kms.enableKey(enable -> enable.keyId(key));
        assertRefused(create(key), NEEDED.getFirst());

        caller.allow(statement("Allow", "kms:*", "*"));
        caller.setKeyPolicy(key, """
                {"Effect":"Deny","Principal":{"AWS":"%s"},"Action":"kms:GenerateDataKey","Resource":"*"}"""
                .formatted(caller.userArn()));
        assertRefused(create(key), "kms:GenerateDataKey");
    }

    // Catches: a permission on a key asked for where the request names none.
    @Test
    void aMemoryWithoutAKeyNeedsNoPermissionOnOne() {
        caller.allow();
        create(null).statusCode(202);
    }

    private void assertRefused(ValidatableResponse response, String missing) {
        response.statusCode(400).header("X-Amzn-Errortype", "ValidationException")
                .body("message", equalTo("Validation failed during CreateMemory: Provided encryption key " + key
                        + " is missing required " + missing + " permission."));
        given().header("Authorization", caller.rootAuth("bedrock-agentcore")).contentType("application/json")
                .body("{}").post("/memories/").then().statusCode(200).body("memories", hasSize(0));
    }

    private ValidatableResponse create(String encryptionKeyArn) {
        return given().header("Authorization", caller.auth("bedrock-agentcore")).contentType("application/json")
                .body("{\"name\": \"notes\", \"eventExpiryDuration\": 7" + (encryptionKeyArn == null ? "}"
                        : ", \"encryptionKeyArn\": \"" + encryptionKeyArn + "\"}"))
                .post("/memories/create").then();
    }

    /** {@code statement} for a request that comes through the service {@code endpoint} alone. */
    private static String through(String statement, String endpoint) {
        return statement.substring(0, statement.lastIndexOf('}')) + """
                ,"Condition":{"StringEquals":{"kms:ViaService":"%s"}}}""".formatted(endpoint);
    }
}
