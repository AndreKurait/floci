package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.net.VpcRoutingManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A registration waits for its own routes, and no other registration does. */
class SecurityGroupFirewallRouteInstallTest extends SecurityGroupFirewallPeerFixture {

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void anotherRegistrationDoesNotWaitForRoutesBeingInstalled() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        VpcRoutingManager routing = routing(manager);
        CountDownLatch routingStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(ignored -> {
            routingStarted.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(routing).register(any(), eq(helper(0)), any());
        CompletableFuture<Void> first = CompletableFuture.runAsync(
                () -> manager.register(endpoint(0), helper(0), Map.of()), threads);
        try {
            assertTrue(routingStarted.await(5, TimeUnit.SECONDS));
            CompletableFuture.runAsync(() -> manager.register(endpoint(1), helper(1), Map.of()), threads)
                    .get(5, TimeUnit.SECONDS);
            assertFalse(first.isDone(), "a registration returns only once its routes are installed");
            assertTrue(manager.vpcForClient("172.18.0.2").isEmpty(), "nor is it published to DNS before that");
        } finally {
            release.countDown();
        }
        first.get(5, TimeUnit.SECONDS);
        assertTrue(manager.vpcForClient("172.18.0.2").isPresent());
        assertFinal(2);
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void anotherRegistrationDoesNotWaitForAStartingInstancesPublicAddress() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        VpcRoutingManager routing = routing(manager);
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(ignored -> {
            attaching.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(routing).attachStartingInstance(any(), eq(helper(0)), eq("172.18.0.2"));
        manager.register(endpoint(0), helper(0), Map.of(), false);
        manager.awaitPeers("eni-0");
        CompletableFuture<Void> address = CompletableFuture.runAsync(
                () -> manager.publishStartingAddress("eni-0", "172.18.0.2"), threads);
        try {
            assertTrue(attaching.await(5, TimeUnit.SECONDS));
            CompletableFuture.runAsync(() -> manager.register(endpoint(1), helper(1), Map.of()), threads)
                    .get(5, TimeUnit.SECONDS);
            assertFalse(address.isDone(), "it returns only once the instance's own namespace has the address");
        } finally {
            release.countDown();
        }
        address.get(5, TimeUnit.SECONDS);
        assertFinal(2);
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void theOthersLearnAStartingInstancesPublicAddressInARefreshOfTheirOwn() {
        SecurityGroupFirewallManager manager = manager();
        VpcRoutingManager routing = routing(manager);
        AtomicBoolean attached = new AtomicBoolean();
        AtomicInteger readWithTheAddress = new AtomicInteger();
        when(routing.publicInstanceAddresses()).thenAnswer(ignored -> {
            if (!attached.get()) {
                return Set.of();
            }
            readWithTheAddress.incrementAndGet();
            return Set.of("172.18.0.3");
        });
        doAnswer(ignored -> {
            attached.set(true);
            return null;
        }).when(routing).attachStartingInstance(any(), eq(helper(1)), eq("172.18.0.3"));
        manager.register(endpoint(0), helper(0), Map.of());
        manager.register(endpoint(1), helper(1), Map.of(), false);
        manager.awaitPeers("eni-1");

        manager.publishStartingAddress("eni-1", "172.18.0.3");

        // The call itself reads the addresses once more after the attachment, to see that they changed. The refresh of the
        // others may already have read them, too, when the call returns.
        await().atMost(10, TimeUnit.SECONDS).until(() -> readWithTheAddress.get() > 1);
    }

    @Test
    void anEndpointThatItsPeersKnowDoesNotWaitForOneThatComesLater() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        routing(manager);
        manager.register(endpoint(0), helper(0), Map.of());
        manager.register(endpoint(1), helper(1), Map.of(), false);
        manager.awaitPeers("eni-1");
        CountDownLatch installing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeInstall = (helper, script) -> {
            if (helper.equals(helper(2))) {
                installing.countDown();
                await().atMost(10, TimeUnit.SECONDS).until(() -> release.getCount() == 0);
            }
        };
        CompletableFuture<Void> later = CompletableFuture.runAsync(
                () -> manager.register(endpoint(2), helper(2), Map.of()), threads);
        try {
            assertTrue(installing.await(5, TimeUnit.SECONDS));
            CompletableFuture.runAsync(() -> manager.awaitPeers("eni-1"), threads).get(5, TimeUnit.SECONDS);
            assertFalse(later.isDone(), "the later one still holds the firewall");
        } finally {
            release.countDown();
        }
        later.get(5, TimeUnit.SECONDS);
        assertFinal(3);
    }

    @Test
    void waitingForThePeersOfAnEndpointThatIsGoneFails() {
        SecurityGroupFirewallManager manager = manager();

        assertThrows(IllegalStateException.class, () -> manager.awaitPeers("eni-0"));
        assertThrows(IllegalStateException.class, () -> manager.publishStartingAddress("eni-0", "172.18.0.2"));
    }

    @Test
    void anEndpointRetiredWhileItsRoutesAreInstalledFailsItsRegistration() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        VpcRoutingManager routing = routing(manager);
        CountDownLatch routingStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(ignored -> {
            routingStarted.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(routing).register(any(), anyString(), any());
        CompletableFuture<Void> registration = CompletableFuture.runAsync(
                () -> manager.register(endpoint(0), helper(0), Map.of()), threads);
        assertTrue(routingStarted.await(5, TimeUnit.SECONDS));

        manager.unregister("eni-0");
        release.countDown();

        ExecutionException failure = assertThrows(ExecutionException.class, () -> registration.get(5, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("was retired before its routes were ready"),
                failure.getCause().getMessage());
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
    }

    @Test
    void aRegistrationWhoseRoutesFailLeavesNoTraceInItsPeers() {
        SecurityGroupFirewallManager manager = manager();
        VpcRoutingManager routing = routing(manager);
        doThrow(new IllegalStateException("no route")).when(routing).register(any(), eq(helper(1)), any());
        manager.register(endpoint(0), helper(0), Map.of());

        assertThrows(IllegalStateException.class, () -> manager.register(endpoint(1), helper(1), Map.of()));

        assertFalse(installed.get(helper(1)).contains("add rule"), "the failed namespace is quarantined");
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertFinal(1));
        assertTrue(manager.vpcForClient("172.18.0.3").isEmpty());
    }

    /**
     * The routing {@code manager} asks. A registration leaves a refresh running that asks it too, so a test sets
     * up its answers before the first one: a mock cannot be set up in one thread while another uses it.
     */
    @SuppressWarnings("unchecked")
    private static VpcRoutingManager routing(SecurityGroupFirewallManager manager) {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        when(routing.publicInstanceAddresses()).thenReturn(Set.of());
        Instance<VpcRoutingManager> reference = mock(Instance.class);
        when(reference.get()).thenReturn(routing);
        when(reference.isUnsatisfied()).thenReturn(false);
        manager.vpcRouting = reference;
        return routing;
    }
}
