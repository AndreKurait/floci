package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The unique IDs of whom a policy names are kept apart from the policy, for as long as it is the same one. */
class StoredPolicyPrincipalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String VAULT = "arn:aws:backup:us-east-1:000000000000:backup-vault:main";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"%s"}]}""";

    @TempDir
    Path tempDir;

    private StorageFactory storage;
    private IamService iam;
    private StoredPolicyPrincipals principals;

    @BeforeEach
    void start() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        storage = StorageFactories.open(config, "persistent");
        iam = new IamService(storage, config, new RegionResolver("us-east-1", ACCOUNT), Clock.systemUTC());
        principals = new StoredPolicyPrincipals(storage, iam);
    }

    @AfterEach
    void stop() {
        storage.shutdownAll();
    }

    @Test
    void aUserMadeAgainIsNotTheOneThePolicyNames() {
        IamUser dev = iam.createUser("dev", "/");
        String policy = POLICY.formatted(DEV, "backup:DescribeBackupVault");
        principals.keep(VAULT, policy);
        assertEquals(policy, principals.shown(VAULT, policy));

        iam.deleteUser("dev");
        iam.createUser("dev", "/");

        String kept = POLICY.formatted(dev.getUserId(), "backup:DescribeBackupVault");
        assertEquals(kept, principals.shown(VAULT, policy));
        stop();
        start();
        assertEquals(kept, principals.shown(VAULT, policy));
    }

    /** An earlier version, which knows nothing of the IDs, may have put another policy since. */
    @Test
    void thePolicyPutSinceNamesItsPrincipalsByArn() {
        iam.createUser("dev", "/");
        principals.keep(VAULT, POLICY.formatted(DEV, "backup:DescribeBackupVault"));
        iam.deleteUser("dev");
        iam.createUser("dev", "/");

        String since = POLICY.formatted(DEV, "backup:DeleteBackupVault");

        assertEquals(since, principals.shown(VAULT, since));
    }

    @Test
    void aPolicyTakenOffLeavesNothing() {
        iam.createUser("dev", "/");
        String policy = POLICY.formatted(DEV, "backup:DescribeBackupVault");
        principals.keep(VAULT, policy);
        principals.keep(VAULT, null);
        iam.deleteUser("dev");
        iam.createUser("dev", "/");

        assertEquals(policy, principals.shown(VAULT, policy));
        assertNull(principals.shown(VAULT, null));
    }

    @Test
    void aServiceMadeOutsideTheApplicationShowsThePolicyAsItIsStored() {
        String policy = POLICY.formatted(DEV, "backup:DescribeBackupVault");
        StoredPolicyPrincipals.NONE.keep(VAULT, policy);

        assertEquals(policy, StoredPolicyPrincipals.NONE.shown(VAULT, policy));
    }
}
