package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A key keeps the unique ID of each user its policy names, through every write of the key. */
class KmsPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"use","Effect":"Allow","Principal":{"AWS":"%s"},\
            "Action":"kms:*","Resource":"*"}]}""".formatted(DEV);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private IamService iam;
    private IamUser dev;
    private KmsService service;
    private KmsKey key;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        StorageFactory storage = StorageFactories.open(config, "memory");
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        iam = new IamService(storage, config, regions, Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        service = new KmsService(storage, regions, iam);
        key = service.createKey("kept", null, null, POLICY, Map.of(), null, true, REGION);
    }

    @Test
    void aPolicyIsShownAsGivenWhileItsUserIsThere() {
        assertEquals(POLICY, shown(REGION));

        makeDevAgain();
        service.putKeyPolicy(key.getKeyId(), POLICY, REGION);

        assertEquals(POLICY, shown(REGION));
    }

    @Test
    void anotherWriteOfTheKeyLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();

        service.updateKeyDescription(key.getKeyId(), "after", REGION);
        assertEquals(dev.getUserId(), principal(REGION));
        service.tagResource(key.getKeyId(), Map.of("env", "one"), REGION);
        assertEquals(dev.getUserId(), principal(REGION));
        service.disableKey(key.getKeyId(), REGION);
        assertEquals(dev.getUserId(), principal(REGION));
    }

    /** A policy as it was shown may be given again, as the undo of a stack's update does. */
    @Test
    void aPolicyShownWithAnIdNamesTheUserMadeAgainNoMoreThanBefore() {
        makeDevAgain();

        service.putKeyPolicy(key.getKeyId(), shown(REGION), REGION);

        assertEquals(dev.getUserId(), principal(REGION));
    }

    @Test
    void aReplicaKeepsTheUsersOfItsOwnPolicy() {
        service.replicateKey(key.getKeyId(), null, POLICY, Map.of(), "us-west-2", REGION);
        makeDevAgain();

        assertEquals(dev.getUserId(), principal("us-west-2"));
        service.putKeyPolicy(key.getKeyId(), POLICY, "us-west-2");
        assertEquals(DEV, principal("us-west-2"));
        assertEquals(dev.getUserId(), principal(REGION));
    }

    /** A user renamed keeps its ID, so the policy shows its new ARN, and not the user made under the old name. */
    @Test
    void aRenamedUserIsShownUnderItsNewArn() {
        iam.updateUser("dev", "developer", "/team/");
        iam.createUser("dev", "/");

        assertEquals("arn:aws:iam::000000000000:user/team/developer", principal(REGION));
    }

    /** The IDs are stored with the key, and one stored before they were kept is read as it is. */
    @Test
    void theIdsAreStoredWithTheKey() {
        String stored = JSON.writeValueAsString(service.describeKey(key.getKeyId(), REGION));

        assertEquals(Map.of(DEV, dev.getUserId()), JSON.readValue(stored, KmsKey.class).getPolicyPrincipalIds());

        KmsKey rootOnly = service.createKey("root only", null, Map.of(), REGION);
        assertFalse(JSON.writeValueAsString(rootOnly).contains("policyPrincipalIds"));
        makeDevAgain();
        service.describeKey(key.getKeyId(), REGION).setPolicyPrincipalIds(null);
        assertEquals(POLICY, shown(REGION));
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private String shown(String region) {
        return (String) service.getKeyPolicy(key.getKeyId(), region).get("Policy");
    }

    private String principal(String region) {
        JsonNode policy = JSON.readTree(shown(region));
        String arn = service.describeKey(key.getKeyId(), region).getArn();
        assertEquals(policy, JSON.readTree(service.findKeyPolicy(arn).orElseThrow()));
        assertEquals(policy, JSON.readTree(service.findKeyPolicyMaterial(arn).orElseThrow().policy()));
        return policy.at("/Statement/0/Principal/AWS").stringValue();
    }
}
