package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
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
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    private final String user = uniqueName("memory-");
    private String caller;
    private String key;

    @BeforeEach
    void open() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        try (KmsClient kms = kms()) {
            key = kms.createKey().keyMetadata().arn();
        }
    }

    // Catches: a permission of the guide's policy that is not asked for, or asked for with another service's
    // kms:ViaService, or a refused request that leaves a memory.
    @Test
    void aMemoryUnderAKeyNeedsThePermissionsTheGuideLists() {
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(create(key), missing);
        }
        String guide = statement("Allow", List.of("kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey",
                "kms:GenerateDataKey", "kms:GenerateDataKeyWithoutPlaintext", "kms:ReEncrypt*"), "*");
        allow(through(guide, "bedrock-agentcore.us-west-2.amazonaws.com"));
        assertRefused(create(key), NEEDED.getFirst());
        allow(through(guide, "bedrock-agentcore.us-east-1.amazonaws.com"));
        create(key).statusCode(202).body("memory.encryptionKeyArn", equalTo(key));
    }

    // Catches: a key's own policy, or its state, passed over because the caller's policies allow everything; and a
    // state told to a caller who may not use the key.
    @Test
    void aKeyThatRefusesTheGrantIsAnsweredAlikeWhateverTheReason() {
        allow(statement("Allow", "kms:*", "*"));
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(key));
            assertRefused(create(key), NEEDED.getFirst());
            allow();
            assertRefused(create(key), NEEDED.getFirst());
            kms.enableKey(enable -> enable.keyId(key));
            assertRefused(create(key), NEEDED.getFirst());

            allow(statement("Allow", "kms:*", "*"));
            kms.putKeyPolicy(put -> put.keyId(key).policyName("default").policy(policyOf("""
                    {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                    {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":"kms:GenerateDataKey",
                     "Resource":"*"}""".formatted(account, account, user))));
            assertRefused(create(key), "kms:GenerateDataKey");
        }
    }

    // Catches: a permission on a key asked for where the request names none.
    @Test
    void aMemoryWithoutAKeyNeedsNoPermissionOnOne() {
        allow();
        create(null).statusCode(202);
    }

    private void assertRefused(ValidatableResponse response, String missing) {
        response.statusCode(400).header("X-Amzn-Errortype", "ValidationException")
                .body("message", equalTo("Validation failed during CreateMemory: Provided encryption key " + key
                        + " is missing required " + missing + " permission."));
        given().header("Authorization", auth(account, "bedrock-agentcore")).contentType("application/json").body("{}")
                .post("/memories/").then().statusCode(200).body("memories", hasSize(0));
    }

    private ValidatableResponse create(String encryptionKeyArn) {
        return given().header("Authorization", auth(caller, "bedrock-agentcore")).contentType("application/json")
                .body("{\"name\": \"notes\", \"eventExpiryDuration\": 7" + (encryptionKeyArn == null ? "}"
                        : ", \"encryptionKeyArn\": \"" + encryptionKeyArn + "\"}"))
                .post("/memories/create").then();
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    /** {@code statement} for a request that comes through the service {@code endpoint} alone. */
    private static String through(String statement, String endpoint) {
        return statement.substring(0, statement.lastIndexOf('}')) + """
                ,"Condition":{"StringEquals":{"kms:ViaService":"%s"}}}""".formatted(endpoint);
    }

    /** Gives the calling user AgentCore's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "bedrock-agentcore:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "memory",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
