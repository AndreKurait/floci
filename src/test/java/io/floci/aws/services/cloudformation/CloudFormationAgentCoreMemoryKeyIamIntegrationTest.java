package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key of a stack's AgentCore memory is used as who the stack acts as: its service role, or the
 * caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAgentCoreMemoryKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWN = allow("bedrock-agentcore:*");
    private static final List<String> NEEDED = List.of("kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey",
            "kms:GenerateDataKey", "kms:GenerateDataKeyWithoutPlaintext", "kms:ReEncryptFrom", "kms:ReEncryptTo");

    // Catches: a stack that makes a memory under a key neither its role nor its caller may use.
    @Test
    void aStacksMemoryUnderAKeyNeedsTheRightToUseTheKey() {
        String key = createKey();
        createAs(caller(STACKS_ONLY, OWN), memory("notes", key, 30), null);
        assertCreateFailed(key, "kms:CreateGrant");
        createAs(caller(STACKS_ONLY, OWN, statement("Allow", NEEDED.subList(0, 6), key)), memory("notes", key, 30),
                null);
        assertCreateFailed(key, "kms:ReEncryptTo");
        createAs(root, memory("notes", key, 30), serviceRole("memory", OWN));
        assertCreateFailed(key, "kms:CreateGrant");

        createAs(root, memory("notes", key, 30), serviceRole("memory-key",
                String.join(",", OWN, statement("Allow", NEEDED, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(List.of("notes"), memories());
        deleteStack(root);
    }

    // Catches: an update that asks for the key of a memory it keeps, or that loses the memory whose replacement
    // can't use the key.
    @Test
    void anUpdateNeedsTheKeyOnlyForANewMemory() {
        String key = createKey();
        deploy("CreateStack", root, memory("notes", key, 30), "CREATE_COMPLETE");
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(key));
            deploy("UpdateStack", caller(STACKS_ONLY, OWN), memory("notes", key, 60), "UPDATE_COMPLETE");

            deploy("UpdateStack", root, memory("records", key, 60), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(reason(), containsString(refusal(key, "kms:CreateGrant")));
            assertEquals(List.of("notes"), memories());

            kms.enableKey(enable -> enable.keyId(key));
        }
        deploy("UpdateStack", root, memory("records", key, 60), "UPDATE_COMPLETE");
        assertEquals(List.of("records"), memories());
        deleteStack(root);
    }

    private void assertCreateFailed(String key, String missing) {
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString(refusal(key, missing)));
        assertEquals(List.of(), memories());
        deleteStack(root);
    }

    private static String refusal(String key, String missing) {
        return "Provided encryption key " + key + " is missing required " + missing + " permission.";
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private String createKey() {
        try (KmsClient kms = kms()) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    private static String memory(String name, String key, int expiryDays) {
        return resource("AWS::BedrockAgentCore::Memory", """
                "Name": "%s", "EventExpiryDuration": %d, "EncryptionKeyArn": "%s\"""".formatted(name, expiryDays, key));
    }

    /** The name of each memory of the account, which its id begins with. */
    private List<String> memories() {
        List<String> ids = given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .contentType("application/json").body("{}").post("/memories/").then().statusCode(200)
                .extract().path("memories.id");
        return ids.stream().map(id -> id.substring(0, id.lastIndexOf('-'))).toList();
    }
}
