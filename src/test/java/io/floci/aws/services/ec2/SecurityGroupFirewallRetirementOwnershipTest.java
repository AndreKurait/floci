package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecStartCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.testing.ThreadStates;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityGroupFirewallRetirementOwnershipTest {
    @TempDir
    Path persistent;

    private DockerClient docker;
    private ContainerLifecycleManager lifecycle;
    private PolicyWriterJournal journal;
    private VpcRoutingManager routing;
    private SecurityGroupFirewallManager manager;
    /** Peer refreshes the manager scheduled; each case runs them where it means to, never on another thread. */
    private final List<Runnable> peerRefreshes = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.storage().persistentPath()).thenReturn(persistent.toString());
        docker = SecurityGroupDnsFixture.policyDocker(mock(DockerClient.class, RETURNS_DEEP_STUBS));
        lifecycle = mock(ContainerLifecycleManager.class);
        journal = new PolicyWriterJournal(config);
        peerRefreshes.clear();
        manager = spy(new SecurityGroupFirewallManager(docker, mock(ContainerBuilder.class),
                lifecycle, config, mock(EmbeddedDnsServer.class), journal, peerRefreshes::add));
        doNothing().when(manager).refreshSurvivors();
        doNothing().when(manager).admit(anyString(), anyBoolean());
        routing = mock(VpcRoutingManager.class);
        manager.vpcRouting = mock(Instance.class);
        when(manager.vpcRouting.get()).thenReturn(routing);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicAddressRemainsOwnedUntilTheNamespaceIsRemoved(boolean batch) {
        register("helper-old", "172.18.0.2");
        AtomicBoolean helperExists = new AtomicBoolean(true);
        AtomicBoolean addressOwned = new AtomicBoolean(true);
        doAnswer(ignored -> {
            helperExists.set(false);
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-old");
        doAnswer(ignored -> {
            assertFalse(helperExists.get(), "A live namespace must retain its public address");
            addressOwned.set(false);
            return null;
        }).when(routing).unregisterAll(eq(List.of("eni-a")), any());

        retirement(batch).run();

        assertFalse(helperExists.get());
        assertFalse(addressOwned.get());
        assertTrue(journal.helpers().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRegistrationRetainsItsNamespaceForRetirement(boolean batch) {
        IllegalStateException registrationError = new IllegalStateException("Route reconciliation failed");
        doThrow(registrationError).when(routing).register(any(), anyString(), any());
        assertSame(registrationError, assertThrows(IllegalStateException.class,
                () -> register("helper-old", "172.18.0.2")));
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());

        IllegalStateException removalError = new IllegalStateException("Namespace removal failed");
        doThrow(removalError).doNothing().when(lifecycle).removeIfExistsStrict("helper-old");
        assertSame(removalError, assertThrows(IllegalStateException.class, retirement(batch)::run));
        verify(routing, never()).unregisterAll(any(), any());

        retirement(batch).run();
        verify(lifecycle, times(2)).removeIfExistsStrict("helper-old");
        verify(routing).unregisterAll(eq(List.of("eni-a")), any());
        assertTrue(journal.helpers().isEmpty());
    }

    /**
     * The failed registration schedules a peer refresh. Whether that refresh runs before the helper is
     * readmitted or after it, the captured rollback leaves the readmitted, running helper in place.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void capturedRollbackLeavesReadmittedHelperInPlace(boolean refreshAfterReadmission) {
        doThrow(new IllegalStateException("Route reconciliation failed")).doNothing()
                .when(routing).register(any(), anyString(), any());
        helperRunning("helper-old", true);
        assertThrows(IllegalStateException.class, () -> register("helper-old", "172.18.0.2"));
        assertEquals(1, peerRefreshes.size(), "The failed registration schedules one peer refresh");
        Runnable rollback = manager.captureUnregister("eni-a");

        if (!refreshAfterReadmission) {
            peerRefreshes.removeFirst().run();
        }
        registerExistingHelper("helper-old", "172.18.0.2");
        if (refreshAfterReadmission) {
            assertEquals(1, peerRefreshes.size());
            peerRefreshes.removeFirst().run();
        }
        rollback.run();

        assertTrue(peerRefreshes.isEmpty());
        assertTrue(manager.vpcForClient("172.18.0.2").isPresent());
        verify(lifecycle, never()).removeIfExistsStrict("helper-old");
        verify(routing, never()).unregisterAll(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedNamespaceRemovalKeepsPublicRoutesForRetry(boolean batch) {
        register("helper-old", "172.18.0.2");
        doThrow(new IllegalStateException("Docker removal failed")).doNothing()
                .when(lifecycle).removeIfExistsStrict("helper-old");

        assertThrows(IllegalStateException.class, retirement(batch)::run);

        verify(routing, never()).unregisterAll(any(), any());
        assertEquals(List.of("helper-old"), journal.helpers());

        retirement(batch).run();

        verify(routing).unregisterAll(eq(List.of("eni-a")), any());
        assertTrue(journal.helpers().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementRegisteredDuringRemovalKeepsItsRoutes(boolean batch) {
        AtomicReference<String> routeOwner = new AtomicReference<>();
        doAnswer(invocation -> {
            routeOwner.set(invocation.getArgument(1));
            return null;
        }).when(routing).register(any(), anyString(), any());
        doAnswer(ignored -> {
            routeOwner.set(null);
            return null;
        }).when(routing).unregisterAll(eq(List.of("eni-a")), any());
        register("helper-old", "172.18.0.2");
        doAnswer(ignored -> {
            register("helper-new", "172.18.0.3");
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-old");

        retirement(batch).run();

        assertEquals("helper-new", routeOwner.get());
        assertTrue(manager.vpcForClient("172.18.0.3").isPresent());
        assertEquals(List.of("helper-new"), journal.helpers());
        verify(lifecycle, never()).removeIfExistsStrict("helper-new");
    }

    /** What starts is admitted with the firewall's monitor, and a routing pass takes its time. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void routesAreGivenUpWithoutTheFirewallsMonitor(boolean batch) {
        register("helper-old", "172.18.0.2");
        AtomicBoolean asked = new AtomicBoolean();
        doAnswer(ignored -> {
            assertFalse(Thread.holdsLock(manager));
            asked.set(true);
            return null;
        }).when(routing).unregisterAll(eq(List.of("eni-a")), any());

        retirement(batch).run();

        assertTrue(asked.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReplacementRegisteredWhileTheRoutingIsBusyKeepsItsRoutes(boolean batch) {
        register("helper-old", "172.18.0.2");
        List<Boolean> left = new ArrayList<>();
        doAnswer(invocation -> {
            Predicate<String> leaves = invocation.getArgument(1);
            left.add(leaves.test("eni-a"));
            register("helper-new", "172.18.0.3");
            left.add(leaves.test("eni-a"));
            return null;
        }).when(routing).unregisterAll(eq(List.of("eni-a")), any());

        retirement(batch).run();

        assertEquals(List.of(true, false), left);
        assertTrue(manager.vpcForClient("172.18.0.3").isPresent());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void publicDestinationPoliciesReflectCompletedRouteRetirement(boolean batch, boolean withdrawDuringRemoval) {
        register("helper-old", "172.18.0.2");
        AtomicReference<Set<String>> publicAddresses = new AtomicReference<>(Set.of("203.0.113.10"));
        when(routing.publicInstanceAddresses()).thenAnswer(ignored -> publicAddresses.get());
        List<Set<String>> reconciledAddresses = new ArrayList<>();
        doAnswer(ignored -> {
            reconciledAddresses.add(routing.publicInstanceAddresses());
            return null;
        }).when(manager).refreshSurvivors();
        doAnswer(ignored -> {
            publicAddresses.set(Set.of());
            return null;
        }).when(routing).unregisterAll(eq(List.of("eni-a")), any());
        doAnswer(ignored -> {
            if (withdrawDuringRemoval) {
                publicAddresses.set(Set.of());
            }
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-old");

        retirement(batch).run();

        assertEquals(Set.of(), reconciledAddresses.getLast());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRouteCleanupRetainsThePublicPolicyRefreshForRetry(boolean batch) {
        register("helper-old", "172.18.0.2");
        AtomicReference<Set<String>> publicAddresses = new AtomicReference<>(Set.of("203.0.113.10"));
        when(routing.publicInstanceAddresses()).thenAnswer(ignored -> publicAddresses.get());
        List<Set<String>> reconciledAddresses = new ArrayList<>();
        doAnswer(ignored -> {
            reconciledAddresses.add(routing.publicInstanceAddresses());
            return null;
        }).when(manager).refreshSurvivors();
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(ignored -> {
            publicAddresses.set(Set.of());
            if (first.getAndSet(false)) {
                throw new IllegalStateException("Routing reconciliation failed");
            }
            return null;
        }).when(routing).unregisterAll(eq(List.of("eni-a")), any());

        assertThrows(IllegalStateException.class, retirement(batch)::run);
        retirement(batch).run();

        assertEquals(Set.of(), reconciledAddresses.getLast());
        assertTrue(journal.helpers().isEmpty());
    }

    @Test
    void journalCleanupWaitsForAnObserverPolicyWriter() throws Exception {
        register("helper-old", "172.18.0.2");
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch finishRemoval = new CountDownLatch(1);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch finishWriting = new CountDownLatch(1);
        doAnswer(ignored -> {
            removing.countDown();
            assertTrue(finishRemoval.await(10, TimeUnit.SECONDS));
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-old");
        ExecStartCmd write = mock(ExecStartCmd.class);
        doAnswer(invocation -> {
            writing.countDown();
            assertTrue(finishWriting.await(10, TimeUnit.SECONDS));
            ResultCallback.Adapter<?> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        }).when(write).exec(any());
        doReturn(write).when(docker).execStartCmd("dns-policy-helper-old");
        AtomicReference<Throwable> removalFailure = new AtomicReference<>();
        AtomicReference<Throwable> writerFailure = new AtomicReference<>();
        Thread removal = runAndCapture(() -> manager.removeNamespaceStrict("eni-a"), removalFailure);
        Thread writer = null;
        try {
            assertTrue(removing.await(5, TimeUnit.SECONDS));
            writer = runAndCapture(manager::retireDnsOrigins, writerFailure);
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            finishRemoval.countDown();
            ThreadStates.awaitState(removal, Set.of(Thread.State.BLOCKED), Duration.ofSeconds(5),
                    "namespace cleanup waiting for the observer policy writer");
        } finally {
            finishRemoval.countDown();
            finishWriting.countDown();
            removal.join(5000);
            if (writer != null) {
                writer.join(5000);
            }
        }

        assertFalse(removal.isAlive());
        assertNotNull(writer);
        assertFalse(writer.isAlive());
        assertNull(removalFailure.get());
        assertNull(writerFailure.get());
        assertTrue(journal.helpers().isEmpty());
    }

    private void helperRunning(String helper, boolean running) {
        when(docker.inspectContainerCmd(helper).exec().getState().getRunning()).thenReturn(running);
    }

    private void register(String helper, String address) {
        journal.initialize(helper);
        registerExistingHelper(helper, address);
    }

    private void registerExistingHelper(String helper, String address) {
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a",
                "eni-a", "10.0.1.10", address, Set.of(), List.of()), helper, Map.of());
    }

    private Runnable retirement(boolean batch) {
        return batch ? () -> manager.unregisterAll(List.of("eni-a")) : () -> manager.unregister("eni-a");
    }

    private static Thread runAndCapture(Runnable action, AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().start(() -> {
            try {
                action.run();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
    }
}
