package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class KmsKeyCfnIntegrationTest {
    @TestHTTPResource
    URI endpoint;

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

    @FunctionalInterface
    private interface StackBody {
        void run(CloudFormationClient cfn, KmsClient kms) throws Exception;
    }

    /** Runs {@code body} with CloudFormation and KMS clients, then deletes {@code stack} and waits until it is gone. */
    private void withStack(String stack, StackBody body) throws Exception {
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
        try (CloudFormationClient cfn = CloudFormationClient.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1).credentialsProvider(credentials).build();
                KmsClient kms = KmsClient.builder().endpointOverride(endpoint)
                        .region(Region.US_EAST_1).credentialsProvider(credentials).build()) {
            try {
                body.run(cfn, kms);
            } finally {
                cfn.deleteStack(request -> request.stackName(stack));
                CfnStackWaits.awaitStackDeleted(stack);
            }
        }
    }

    /** The Properties of the template's one resource, the AWS::KMS::Key "Key". */
    private static ObjectNode keyProperties(ObjectNode template) {
        ObjectNode key = template.putObject("Resources").putObject("Key");
        key.put("Type", "AWS::KMS::Key");
        return key.putObject("Properties");
    }

    private static String physicalId(CloudFormationClient cfn, String stack, String logicalId) {
        return cfn.describeStackResource(request -> request.stackName(stack).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sdkFailedLaterResourceRestoresKeySettings(boolean initiallyEnabled) throws Exception {
        String stack = "kms-update-rollback-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode template = mapper.createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        ObjectNode key = resources.putObject("Key");
        key.put("Type", "AWS::KMS::Key");
        ObjectNode properties = key.putObject("Properties");
        properties.put("Enabled", initiallyEnabled);
        properties.put("Description", "before");
        // A policy with no statement keeps its caller out of PutKeyPolicy, which the lockout safety check refuses.
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").putArray("Statement");
        properties.putArray("Tags").addObject().put("Key", "original").put("Value", "before");
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            String id = physicalId(cfn, stack, "Key");
            String policy = kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy();
            properties.put("Enabled", !initiallyEnabled);
            properties.put("Description", "after");
            properties.putObject("KeyPolicy").put("Id", "changed").putArray("Statement");
            properties.putArray("Tags").addObject().put("Key", "added").put("Value", "after");
            if (!initiallyEnabled) {
                properties.put("EnableKeyRotation", true);
            }
            ObjectNode failure = resources.putObject("Failure");
            failure.put("Type", "AWS::KMS::Alias");
            failure.put("DependsOn", "Key");
            failure.putObject("Properties").put("AliasName", "alias/" + stack)
                    .put("TargetKeyId", "missing-" + stack);
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            assertEquals(id, physicalId(cfn, stack, "Key"));
            assertEquals(initiallyEnabled, kms.describeKey(request -> request.keyId(id)).keyMetadata().enabled());
            assertEquals("before", kms.describeKey(request -> request.keyId(id)).keyMetadata().description());
            assertEquals(policy, kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            assertFalse(kms.getKeyRotationStatus(request -> request.keyId(id)).keyRotationEnabled());
            assertEquals(1, kms.listResourceTags(request -> request.keyId(id)).tags().size());
            assertEquals("original", kms.listResourceTags(request -> request.keyId(id)).tags().getFirst().tagKey());
            assertEquals("before", kms.listResourceTags(request -> request.keyId(id)).tags().getFirst().tagValue());
        });
    }

    @Test
    void sdkFailedRotationRestoresEarlierKeyMutations() throws Exception {
        String stack = "kms-partial-rollback-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode template = mapper.createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("Description", "before");
        properties.put("KeySpec", "HMAC_256");
        properties.put("KeyUsage", "GENERATE_VERIFY_MAC");
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            String id = physicalId(cfn, stack, "Key");
            properties.put("Description", "after");
            properties.put("EnableKeyRotation", true);
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            assertEquals("before", kms.describeKey(request -> request.keyId(id)).keyMetadata().description());
            assertTrue(kms.describeKey(request -> request.keyId(id)).keyMetadata().enabled());
        });
    }

    /**
     * A KMS key pending deletion accepts no mutable write, so a stack update of it fails and rolls back with the
     * key's policy and tags as they were (restored from fork commit 93677963; the CloudFormation-surfaced reason is the
     * handler's NotFound, as measured).
     */
    @ParameterizedTest
    @CsvSource({"false, PendingDeletion", "true, PendingDeletion", "false, PendingReplicaDeletion"})
    void sdkPendingDeletionUpdatePreservesPolicyAndTags(boolean includeTags, String pending) throws Exception {
        String stack = "kms-pending-update-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode template = mapper.createObjectNode();
        ObjectNode properties = keyProperties(template);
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
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            String id = physicalId(cfn, stack, "Key");
            if (replicated) {
                kms.replicateKey(request -> request.keyId(id).replicaRegion("us-west-2"));
            }
            kms.scheduleKeyDeletion(request -> request.keyId(id).pendingWindowInDays(7));
            properties.put("KeyPolicy", originalPolicy.replace("original", "updated"));
            if (includeTags) {
                properties.putArray("Tags").addObject().put("Key", "state").put("Value", "updated");
            }
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            assertTrue(cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .anyMatch(event -> "Key".equals(event.logicalResourceId())
                            && "UPDATE_FAILED".equals(event.resourceStatusAsString())
                            && event.resourceStatusReason() != null
                            && event.resourceStatusReason().contains("Resource of type 'AWS::KMS::Key' with identifier '"
                                    + id + "' was not found.")));
            assertEquals(originalPolicy, kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            assertEquals(pending, kms.describeKey(request -> request.keyId(id)).keyMetadata().keyStateAsString());
            assertEquals(id, physicalId(cfn, stack, "Key"));
            if (includeTags) {
                assertEquals("original", kms.listResourceTags(request -> request.keyId(id))
                        .tags().getFirst().tagValue());
            } else {
                assertTrue(kms.listResourceTags(request -> request.keyId(id)).tags().isEmpty());
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sdkReconcilesRotationOnCreateUpdateAndRemoval(boolean initiallyEnabled) throws Exception {
        String stack = "kms-rotation-" + Long.toString(System.nanoTime(), 36);
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("EnableKeyRotation", initiallyEnabled);
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            String id = physicalId(cfn, stack, "Key");
            assertEquals(initiallyEnabled, kms.getKeyRotationStatus(request -> request.keyId(id)).keyRotationEnabled());
            for (boolean enabled : new boolean[]{!initiallyEnabled, initiallyEnabled, true}) {
                properties.put("EnableKeyRotation", enabled);
                properties.put("Description", "rotation-" + System.nanoTime());
                cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
                assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
                assertEquals(enabled, kms.getKeyRotationStatus(request -> request.keyId(id)).keyRotationEnabled());
                assertEquals(id, physicalId(cfn, stack, "Key"));
            }
            properties.remove("EnableKeyRotation");
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            assertFalse(kms.getKeyRotationStatus(request -> request.keyId(id)).keyRotationEnabled());
        });
    }

    @Test
    void sdkAppliesTheRotationPeriodAndSchedulesARemovedKeyForDeletionAfterThePendingWindow() throws Exception {
        String stack = "kms-rotation-period-" + Long.toString(System.nanoTime(), 36);
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("EnableKeyRotation", true).put("RotationPeriodInDays", 100).put("PendingWindowInDays", 9);
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
            String id = physicalId(cfn, stack, "Key");
            assertEquals(100, kms.getKeyRotationStatus(request -> request.keyId(id)).rotationPeriodInDays());

            properties.put("RotationPeriodInDays", 200);
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE");
            assertEquals(200, kms.getKeyRotationStatus(request -> request.keyId(id)).rotationPeriodInDays());

            properties.remove("RotationPeriodInDays");
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE");
            assertEquals(365, kms.getKeyRotationStatus(request -> request.keyId(id)).rotationPeriodInDays());

            cfn.deleteStack(request -> request.stackName(stack));
            CfnStackWaits.awaitStackDeleted(stack);
            KeyMetadata removed = kms.describeKey(request -> request.keyId(id)).keyMetadata();
            assertEquals("PendingDeletion", removed.keyStateAsString());
            long days = Duration.between(Instant.now(), removed.deletionDate().plusSeconds(3600)).toDays();
            assertEquals(9, days);
        });
    }

    @Test
    void sdkReadsResolvedStringPolicyAsJsonDocumentAfterCreateAndUpdate() throws Exception {
        String stack = "kms-text-policy-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"${AWS::StackName}\"}";
        ObjectNode template = mapper.createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").put("Fn::Sub", policy);
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE").status());
            String id = physicalId(cfn, stack, "Key");
            String expected = policy.replace("${AWS::StackName}", stack);
            assertEquals(expected, kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            String updated = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"updated\"}";
            properties.put("KeyPolicy", updated);
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE").status());
            assertEquals(id, physicalId(cfn, stack, "Key"));
            assertEquals(updated, kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
        });
    }

    @Test
    void sdkUpdatesKeyWithRetainedOverrideAndMutableTags() throws Exception {
        String stack = "kms-override-tags-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"${AWS::StackName}\"}";
        ObjectNode template = mapper.createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").put("Fn::Sub", policy);
        properties.putArray("Tags").addObject().put("Key", "floci:override-id").put("Value", stack);
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE").status());
            String id = physicalId(cfn, stack, "Key");
            String expected = policy.replace("${AWS::StackName}", stack);
            assertEquals(expected, kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            String updated = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"updated\"}";
            properties.put("KeyPolicy", updated);
            properties.withArray("Tags").addObject().put("Key", "mutable").put("Value", "updated");
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE").status());
            assertEquals(id, physicalId(cfn, stack, "Key"));
            assertEquals(updated, kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            assertEquals(stack, id);
            assertEquals(1, kms.listResourceTags(request -> request.keyId(id)).tags().size());
            assertEquals("mutable", kms.listResourceTags(request -> request.keyId(id)).tags().getFirst().tagKey());
        });
    }

    @Test
    void sdkRemovingEnabledRestoresUsableKeyWithoutReplacement() throws Exception {
        String stack = "kms-enabled-removal-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode template = mapper.createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("Enabled", false);
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE").status());
            String id = physicalId(cfn, stack, "Key");
            assertFalse(kms.describeKey(request -> request.keyId(id)).keyMetadata().enabled());
            properties.remove("Enabled");
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE").status());
            assertEquals(id, physicalId(cfn, stack, "Key"));
            assertTrue(kms.describeKey(request -> request.keyId(id)).keyMetadata().enabled());
            SdkBytes message = SdkBytes.fromUtf8String("restored key");
            SdkBytes encrypted = kms.encrypt(request -> request.keyId(id).plaintext(message)).ciphertextBlob();
            assertEquals(message, kms.decrypt(request -> request.ciphertextBlob(encrypted)).plaintext());
        });
    }

    @Test
    void sdkRemovingPolicyRestoresAccountDefaultWithoutReplacement() throws Exception {
        String stack = "kms-policy-removal-" + Long.toString(System.nanoTime(), 36);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode template = mapper.createObjectNode();
        ObjectNode properties = keyProperties(template);
        properties.put("BypassPolicyLockoutSafetyCheck", true);
        properties.putObject("KeyPolicy").putArray("Statement");
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE").status());
            String id = physicalId(cfn, stack, "Key");
            assertEquals("{\"Statement\":[]}", kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            properties.remove("KeyPolicy");
            cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE").status());
            assertEquals(id, physicalId(cfn, stack, "Key"));
            JsonNode restored = mapper.readTree(kms.getKeyPolicy(request -> request.keyId(id).policyName("default")).policy());
            assertEquals("2012-10-17", restored.path("Version").asString());
            assertEquals("Allow", restored.path("Statement").get(0).path("Effect").asString());
            assertEquals("kms:*", restored.path("Statement").get(0).path("Action").asString());
            assertTrue(restored.path("Statement").get(0).path("Principal").path("AWS").asString().endsWith(":root"));
            SdkBytes message = SdkBytes.fromUtf8String("restored key");
            SdkBytes encrypted = kms.encrypt(request -> request.keyId(id).plaintext(message)).ciphertextBlob();
            assertEquals(message, kms.decrypt(request -> request.ciphertextBlob(encrypted)).plaintext());
        });
    }

    @Test
    void sdkCreatesUsablePurposeKeysAndUpdatesWithoutReplacingThem() throws Exception {
        String stack = "kms-purpose-keys-" + Long.toString(System.nanoTime(), 36);
        withStack(stack, (cfn, kms) -> {
            cfn.createStack(request -> request.stackName(stack).templateBody(template("before")));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE").status());
            String signing = physicalId(cfn, stack, "SigningKey");
            String encryption = physicalId(cfn, stack, "EncryptionKey");
            assertEquals(KeySpec.RSA_2048, kms.describeKey(request -> request.keyId(signing)).keyMetadata().keySpec());
            assertEquals(KeyUsageType.SIGN_VERIFY,
                    kms.describeKey(request -> request.keyId(signing)).keyMetadata().keyUsage());
            SdkBytes message = SdkBytes.fromUtf8String("aggregate");
            SdkBytes signature = kms.sign(request -> request.keyId(signing).message(message)
                    .signingAlgorithm(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_256)).signature();
            SdkBytes ciphertext = kms.encrypt(request -> request.keyId(encryption).plaintext(message)).ciphertextBlob();
            cfn.updateStack(request -> request.stackName(stack).templateBody(template("after")));
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE").status());
            assertEquals(signing, physicalId(cfn, stack, "SigningKey"));
            assertEquals(encryption, physicalId(cfn, stack, "EncryptionKey"));
            assertEquals("after", kms.describeKey(request -> request.keyId(signing)).keyMetadata().description());
            assertTrue(kms.verify(request -> request.keyId(signing).message(message).signature(signature)
                    .signingAlgorithm(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_256)).signatureValid());
            assertEquals(message, kms.decrypt(request -> request.ciphertextBlob(ciphertext)).plaintext());
            assertFalse(kms.getKeyPolicy(request -> request.keyId(signing).policyName("default"))
                    .policy().contains("Fn::Sub"));
        });
    }
}
