package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.NEEDED;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.createKey;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.keyPolicy;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.kms;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.serviceStatement;
import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.store;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

/**
 * "To create an encrypted policy store with a customer managed key, or to make API calls to a policy store encrypted by
 * a customer managed key, the IAM user or role which makes the call must also have access to the key"
 * (https://docs.aws.amazon.com/verifiedpermissions/latest/userguide/security-data-protection-cmk.html), with IAM
 * enforcement on.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class VerifiedPermissionsKeyIamIntegrationTest {

    private static final String DENIED = "Service or caller is not authorized to use the provided AWS KMS key, because "
            + "the resource does not exist in this Region, no resource-based policies allow access, or a resource-based "
            + "policy explicitly denies access";
    private static final String POOL = "arn:aws:cognito-idp:us-east-1:111122223333:userpool/us-east-1_example";

    /** Takes the entity type of an identity source, which the Cedar container would read. */
    @InjectMock
    CedarSidecarClient cedar;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(790000000000L, 799999999999L));
    private final String root = auth(account, "verifiedpermissions");
    private final String user = uniqueName("policies-");
    private String caller;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createUser() {
        caller = auth(EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId(), "verifiedpermissions");
    }

    // Catches: a permission of the guide's policy that is not asked for, or asked for with another service's or
    // Region's kms:ViaService, or a refused request that leaves a policy store.
    @Test
    void aPolicyStoreUnderAKeyNeedsThePermissionsTheGuideLists() {
        String key = createKey(account, serviceStatement(account));
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertDenied(call(caller, "CreatePolicyStore", store(key, "")));
        }
        allow(through("verifiedpermissions.us-west-2.amazonaws.com"));
        assertDenied(call(caller, "CreatePolicyStore", store(key, "")));
        call(root, "ListPolicyStores", "{}").statusCode(200).body("policyStores", hasSize(0));

        allow(through("verifiedpermissions.us-east-1.amazonaws.com"));
        String created = call(caller, "CreatePolicyStore", store(key, "")).statusCode(200)
                .extract().path("policyStoreId");
        call(root, "GetPolicyStore", on(created, "")).statusCode(200)
                .body("encryptionState.kmsEncryptionState.key", equalTo(key));
    }

    // Catches: a store Verified Permissions itself could not encrypt, or a key policy that lets it use the key for
    // another account's policy stores taken for one that lets it use it for this.
    @Test
    void theKeysPolicyHasToLetVerifiedPermissionsUseIt() {
        String key = createKey(account);
        assertDenied(call(root, "CreatePolicyStore", store(key, "")));
        try (KmsClient kms = kms(account)) {
            for (String of : List.of("111122223333", account)) {
                kms.putKeyPolicy(put -> put.keyId(key).policyName("default")
                        .policy(keyPolicy(account, serviceStatement(of))));
                ValidatableResponse created = call(root, "CreatePolicyStore", store(key, ""));
                if (of.equals(account)) {
                    created.statusCode(200);
                } else {
                    assertDenied(created);
                }
            }
        }
    }

    // Catches: a condition on the encryption context decided without the policy store's ARN or the pairs the store was
    // created with, for its creator or for whoever reads what is in it.
    @Test
    void theEncryptionContextHoldsTheStoreAndThePairsItWasCreatedWith() {
        String key = createKey(account, serviceStatement(account));
        allow(statement("Allow", "kms:DescribeKey", "*"), conditioned(statement("Allow", NEEDED, "*"), """
                {"StringEquals":{"kms:EncryptionContext:policy_owner":"Tim"},
                 "ArnLike":{"kms:EncryptionContext:aws:verifiedpermissions:policy-store-arn":
                   "arn:aws:verifiedpermissions::%s:policy-store/*"}}""".formatted(account)));
        assertDenied(call(caller, "CreatePolicyStore", store(key, "")));
        assertDenied(call(caller, "CreatePolicyStore", store(key, "\"policy_owner\": \"Ann\"")));
        String tims = call(caller, "CreatePolicyStore", store(key, "\"policy_owner\": \"Tim\"")).statusCode(200)
                .extract().path("policyStoreId");
        String anns = call(root, "CreatePolicyStore", store(key, "\"policy_owner\": \"Ann\"")).statusCode(200)
                .extract().path("policyStoreId");

        call(caller, "ListPolicies", on(tims, "")).statusCode(200);
        assertDenied(call(caller, "ListPolicies", on(anns, "")));
        allow(conditioned(statement("Allow", "kms:Decrypt", key), """
                {"StringLike":{"kms:EncryptionContext:aws:verifiedpermissions:policy-store-arn":"*/%s"}}"""
                .formatted(anns)));
        assertDenied(call(caller, "ListPolicies", on(tims, "")));
        call(caller, "ListPolicies", on(anns, "")).statusCode(200);
    }

    // Catches: an operation on what a policy store holds, or on the store, that goes on without the key, or one the
    // guide says needs no permission on it that is refused for want of one.
    @Test
    void whatIsInsideAPolicyStoreIsUsedWithTheRightToDecryptAlone() {
        String key = createKey(account, serviceStatement(account));
        String store = call(root, "CreatePolicyStore", store(key, "")).statusCode(200).extract().path("policyStoreId");
        String source = call(root, "CreateIdentitySource", on(store, sourceOf(POOL))).statusCode(200)
                .extract().path("identitySourceId");
        Map<String, String> inside = inside(source);

        allow();
        inside.forEach((action, body) -> assertDenied(call(caller, action, on(store, body))));
        String batch = "{\"requests\": [" + on(store, "\"policyId\": \"SPnone\"") + "]}";
        assertDenied(call(caller, "BatchGetPolicy", batch));
        for (String action : List.of("CreatePolicy", "CreatePolicyTemplate", "PutSchema")) {
            assertDenied(call(caller, action, on(store, "")));
        }

        allow(statement("Allow", "kms:Decrypt", key));
        inside.forEach((action, body) -> call(caller, action, on(store, body)).body(not(containsString(DENIED))));
        call(caller, "BatchGetPolicy", batch).statusCode(200).body("errors[0].code", equalTo("POLICY_NOT_FOUND"));
        call(root, "GetIdentitySource", on(store, "\"identitySourceId\": \"" + source + "\"")).statusCode(400)
                .body("__type", containsString("ResourceNotFoundException"));

        allow();
        call(caller, "GetPolicyStore", on(store, "")).statusCode(200);
        call(caller, "ListPolicyStores", "{}").statusCode(200).body("policyStores", hasSize(1));
        call(caller, "DeletePolicyStore", on(store, "")).statusCode(200);
        call(root, "ListPolicyStores", "{}").statusCode(200).body("policyStores", hasSize(0));
    }

    // Catches: a key's state told to a caller who may not use the key.
    @Test
    void theStateOfAKeyIsAnsweredToWhoeverMayUseIt() {
        String key = createKey(account, serviceStatement(account));
        String store = call(root, "CreatePolicyStore", store(key, "")).statusCode(200).extract().path("policyStoreId");
        try (KmsClient kms = kms(account)) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        allow(statement("Allow", NEEDED, key));
        assertUnusable(call(caller, "ListPolicies", on(store, "")));
        assertUnusable(call(caller, "CreatePolicyStore", store(key, "")));
        allow();
        assertDenied(call(caller, "ListPolicies", on(store, "")));
        assertDenied(call(caller, "CreatePolicyStore", store(key, "")));
    }

    // Catches: a permission on a key asked for where the policy store has none of its own.
    @Test
    void aPolicyStoreWithoutAKeyNeedsNoPermissionOnOne() {
        allow();
        String store = call(caller, "CreatePolicyStore", "{\"validationSettings\": {\"mode\": \"OFF\"}}")
                .statusCode(200).extract().path("policyStoreId");
        call(caller, "ListPolicies", on(store, "")).statusCode(200);
        call(caller, "CreateIdentitySource", on(store, sourceOf(POOL))).statusCode(200);
    }

    /** Each operation the guide's sentence on child resources, or on the store's update, is about, with its body. */
    private static Map<String, String> inside(String source) {
        String policy = "\"policyId\": \"SPnone\"";
        String template = "\"policyTemplateId\": \"PTnone\"";
        String named = "\"identitySourceId\": \"" + source + "\"";
        Map<String, String> bodies = new LinkedHashMap<>();
        bodies.put("UpdatePolicyStore", "\"validationSettings\": {\"mode\": \"OFF\"}");
        bodies.put("GetSchema", "");
        bodies.put("GetPolicy", policy);
        bodies.put("ListPolicies", "");
        bodies.put("UpdatePolicy", policy);
        bodies.put("DeletePolicy", policy);
        bodies.put("GetPolicyTemplate", template);
        bodies.put("ListPolicyTemplates", "");
        bodies.put("UpdatePolicyTemplate", template);
        bodies.put("DeletePolicyTemplate", template);
        bodies.put("CreateIdentitySource", sourceOf(POOL));
        bodies.put("GetIdentitySource", named);
        bodies.put("ListIdentitySources", "");
        bodies.put("UpdateIdentitySource",
                named + ", " + sourceOf(POOL).replace("configuration", "updateConfiguration"));
        bodies.put("DeleteIdentitySource", named);
        return bodies;
    }

    private static String sourceOf(String pool) {
        return "\"configuration\": {\"cognitoUserPoolConfiguration\": {\"userPoolArn\": \"" + pool + "\"}}";
    }

    private static String on(String store, String members) {
        return "{\"policyStoreId\": \"" + store + "\"" + (members.isEmpty() ? "" : ", " + members) + "}";
    }

    private static ValidatableResponse call(String authorization, String action, String body) {
        return VerifiedPermissionsKeyFixture.call(RestAssured.port, authorization, action, body);
    }

    private static void assertDenied(ValidatableResponse response) {
        response.statusCode(400).body("__type", containsString("AccessDeniedException"))
                .body("message", equalTo(DENIED));
    }

    private static void assertUnusable(ValidatableResponse response) {
        response.statusCode(400).body("__type", containsString("ValidationException"))
                .body("message", equalTo("Configured AWS KMS key does not have a valid configuration"));
    }

    /** The guide's key actions for a request that comes through the service {@code endpoint} alone. */
    private static String through(String endpoint) {
        return conditioned(statement("Allow", NEEDED, "*"), """
                {"StringEquals":{"kms:ViaService":"%s"}}""".formatted(endpoint));
    }

    private static String conditioned(String statement, String condition) {
        return statement.substring(0, statement.lastIndexOf('}')) + ",\"Condition\":" + condition + "}";
    }

    /** Gives the calling user Verified Permissions' own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "verifiedpermissions:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "policies",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
