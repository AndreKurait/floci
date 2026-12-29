package io.floci.aws.services.secretsmanager;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A secret keeps the unique ID of each user its policy names, through every write of the secret. */
class SecretsManagerPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"read","Effect":"Allow","Principal":{"AWS":"%s"},\
            "Action":"secretsmanager:GetSecretValue","Resource":"*"}]}""".formatted(DEV);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final InMemoryStorage<String, Secret> store = new InMemoryStorage<>() {
        @Override
        public synchronized void put(String key, Secret value) {
            if (refuse.get()) {
                throw new IllegalStateException("the secret store refused the write");
            }
            super.put(key, value);
        }
    };
    private IamService iam;
    private IamUser dev;
    private SecretsManagerService service;
    private Secret secret;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, new RegionResolver(REGION, ACCOUNT),
                Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        service = new SecretsManagerService(store, 30);
        service.policyPrincipals(iam);
        secret = service.createSecret("kept", "v", null, null, null, null, REGION);
        service.putResourcePolicy("kept", POLICY, REGION);
    }

    @AfterEach
    void shutdown() {
        service.shutdown();
    }

    @Test
    void aPolicyIsShownAsGivenWhileItsUserIsThere() {
        assertEquals(POLICY, shown());

        makeDevAgain();
        service.putResourcePolicy("kept", POLICY, REGION);

        assertEquals(POLICY, shown());
    }

    @Test
    void anotherWriteLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();

        service.tagResource("kept", List.of(new Secret.Tag("env", "dev")), REGION);
        assertEquals(dev.getUserId(), principal());
        service.updateResourcePolicy("kept", policy -> policy.replace("read", "another"), REGION);
        assertEquals(dev.getUserId(), principal());
    }

    @Test
    void aRefusedWriteLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.putResourcePolicy("kept", POLICY, REGION));
        assertThrows(IllegalStateException.class, () -> service.deleteResourcePolicy("kept", REGION));

        assertEquals(dev.getUserId(), principal());
    }

    /** A user renamed keeps its ID, so the policy shows its new ARN, and not the user made under the old name. */
    @Test
    void aRenamedUserIsShownUnderItsNewArn() {
        iam.updateUser("dev", "developer", "/team/");
        iam.createUser("dev", "/");

        assertEquals("arn:aws:iam::000000000000:user/team/developer", principal());
    }

    /** The IDs are stored with the secret and go with its policy, and one stored without them is read as it is. */
    @Test
    void theIdsAreStoredWithTheSecret() {
        makeDevAgain();
        Secret stored = JSON.readValue(JSON.writeValueAsString(secret), Secret.class);
        assertEquals(Map.of(DEV, dev.getUserId()), stored.getPolicyPrincipalIds());

        secret.setPolicyPrincipalIds(null);
        assertEquals(POLICY, shown());

        service.putResourcePolicy("kept", POLICY, REGION);
        service.deleteResourcePolicy("kept", REGION);
        assertNull(secret.getPolicyPrincipalIds());
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private String shown() {
        return service.storedResourcePolicy(secret.getArn()).orElseThrow();
    }

    private String principal() {
        return JSON.readTree(shown()).at("/Statement/0/Principal/AWS").stringValue();
    }
}
