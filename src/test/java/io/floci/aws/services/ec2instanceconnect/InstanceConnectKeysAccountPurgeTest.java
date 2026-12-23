package io.floci.aws.services.ec2instanceconnect;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceConnectKeysAccountPurgeTest {

    private static final String REGION = "us-east-1";
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl test";

    @TempDir
    Path tlsDir;

    private ManualClock clock;
    private InstanceConnectKeys keys;

    @BeforeEach
    void setUp() {
        FlociCertificateAuthority root = FlociCertificateAuthority.loadOrCreate(tlsDir);
        clock = new ManualClock(Instant.parse("2026-10-16T12:00:00Z"));
        keys = new InstanceConnectKeys(() -> root, new CertificateGenerator(), clock);
    }

    @Test
    void purgeAccountDropsTheKeysPushedToTheClosedAccountsInstancesAndNoneOfAnotherAccount() {
        push("i-0123456789abcdef0", "admin", CLOSED);
        push("i-0000000000000000f", "admin", OTHER);

        keys.purgeAccount(CLOSED);

        assertTrue(keys.activeKeysDocument(REGION, "i-0123456789abcdef0", "admin").isEmpty());
        assertTrue(keys.activeKeysDocument(REGION, "i-0000000000000000f", "admin").isPresent());
        assertEquals(1, keys.trackedInstanceCount());
    }

    @Test
    void purgeAccountDropsEveryUsersKeyOnAClosedAccountsInstance() {
        push("i-0123456789abcdef0", "admin", CLOSED);
        push("i-0123456789abcdef0", "ec2-user", CLOSED);

        keys.purgeAccount(CLOSED);

        assertTrue(keys.activeKeysDocument(REGION, "i-0123456789abcdef0", "admin").isEmpty());
        assertTrue(keys.activeKeysDocument(REGION, "i-0123456789abcdef0", "ec2-user").isEmpty());
        assertEquals(0, keys.trackedInstanceCount());
    }

    @Test
    void purgeAccountKeepsAnotherAccountsKeyThatSharesTheInstanceIdOfAClosedAccountsKey() {
        push("i-0123456789abcdef0", "admin", CLOSED);
        push("i-0123456789abcdef0", "ec2-user", OTHER);

        keys.purgeAccount(CLOSED);

        assertTrue(keys.activeKeysDocument(REGION, "i-0123456789abcdef0", "admin").isEmpty());
        assertTrue(keys.activeKeysDocument(REGION, "i-0123456789abcdef0", "ec2-user").isPresent());
    }

    @Test
    void purgeAccount_unknownAccount_changesNothing() {
        push("i-0123456789abcdef0", "admin", CLOSED);

        keys.purgeAccount("333333333333");

        assertTrue(keys.activeKeysDocument(REGION, "i-0123456789abcdef0", "admin").isPresent());
    }

    private void push(String instanceId, String osUser, String accountId) {
        keys.add(new InstanceConnectKeys.ActiveKey(instanceId, osUser, KEY,
                clock.instant().plus(InstanceConnectKeys.KEY_LIFETIME), "caller", "req", accountId));
    }
}
