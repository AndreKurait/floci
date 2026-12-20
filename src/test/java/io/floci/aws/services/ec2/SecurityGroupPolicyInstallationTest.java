package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Ported from fork commit 55dc3d8167 ("serialize policy writers that share a namespace"). The tip
 * already groups each policy pass's installations by helper in {@code convergePolicies}, one batch per
 * namespace, so only the test is ported.
 */
class SecurityGroupPolicyInstallationTest extends SecurityGroupFirewallPeerFixture {

    @Test
    void endpointsSharingANamespaceKeepTheirInstallationsSerial() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        manager.register(endpoint(0), freshHelper("helper-shared"), Map.of());
        manager.register(endpoint(1), freshHelper("helper-shared"), Map.of());
        manager.register(endpoint(2), freshHelper("helper-other"), Map.of());
        CountDownLatch sharedEntered = new CountDownLatch(1);
        CountDownLatch otherEntered = new CountDownLatch(1);
        AtomicInteger activeShared = new AtomicInteger();
        AtomicInteger sharedCalls = new AtomicInteger();
        beforeInstall = (helper, script) -> {
            if (helper.equals("helper-shared")) {
                assertEquals(1, activeShared.incrementAndGet(), "one namespace has one policy writer");
                try {
                    sharedCalls.incrementAndGet();
                    sharedEntered.countDown();
                    await(otherEntered);
                } finally {
                    activeShared.decrementAndGet();
                }
            } else {
                await(sharedEntered);
                otherEntered.countDown();
            }
        };
        try (ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor()) {
            caller.submit(manager::reconcileAll).get(20, TimeUnit.SECONDS);
        }
        assertEquals(2, sharedCalls.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test installer was not released");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }
}
