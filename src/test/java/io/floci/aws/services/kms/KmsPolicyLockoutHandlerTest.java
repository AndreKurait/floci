package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.model.KmsKey;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CreateKey, ReplicateKey and PutKeyPolicy refuse a key policy that would keep the calling principal from a later
 * PutKeyPolicy, unless the request sets BypassPolicyLockoutSafetyCheck.
 */
class KmsPolicyLockoutHandlerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String REPLICA_REGION = "us-west-2";
    private static final String ROOT = "arn:aws:iam::" + ACCOUNT + ":root";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/deployer";
    private static final String SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/deployer/build";
    private static final String OTHER_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/reader";

    private static final String LOCKS_OUT_THE_ROOT = statement(ROOT, "kms:Decrypt");
    private static final String KEEPS_THE_ROOT = statement(ROOT, "kms:*");
    private static final String REFUSAL = "The key policy must allow the calling principal to make a subsequent "
            + "PutKeyPolicy request on the KMS key.";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static String statement(String principal, String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principal + "\"},\"Action\":\"" + action + "\",\"Resource\":\"*\"}]}";
    }

    /** The service and a handler whose caller is the account's root, or a role session when {@code session}. */
    private record Fixture(KmsService service, KmsJsonHandler handler) {
    }

    @SuppressWarnings("unchecked")
    private Fixture fixture(boolean session) {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        context.setRegion(REGION);
        context.setPartition("aws");
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.get()).thenReturn(context);
        when(contexts.isResolvable()).thenReturn(true);
        Instance<IamService> iam = mock(Instance.class);
        if (session) {
            IamService iamService = mock(IamService.class);
            when(iam.isResolvable()).thenReturn(true);
            when(iam.get()).thenReturn(iamService);
            when(iamService.resolveCallerArns(any())).thenReturn(Optional.of(new IamService.CallerArns(
                    SESSION, ROLE, "assumed-role", null, null, false, null, null, null, null, null, null, null)));
        }
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        KmsService service = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), regions, new SecureRandom(), arn -> true);
        KmsJsonHandler handler = new KmsJsonHandler(service, mapper, regions, null,
                new KmsGrantCallers(contexts, iam, regions));
        return new Fixture(service, handler);
    }

    private ObjectNode request(String policy) {
        return mapper.createObjectNode().put("Policy", policy);
    }

    private String create(Fixture fixture, ObjectNode request) {
        JsonNode body = (JsonNode) fixture.handler().handle("CreateKey", request, REGION).getEntity();
        return body.path("KeyMetadata").path("KeyId").asString();
    }

    private String createMultiRegionKey(Fixture fixture) {
        return create(fixture, mapper.createObjectNode().put("MultiRegion", true));
    }

    private AwsException refusal(Fixture fixture, String action, ObjectNode request) {
        AwsException refused = assertThrows(AwsException.class,
                () -> fixture.handler().handle(action, request, REGION));
        assertEquals("MalformedPolicyDocumentException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(REFUSAL, refused.getMessage());
        return refused;
    }

    @Test
    void createKeyRefusesAPolicyThatLeavesTheCallerOutAndCreatesNoKey() {
        Fixture fixture = fixture(false);
        int keys = fixture.service().listKeys(REGION).size();
        refusal(fixture, "CreateKey", request(LOCKS_OUT_THE_ROOT));
        assertEquals(keys, fixture.service().listKeys(REGION).size());
    }

    @Test
    void createKeyKeepsAPolicyThatBypassesTheCheck() {
        Fixture fixture = fixture(false);
        String keyId = create(fixture, request(LOCKS_OUT_THE_ROOT).put("BypassPolicyLockoutSafetyCheck", true));
        assertEquals(LOCKS_OUT_THE_ROOT, fixture.service().describeKey(keyId, REGION).getPolicy());
    }

    @Test
    void createKeyChecksAPolicyThatSetsTheBypassToFalse() {
        Fixture fixture = fixture(false);
        int keys = fixture.service().listKeys(REGION).size();
        refusal(fixture, "CreateKey", request(LOCKS_OUT_THE_ROOT).put("BypassPolicyLockoutSafetyCheck", false));
        assertEquals(keys, fixture.service().listKeys(REGION).size());
    }

    @Test
    void createKeyAcceptsAPolicyThatKeepsTheCaller() {
        Fixture fixture = fixture(false);
        String keyId = create(fixture, request(KEEPS_THE_ROOT));
        assertEquals(KEEPS_THE_ROOT, fixture.service().describeKey(keyId, REGION).getPolicy());
    }

    @Test
    void createKeyWithoutAPolicyIsNeverRefused() {
        Fixture fixture = fixture(false);
        String keyId = create(fixture, mapper.createObjectNode());
        assertTrue(fixture.service().describeKey(keyId, REGION).getPolicy().contains(ROOT));
    }

    @Test
    void aNumberAsTheBypassIsASerializationErrorNotAnAnswer() {
        Fixture fixture = fixture(false);
        int keys = fixture.service().listKeys(REGION).size();
        AwsException refused = assertThrows(AwsException.class, () -> fixture.handler().handle("CreateKey",
                request(LOCKS_OUT_THE_ROOT).put("BypassPolicyLockoutSafetyCheck", 1), REGION));
        assertEquals("SerializationException", refused.getErrorCode());
        assertEquals(keys, fixture.service().listKeys(REGION).size());
    }

    @Test
    void putKeyPolicyRefusesAPolicyThatLeavesTheCallerOutAndKeepsTheOneTheKeyHas() {
        Fixture fixture = fixture(false);
        String keyId = create(fixture, mapper.createObjectNode());
        String before = fixture.service().describeKey(keyId, REGION).getPolicy();
        refusal(fixture, "PutKeyPolicy", request(LOCKS_OUT_THE_ROOT).put("KeyId", keyId));
        assertEquals(before, fixture.service().describeKey(keyId, REGION).getPolicy());
    }

    @Test
    void putKeyPolicyAppliesAPolicyThatBypassesTheCheck() {
        Fixture fixture = fixture(false);
        String keyId = create(fixture, mapper.createObjectNode());
        fixture.handler().handle("PutKeyPolicy", request(LOCKS_OUT_THE_ROOT).put("KeyId", keyId)
                .put("BypassPolicyLockoutSafetyCheck", true), REGION);
        assertEquals(LOCKS_OUT_THE_ROOT, fixture.service().describeKey(keyId, REGION).getPolicy());
    }

    @Test
    void putKeyPolicyAppliesAPolicyThatKeepsTheCaller() {
        Fixture fixture = fixture(false);
        String keyId = create(fixture, mapper.createObjectNode());
        fixture.handler().handle("PutKeyPolicy", request(KEEPS_THE_ROOT).put("KeyId", keyId), REGION);
        assertEquals(KEEPS_THE_ROOT, fixture.service().describeKey(keyId, REGION).getPolicy());
    }

    @Test
    void aPolicyThatHandsTheKeyToARoleOfTheAccountIsKeptFromACallerKnownByItsAccountAlone() {
        Fixture fixture = fixture(false);
        String policy = statement(OTHER_ROLE, "kms:*");
        String keyId = create(fixture, request(policy));
        assertEquals(policy, fixture.service().describeKey(keyId, REGION).getPolicy());
    }

    @Test
    void aRoleSessionStaysAbleThroughItsRoleItsSessionOrTheAccountRoot() {
        Fixture fixture = fixture(true);
        String keyId = create(fixture, mapper.createObjectNode());
        for (String principal : new String[] {ROLE, SESSION, ROOT}) {
            ObjectNode request = request(statement(principal, "kms:*")).put("KeyId", keyId);
            assertDoesNotThrow(() -> fixture.handler().handle("PutKeyPolicy", request, REGION));
        }
    }

    @Test
    void aRoleSessionIsLockedOutByAPolicyThatNamesAnotherRole() {
        Fixture fixture = fixture(true);
        int keys = fixture.service().listKeys(REGION).size();
        refusal(fixture, "CreateKey", request(statement(OTHER_ROLE, "kms:*")));
        assertEquals(keys, fixture.service().listKeys(REGION).size());
    }

    @Test
    void replicateKeyRefusesAPolicyThatLeavesTheCallerOutAndCreatesNoReplica() {
        Fixture fixture = fixture(false);
        String keyId = createMultiRegionKey(fixture);
        ObjectNode request = request(LOCKS_OUT_THE_ROOT).put("KeyId", keyId).put("ReplicaRegion", REPLICA_REGION);
        int replicas = fixture.service().listKeys(REPLICA_REGION).size();
        refusal(fixture, "ReplicateKey", request);
        assertEquals(replicas, fixture.service().listKeys(REPLICA_REGION).size());
    }

    @Test
    void replicateKeyKeepsAPolicyThatBypassesTheCheck() {
        Fixture fixture = fixture(false);
        String keyId = createMultiRegionKey(fixture);
        ObjectNode request = request(LOCKS_OUT_THE_ROOT).put("KeyId", keyId).put("ReplicaRegion", REPLICA_REGION)
                .put("BypassPolicyLockoutSafetyCheck", true);
        JsonNode body = (JsonNode) fixture.handler().handle("ReplicateKey", request, REGION).getEntity();
        assertEquals(LOCKS_OUT_THE_ROOT, body.path("ReplicaPolicy").asString());
    }

    @Test
    void replicateKeyWithoutAPolicyIsNeverRefused() {
        Fixture fixture = fixture(false);
        String keyId = createMultiRegionKey(fixture);
        ObjectNode request = mapper.createObjectNode().put("KeyId", keyId).put("ReplicaRegion", REPLICA_REGION);
        JsonNode body = (JsonNode) fixture.handler().handle("ReplicateKey", request, REGION).getEntity();
        assertTrue(body.path("ReplicaPolicy").asString().contains(ROOT));
    }

    @Test
    void theServiceMakesNoCheckForACallThatNamesNoCaller() {
        Fixture fixture = fixture(false);
        KmsKey key = fixture.service().createKey("seeded", "ENCRYPT_DECRYPT", "SYMMETRIC_DEFAULT",
                LOCKS_OUT_THE_ROOT, Map.of(), REGION);
        assertEquals(LOCKS_OUT_THE_ROOT, fixture.service().describeKey(key.getKeyId(), REGION).getPolicy());
        assertDoesNotThrow(() -> fixture.service().putKeyPolicy(key.getKeyId(), LOCKS_OUT_THE_ROOT, REGION));
    }
}
