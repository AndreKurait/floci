package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.testutil.LogCapture;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.LogRecord;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Endpoints that register together, such as a load balancer's zones, cost their peers one refresh and stand or fall as one. */
class SecurityGroupFirewallBatchTest extends SecurityGroupFirewallPeerFixture {
    private final VpcRoutingManager routing = mock(VpcRoutingManager.class);

    @Test
    void aBatchTeachesEachPeerAllOfItAtOnce() {
        SecurityGroupFirewallManager manager = routed();
        manager.register(endpoint(0), helper(0), Map.of());
        installs.clear();

        manager.registerAll(protections(1, 2, 3));

        assertEquals(1, writes(helper(0)), "the peer learns all three in one refresh");
        assertFinal(4);
        assertEquals(List.of(), violations);
        verify(routing, times(1)).registerAll(anyList(), any());
        verify(routing, times(1)).register(any(), anyString(), any());
    }

    @Test
    void nothingOfABatchIsNamedBeforeAllOfItIsProtectedAndRouted() {
        SecurityGroupFirewallManager manager = routed();
        List<String> named = new ArrayList<>();
        doAnswer(invocation -> {
            assertEquals(List.of(helper(0), helper(1), helper(2)), invocation.<List<VpcRoutingManager.Namespace>>getArgument(0)
                    .stream().map(VpcRoutingManager.Namespace::helper).toList());
            assertFinal(3);
            IntStream.range(0, 3).mapToObj(this::address).filter(address -> manager.vpcForClient(address).isPresent())
                    .forEach(named::add);
            return null;
        }).when(routing).registerAll(anyList(), any());

        manager.registerAll(protections(0, 1, 2));

        assertEquals(List.of(), named);
        assertNotNull(manager.vpcForClient(address(2)).orElse(null));
    }

    @Test
    void aBatchWhoseRoutesFailLeavesNoneOfItRegistered() {
        SecurityGroupFirewallManager manager = routed();
        manager.register(endpoint(0), helper(0), Map.of());
        doAnswer(invocation -> {
            throw new IllegalStateException("routes are unavailable");
        }).when(routing).registerAll(anyList(), any());

        assertEquals("routes are unavailable", assertThrows(IllegalStateException.class,
                () -> manager.registerAll(protections(1, 2, 3))).getMessage());

        assertNoneRegistered(manager);
    }

    @Test
    void oneEndpointThatCannotHoldItsPolicyLeavesNoneOfTheBatchRegistered() {
        SecurityGroupFirewallManager manager = routed();
        manager.register(endpoint(0), helper(0), Map.of());
        List<SecurityGroupFirewallManager.Protection> batch = protections(1, 2, 3);
        failNextInstall.add(helper(2));

        assertThrows(IllegalStateException.class, () -> manager.registerAll(batch));

        assertNoneRegistered(manager);
        verify(routing, never()).registerAll(anyList(), any());
    }

    @Test
    void theTimeABatchWaitsIsToldFromTheTimeItsPoliciesTake() {
        SecurityGroupFirewallManager manager = routed();
        manager.register(endpoint(0), helper(0), Map.of());
        beforeInstall = (helper, script) -> {
            if (helper.equals(helper(0))) {
                pause();
            }
        };
        List<SecurityGroupFirewallManager.Protection> batch = protections(1, 2, 3);

        // The line is logged by the thread that starts the batch, and another class's balancer logs one meanwhile.
        List<LogRecord> lines = new CopyOnWriteArrayList<>();
        Thread start = new Thread(() -> lines.addAll(LogCapture.captureFromThisThread(StartTimes.class,
                () -> StartTimes.logged("balancer", 3, 0, () -> {
                    manager.registerAll(batch);
                    return null;
                }))));
        synchronized (manager) {
            start.start();
            await().until(() -> start.getState() == Thread.State.BLOCKED);
            pause();
        }
        assertDoesNotThrow(() -> start.join());

        Matcher times = Pattern.compile("waiting (\\S+) s, policies (\\S+) s").matcher(LogCapture.formatted(lines.getFirst()));
        assertTrue(times.find());
        assertTrue(Double.parseDouble(times.group(1)) >= 0.3, "waited for the monitor: " + times.group());
        assertTrue(Double.parseDouble(times.group(2)) >= 0.3, "the peer's policy was written: " + times.group());
    }

    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private void assertNoneRegistered(SecurityGroupFirewallManager manager) {
        for (int index = 1; index <= 3; index++) {
            assertTrue(manager.vpcForClient(address(index)).isEmpty());
            String closed = installed.get(helper(index));
            assertFalse(closed != null && closed.contains("accept"), "helper " + index + " still accepts traffic");
        }
        manager.reconcileAll();
        assertFinal(1);
        // Nothing of the batch is left to wait for: the next registration completes at once.
        manager.register(endpoint(4), helper(4), Map.of());
        assertTrue(manager.vpcForClient(address(4)).isPresent());
    }

    private SecurityGroupFirewallManager routed() {
        when(routing.publicInstanceAddresses()).thenReturn(Set.of());
        SecurityGroupFirewallManager manager = manager(Optional.empty());
        manager.vpcRouting = resolved(routing);
        return manager;
    }

    @SuppressWarnings("unchecked")
    private static Instance<VpcRoutingManager> resolved(VpcRoutingManager routing) {
        Instance<VpcRoutingManager> instance = mock(Instance.class);
        when(instance.get()).thenReturn(routing);
        return instance;
    }

    private List<SecurityGroupFirewallManager.Protection> protections(int... indexes) {
        return IntStream.of(indexes).mapToObj(index ->
                new SecurityGroupFirewallManager.Protection(endpoint(index), helper(index), Map.of())).toList();
    }

    private String address(int index) {
        return endpoint(index).transportAddress();
    }

    private long writes(String helper) {
        return installs.stream().filter(install -> install[0].equals(helper)).count();
    }
}
