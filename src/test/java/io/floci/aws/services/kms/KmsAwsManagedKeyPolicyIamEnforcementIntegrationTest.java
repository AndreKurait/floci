package io.floci.aws.services.kms;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An AWS managed key's key policy is the one AWS writes: the statement the KMS developer guide gives an AWS managed
 * key, which lets every principal of the account use the key through the service that created it, and the statement
 * on the account the EFS user guide's whole policy of one holds, which gives the account {@code kms:Describe*},
 * {@code kms:Get*}, {@code kms:List*} and {@code kms:RevokeGrant} alone. The developer guide: "you cannot use AWS
 * managed keys in cryptographic operations directly; the service that creates them uses them on your behalf". So a
 * direct cryptographic request on {@code alias/aws/ebs} is refused whatever the caller's own policies allow, and the
 * same request made through EC2, whose endpoint the guide's table gives EBS as its ViaService name, is allowed. The
 * account's root is refused the same way, as the policy gives it no more than its metadata.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class KmsAwsManagedKeyPolicyIamEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    IamEnforcementFilter iamEnforcementFilter;

    @Inject
    KmsService kmsService;

    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String EBS_KEY = "alias/aws/ebs";
    private static final String EVERY_KMS_ACTION = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""";
    private static final String NO_KMS_ACTION = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateVolume","Resource":"*"}]}""";
    private static final String KMS_DENIED = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"ec2:CreateVolume","Resource":"*"},
              {"Effect":"Deny","Action":"kms:*","Resource":"*"}
            ]}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anAwsManagedKeysPolicyGivesItsAccountTheKeysMetadataAndItsServiceItsUse() {
        String policy = kms(ACCOUNT_ID, "GetKeyPolicy", "{\"KeyId\":\"" + ebsKey("KeyId") + "\"}").statusCode(200)
                .extract().path("Policy");
        JsonNode statements = JacksonConfig.jsonMapper().readTree(policy).path("Statement");

        assertEquals(2, statements.size());
        JsonNode use = statements.get(0);
        assertEquals("*", use.path("Principal").path("AWS").asString());
        assertEquals("ec2." + REGION + ".amazonaws.com",
                use.path("Condition").path("StringEquals").path("kms:ViaService").asString());
        assertEquals(ACCOUNT_ID, use.path("Condition").path("StringEquals").path("kms:CallerAccount").asString());
        JsonNode account = statements.get(1);
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":root", account.path("Principal").path("AWS").asString());
        assertEquals(List.of("kms:Describe*", "kms:Get*", "kms:List*", "kms:RevokeGrant"),
                account.path("Action").valueStream().map(JsonNode::asString).toList());
        assertFalse(policy.contains("\"kms:*\""), policy);
    }

    @Test
    void aDirectCryptographicRequestOnAnAwsManagedKeyIsRefusedWhateverTheCallersPoliciesAllow() {
        String caller = createUserWithPolicy("managed-direct", EVERY_KMS_ACTION);
        // The key's policy gives the account's root no direct use either, so the ciphertext comes from the service.
        ebsKey("KeyId");
        String ciphertext = Base64.getEncoder().encodeToString(inRequestContext(() ->
                kmsService.encrypt(EBS_KEY, "volume key".getBytes(StandardCharsets.UTF_8), REGION)));

        kms(ACCOUNT_ID, "Encrypt", encrypting()).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        kms(ACCOUNT_ID, "Decrypt", "{\"CiphertextBlob\":\"" + ciphertext + "\"}").statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        kms(caller, "GenerateDataKey", "{\"KeyId\":\"" + EBS_KEY + "\",\"KeySpec\":\"AES_256\"}").statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        kms(caller, "Encrypt", encrypting()).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        kms(caller, "Decrypt", "{\"CiphertextBlob\":\"" + ciphertext + "\"}").statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void theAccountStillReadsAnAwsManagedKeysMetadata() {
        String caller = createUserWithPolicy("managed-read", EVERY_KMS_ACTION);
        String keyId = ebsKey("KeyId");

        kms(caller, "DescribeKey", "{\"KeyId\":\"" + EBS_KEY + "\"}").statusCode(200)
                .body("KeyMetadata.KeyManager", equalTo("AWS"));
        kms(caller, "GetKeyPolicy", "{\"KeyId\":\"" + keyId + "\"}").statusCode(200);
        kms(caller, "GetKeyRotationStatus", "{\"KeyId\":\"" + keyId + "\"}").statusCode(200);
        kms(caller, "ListResourceTags", "{\"KeyId\":\"" + keyId + "\"}").statusCode(200);
        kms(caller, "ListGrants", "{\"KeyId\":\"" + keyId + "\"}").statusCode(200);
    }

    /**
     * A request EC2 makes to KMS for its caller names EC2's endpoint as its ViaService name, which the key's policy
     * lets every principal of the account use the key through, with no KMS permission of the caller's own; an explicit
     * Deny in the caller's policies still refuses it. The same request through another service is refused even to a
     * caller whose policies allow every KMS action, as the key's policy gives the account no use of it.
     */
    @Test
    void aRequestEc2MakesForItsCallerIsAllowedAndOneThroughAnotherServiceIsNot() {
        String ec2Caller = createUserWithPolicy("managed-via", NO_KMS_ACTION);
        String deniedCaller = createUserWithPolicy("managed-denied", KMS_DENIED);
        String everyKms = createUserWithPolicy("managed-other", EVERY_KMS_ACTION);
        String key = ebsKey("Arn");

        inRequestContext(() -> {
            assertEquals(Optional.empty(), forwardedRefusal(ec2Caller, "ec2", key));
            assertTrue(forwardedRefusal(deniedCaller, "ec2", key).isPresent());
            assertTrue(forwardedRefusal(everyKms, "lambda", key).isPresent());
            return null;
        });
    }

    private Optional<String> forwardedRefusal(String accessKeyId, String endpoint, String key) {
        IamAuthorizedActions.Forwarded use = new IamAuthorizedActions.Forwarded("kms:GenerateDataKey", "key",
                "kms:ViaService", endpoint, false, null, null, null);
        return iamEnforcementFilter.forwardedRefusal(auth(accessKeyId, endpoint), use, key, null, REGION, null);
    }

    private static <T> T inRequestContext(Supplier<T> body) {
        ManagedContext context = Arc.container().requestContext();
        boolean activated = !context.isActive();
        if (activated) {
            context.activate();
        }
        try {
            return body.get();
        } finally {
            if (activated) {
                context.terminate();
            }
        }
    }

    private static String ebsKey(String member) {
        return kms(ACCOUNT_ID, "DescribeKey", "{\"KeyId\":\"" + EBS_KEY + "\"}").statusCode(200)
                .extract().path("KeyMetadata." + member);
    }

    private static String encrypting() {
        return "{\"KeyId\":\"" + EBS_KEY + "\",\"Plaintext\":\""
                + Base64.getEncoder().encodeToString("volume key".getBytes(StandardCharsets.UTF_8)) + "\"}";
    }

    private String createUserWithPolicy(String prefix, String policyDocument) {
        String userName = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(ACCOUNT_ID, "iam"), userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "inline",
                policyDocument);
        return accessKeyId;
    }

    private static ValidatableResponse kms(String accessKeyId, String action, String body) {
        return given()
                .header("Authorization", auth(accessKeyId, "kms"))
                .header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }
}
