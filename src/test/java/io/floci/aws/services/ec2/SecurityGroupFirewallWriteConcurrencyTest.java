package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.SecurityGroup;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A policy pass writes as many helpers at once as policy-write-concurrency allows. */
class SecurityGroupFirewallWriteConcurrencyTest extends SecurityGroupFirewallPeerFixture {

    private int peakWritesForARuleChange(int concurrency, int expected) {
        policyWriteConcurrency = concurrency;
        SecurityGroupFirewallManager manager = manager();
        int count = 16;
        for (int index = 0; index < count; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        assertFinal(count);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch together = new CountDownLatch(expected);
        beforeInstall = (helper, script) -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            together.countDown();
            try {
                // The first writes wait for each other, however slowly they start; the pause lets one too many show.
                together.await(30, TimeUnit.SECONDS);
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
        };
        SecurityGroup revoked = endpoint(0).groups().getFirst();
        revoked.setIpPermissions(List.of());
        installs.clear();

        manager.refreshPolicies("111111111111", "us-east-1", Map.of("sg-a", revoked), Map.of());

        assertEquals(count, installs.size(), "the rule change rewrites every member's policy");
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
        return peak.get();
    }

    @Test
    void aConfiguredConcurrencyWritesThatManyHelpersAtOnce() {
        assertEquals(8, peakWritesForARuleChange(8, 8));
    }

    @Test
    void theDefaultConcurrencyWritesAllSixteenHelpersAtOnce() {
        assertEquals(16, peakWritesForARuleChange(0, 16));
    }
}
