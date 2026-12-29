package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetKeyRotationStatusResponse;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;
import software.amazon.awssdk.services.kms.model.Tag;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class KmsKeyCfnIntegrationTest {
    private static final String STACK = "kms-keys";
    private static final String NAMED_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"${AWS::StackName}\"}";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());
    private final KmsClient kms = account.client(KmsClient.builder());
    /** A stack with one key, "Key", whose properties each test sets. */
    private final ObjectNode template = MAPPER.createObjectNode();
    private final ObjectNode resources = template.putObject("Resources");
    private final ObjectNode properties = resources.putObject("Key").put("Type", "AWS::KMS::Key")
            .putObject("Properties");

    private static String template(String description) {
        return """
                {"Resources":{
                  "EncryptionKey":{"Type":"AWS::KMS::Key","Properties":{
                    "KeySpec":"SYMMETRIC_DEFAULT","KeyUsage":"ENCRYPT_DECRYPT"}},
                  "SigningKey":{"Type":"AWS::KMS::Key","Properties":{
                    "KeySpec":"RSA_2048","KeyUsage":"SIGN_VERIFY","Description":"%s",
                    "KeyPolicy":{"Version":"2012-10-17","Statement":[{
                      "Effect":"Allow","Action":"kms:*","Resource":"*",
                      "Principal":{"AWS":{"Fn::Sub":"arn:${AWS::Partition}:iam::${AWS::AccountId}:root"}}}]}
                  }}
                }}
                """.formatted(description);
    }

    /** Creates the stack and returns the ID of its key. */
    private String create() {
        CfnStackWaits.createStack(cfn, STACK, template.toString(), "CREATE_COMPLETE");
        return physicalId("Key");
    }

    private void update(String status) {
        CfnStackWaits.updateStack(cfn, STACK, template.toString(), status);
    }

    private String physicalId(String logicalId) {
        return cfn.describeStackResource(request -> request.stackName(STACK).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private KeyMetadata key(String id) {
        return kms.describeKey(request -> request.keyId(id)).keyMetadata();
    }

    private String policy(String id) {
        return kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy();
    }

    private GetKeyRotationStatusResponse rotation(String id) {
        return kms.getKeyRotationStatus(request -> request.keyId(id));
    }

    private List<Tag> tags(String id) {
        return kms.listResourceTags(request -> request.keyId(id)).tags();
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().tagKey(key).tagValue(value).build();
    }

    private void assertEncrypts(String id) {
        SdkBytes message = SdkBytes.fromUtf8String("restored key");
        SdkBytes encrypted = kms.encrypt(request -> request.keyId(id).plaintext(message)).ciphertextBlob();
        assertEquals(message, kms.decrypt(request -> request.ciphertextBlob(encrypted)).plaintext());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sdkFailedLaterResourceRestoresKeySettings(boolean initiallyEnabled) {
        properties.put("Enabled", initiallyEnabled);
        properties.put("Description", "before");
        // A policy with no statement keeps its caller out of PutKeyPolicy, which the lockout safety check refuses.
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").putArray("Statement");
        properties.putArray("Tags").addObject().put("Key", "original").put("Value", "before");
        String id = create();
        String policy = policy(id);
        properties.put("Enabled", !initiallyEnabled);
        properties.put("Description", "after");
        properties.putObject("KeyPolicy").put("Id", "changed").putArray("Statement");
        properties.putArray("Tags").addObject().put("Key", "added").put("Value", "after");
        if (!initiallyEnabled) {
            properties.put("EnableKeyRotation", true);
        }
        resources.putObject("Failure").put("Type", "AWS::KMS::Alias").put("DependsOn", "Key").putObject("Properties")
                .put("AliasName", "alias/failure").put("TargetKeyId", "missing");
        update("UPDATE_ROLLBACK_COMPLETE");
        assertEquals(id, physicalId("Key"));
        assertEquals(initiallyEnabled, key(id).enabled());
        assertEquals("before", key(id).description());
        assertEquals(policy, policy(id));
        assertFalse(rotation(id).keyRotationEnabled());
        assertEquals(List.of(tag("original", "before")), tags(id));
    }

    @Test
    void sdkFailedRotationRestoresEarlierKeyMutations() {
        properties.put("Description", "before");
        properties.put("KeySpec", "HMAC_256");
        properties.put("KeyUsage", "GENERATE_VERIFY_MAC");
        String id = create();
        properties.put("Description", "after");
        properties.put("EnableKeyRotation", true);
        update("UPDATE_ROLLBACK_COMPLETE");
        assertEquals("before", key(id).description());
        assertTrue(key(id).enabled());
    }

    /**
     * A key pending deletion accepts no write, so an update of its stack fails and leaves the key's policy and tags as
     * they were. The reason is the resource handler's NotFound.
     */
    @ParameterizedTest
    @CsvSource({"false, PendingDeletion", "true, PendingDeletion", "false, PendingReplicaDeletion"})
    void sdkPendingDeletionUpdatePreservesPolicyAndTags(boolean includeTags, String pending) {
        String originalPolicy = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"original\"}";
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.put("KeyPolicy", originalPolicy);
        boolean replicated = "PendingReplicaDeletion".equals(pending);
        if (replicated) {
            properties.put("MultiRegion", true);
        }
        if (includeTags) {
            properties.putArray("Tags").addObject().put("Key", "state").put("Value", "original");
        }
        String id = create();
        if (replicated) {
            kms.replicateKey(request -> request.keyId(id).replicaRegion("us-west-2"));
        }
        kms.scheduleKeyDeletion(request -> request.keyId(id).pendingWindowInDays(7));
        properties.put("KeyPolicy", originalPolicy.replace("original", "updated"));
        if (includeTags) {
            properties.putArray("Tags").addObject().put("Key", "state").put("Value", "updated");
        }
        update("UPDATE_ROLLBACK_COMPLETE");
        assertTrue(cfn.describeStackEvents(request -> request.stackName(STACK)).stackEvents().stream()
                .anyMatch(event -> "Key".equals(event.logicalResourceId())
                        && "UPDATE_FAILED".equals(event.resourceStatusAsString())
                        && event.resourceStatusReason() != null
                        && event.resourceStatusReason().contains("Resource of type 'AWS::KMS::Key' with identifier '"
                                + id + "' was not found.")));
        assertEquals(originalPolicy, policy(id));
        assertEquals(pending, key(id).keyStateAsString());
        assertEquals(id, physicalId("Key"));
        assertEquals(includeTags ? List.of(tag("state", "original")) : List.of(), tags(id));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sdkReconcilesRotationOnCreateUpdateAndRemoval(boolean initiallyEnabled) {
        properties.put("EnableKeyRotation", initiallyEnabled);
        String id = create();
        assertEquals(initiallyEnabled, rotation(id).keyRotationEnabled());
        for (boolean enabled : new boolean[]{!initiallyEnabled, initiallyEnabled, true}) {
            properties.put("EnableKeyRotation", enabled);
            properties.put("Description", "rotation-" + System.nanoTime());
            update("UPDATE_COMPLETE");
            assertEquals(enabled, rotation(id).keyRotationEnabled());
            assertEquals(id, physicalId("Key"));
        }
        properties.remove("EnableKeyRotation");
        update("UPDATE_COMPLETE");
        assertFalse(rotation(id).keyRotationEnabled());
    }

    @Test
    void sdkAppliesTheRotationPeriodAndSchedulesARemovedKeyForDeletionAfterThePendingWindow() {
        properties.put("EnableKeyRotation", true).put("RotationPeriodInDays", 100).put("PendingWindowInDays", 9);
        String id = create();
        assertEquals(100, rotation(id).rotationPeriodInDays());

        properties.put("RotationPeriodInDays", 200);
        update("UPDATE_COMPLETE");
        assertEquals(200, rotation(id).rotationPeriodInDays());

        properties.remove("RotationPeriodInDays");
        update("UPDATE_COMPLETE");
        assertEquals(365, rotation(id).rotationPeriodInDays());

        CfnStackWaits.deleteStack(cfn, STACK);
        KeyMetadata removed = key(id);
        assertEquals("PendingDeletion", removed.keyStateAsString());
        assertEquals(9, Duration.between(Instant.now(), removed.deletionDate().plusSeconds(3600)).toDays());
    }

    @Test
    void sdkReadsResolvedStringPolicyAsJsonDocumentAfterCreateAndUpdate() {
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").put("Fn::Sub", NAMED_POLICY);
        String id = create();
        assertEquals(NAMED_POLICY.replace("${AWS::StackName}", STACK), policy(id));
        String updated = NAMED_POLICY.replace("${AWS::StackName}", "updated");
        properties.put("KeyPolicy", updated);
        update("UPDATE_COMPLETE");
        assertEquals(id, physicalId("Key"));
        assertEquals(updated, policy(id));
    }

    @Test
    void sdkUpdatesKeyWithRetainedOverrideAndMutableTags() {
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").put("Fn::Sub", NAMED_POLICY);
        properties.putArray("Tags").addObject().put("Key", "floci:override-id").put("Value", STACK);
        String id = create();
        assertEquals(NAMED_POLICY.replace("${AWS::StackName}", STACK), policy(id));
        String updated = NAMED_POLICY.replace("${AWS::StackName}", "updated");
        properties.put("KeyPolicy", updated);
        properties.withArray("Tags").addObject().put("Key", "mutable").put("Value", "updated");
        update("UPDATE_COMPLETE");
        assertEquals(id, physicalId("Key"));
        assertEquals(updated, policy(id));
        assertEquals(STACK, id);
        assertEquals(List.of(tag("mutable", "updated")), tags(id));
    }

    @Test
    void sdkRemovingEnabledRestoresUsableKeyWithoutReplacement() {
        properties.put("Enabled", false);
        String id = create();
        assertFalse(key(id).enabled());
        properties.remove("Enabled");
        update("UPDATE_COMPLETE");
        assertEquals(id, physicalId("Key"));
        assertTrue(key(id).enabled());
        assertEncrypts(id);
    }

    @Test
    void sdkRemovingPolicyRestoresAccountDefaultWithoutReplacement() {
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").putArray("Statement");
        String id = create();
        assertEquals("{\"Statement\":[]}", policy(id));
        properties.remove("KeyPolicy");
        update("UPDATE_COMPLETE");
        assertEquals(id, physicalId("Key"));
        JsonNode restored = MAPPER.readTree(policy(id));
        assertEquals("2012-10-17", restored.path("Version").asString());
        assertEquals("Allow", restored.path("Statement").get(0).path("Effect").asString());
        assertEquals("kms:*", restored.path("Statement").get(0).path("Action").asString());
        assertTrue(restored.path("Statement").get(0).path("Principal").path("AWS").asString().endsWith(":root"));
        assertEncrypts(id);
    }

    @Test
    void sdkCreatesUsablePurposeKeysAndUpdatesWithoutReplacingThem() {
        CfnStackWaits.createStack(cfn, STACK, template("before"), "CREATE_COMPLETE");
        String signing = physicalId("SigningKey");
        String encryption = physicalId("EncryptionKey");
        assertEquals(KeySpec.RSA_2048, key(signing).keySpec());
        assertEquals(KeyUsageType.SIGN_VERIFY, key(signing).keyUsage());
        SdkBytes message = SdkBytes.fromUtf8String("aggregate");
        SdkBytes signature = kms.sign(request -> request.keyId(signing).message(message)
                .signingAlgorithm(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_256)).signature();
        SdkBytes ciphertext = kms.encrypt(request -> request.keyId(encryption).plaintext(message)).ciphertextBlob();
        CfnStackWaits.updateStack(cfn, STACK, template("after"), "UPDATE_COMPLETE");
        assertEquals(signing, physicalId("SigningKey"));
        assertEquals(encryption, physicalId("EncryptionKey"));
        assertEquals("after", key(signing).description());
        assertTrue(kms.verify(request -> request.keyId(signing).message(message).signature(signature)
                .signingAlgorithm(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_256)).signatureValid());
        assertEquals(message, kms.decrypt(request -> request.ciphertextBlob(ciphertext)).plaintext());
        assertFalse(policy(signing).contains("Fn::Sub"));
    }
}
