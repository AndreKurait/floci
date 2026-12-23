package io.floci.aws.services.ec2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What the process shutdown does to the namespaces of the workloads it stops: each is cut off and removed without a
 * policy refresh of its peers, which retire too, and the ones that stay are refreshed once at the end.
 */
class SecurityGroupFirewallShutdownTest {
    private static final String QUARANTINE = SecurityGroupNftCompiler.quarantineRuleset();

    @TempDir
    Path writerDirectory;
    private final SecurityGroupFirewallPeerFixture fixture = new SecurityGroupFirewallPeerFixture();
    private SecurityGroupFirewallManager manager;

    @BeforeEach
    void registerEndpoints() {
        fixture.writerDirectory = writerDirectory;
        fixture.prepareWriterJournal();
        // One policy at a time, so a test can tell which write a refresh stopped at.
        fixture.policyWriteConcurrency = 1;
        manager = fixture.manager();
        for (int index = 0; index < 6; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(6);
        fixture.installs.clear();
        fixture.violations.clear();
    }

    @AfterEach
    void finishPeerRefreshes() throws InterruptedException {
        fixture.finishPeerRefreshBeforeDeletingWriterJournal();
    }

    @Test
    void retirementsRewriteNoPolicyAndCutEachNamespaceOffBeforeItsRemoval() throws Exception {
        Set<String> removedWithoutInterfaces = ConcurrentHashMap.newKeySet();
        IntStream.range(0, 4).mapToObj(fixture::helper).forEach(helper -> doAnswer(invocation -> {
            if (fixture.deletedInterfaces(helper)) {
                removedWithoutInterfaces.add(helper);
            }
            return null;
        }).when(fixture.lifecycle).removeIfExistsStrict(helper));

        manager.beginShutdown();
        unregisterTogether(4);

        assertTrue(fixture.installs.isEmpty(), "A retirement rewrote " + fixture.installs.size() + " policies");
        assertEquals(Set.of(fixture.helper(0), fixture.helper(1), fixture.helper(2), fixture.helper(3)),
                removedWithoutInterfaces);
    }

    @Test
    void workloadsThatStayAreRefreshedOnceForEveryRetirementBeforeIt() throws Exception {
        manager.beginShutdown();
        unregisterTogether(4);

        manager.stopManagedContainers();
        manager.stopManagedContainers();

        assertEquals(List.of(fixture.helper(4), fixture.helper(5)),
                fixture.installs.stream().map(install -> install[0]).sorted().toList());
        for (int index = 4; index < 6; index++) {
            String policy = fixture.installed.get(fixture.helper(index));
            for (int retired = 0; retired < 4; retired++) {
                assertFalse(policy.contains("172.18.0." + (2 + retired) + " "),
                        "helper " + index + " still names the retired helper " + retired);
            }
        }
        assertTrue(fixture.violations.isEmpty(), fixture.violations.toString());
    }

    @Test
    void aFailedRemovalIsTriedAgainOnceEveryServiceHasStopped() {
        String helper = fixture.helper(0);
        doThrow(new IllegalStateException("Docker is busy")).doNothing()
                .when(fixture.lifecycle).removeIfExistsStrict(helper);
        manager.beginShutdown();
        assertThrows(IllegalStateException.class, () -> manager.unregister("eni-0"));

        manager.stopManagedContainers();

        verify(fixture.lifecycle, times(2)).removeIfExistsStrict(helper);
    }

    @Test
    void aNamespaceThatKeepsItsInterfacesIsQuarantinedBeforeItsRemoval() {
        String helper = fixture.helper(0);
        fixture.keepInterfaces.add(helper);
        doAnswer(invocation -> {
            assertEquals(QUARANTINE, fixture.installed.get(helper));
            return null;
        }).when(fixture.lifecycle).removeIfExistsStrict(helper);
        manager.beginShutdown();

        manager.unregister("eni-0");

        verify(fixture.lifecycle).removeIfExistsStrict(helper);
        assertEquals(1, fixture.installs.size());
    }

    @Test
    void aBatchAttemptsEveryRemovalWhenOneFails() {
        doThrow(new IllegalStateException("Docker is busy"))
                .when(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.unregisterAll(List.of("eni-0", "eni-1", "eni-2")));

        assertEquals("Docker is busy", failure.getSuppressed()[0].getMessage());
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(2));
        doNothing().when(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        manager.unregister("eni-0");
        verify(fixture.lifecycle, times(2)).removeIfExistsStrict(fixture.helper(0));
    }

    /**
     * The shutdown interrupts the ECS scheduler, which may be in the middle of a refresh. Every helper left in that
     * pass then failed, and quarantining each of them in turn held the monitor, and the shutdown with it, for minutes.
     */
    @Test
    void aRefreshTheShutdownInterruptsStopsThereAndStillRemovesItsOwnNamespace() {
        Set<String> written = ConcurrentHashMap.newKeySet();
        fixture.beforeInstall = (helper, script) -> {
            if (!script.equals(QUARANTINE)) {
                manager.beginShutdown();
                written.add(helper);
                throw new IllegalStateException("Interrupted while writing a policy");
            }
        };

        manager.unregister("eni-0");

        assertEquals(1, written.size(), "The refresh went on after the shutdown began: " + written);
        assertEquals(List.of(fixture.helper(0)), fixture.installs.stream().map(install -> install[0]).toList(),
                "Only the retiring namespace is quarantined");
        assertTrue(fixture.stoppedHelpers.isEmpty(), "Helpers stopped: " + fixture.stoppedHelpers);
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        fixture.beforeInstall = (helper, script) -> { };
        manager.stopManagedContainers();
        assertFalse(fixture.installed.get(fixture.helper(1)).contains("172.18.0.2 "),
                "The refresh the shutdown cut short is made up for at its end");
    }

    /** A launch whose policy is installed waits for its peers, for up to five minutes; the shutdown ends the wait. */
    @Test
    void anAdmissionWaitingForItsPeersGivesUpWhenTheShutdownBegins() throws Exception {
        CountDownLatch refreshing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        fixture.beforeInstall = (helper, script) -> {
            if (!helper.equals(fixture.helper(6)) && !script.equals(QUARANTINE)) {
                refreshing.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> admission = executor.submit(
                    () -> manager.register(fixture.endpoint(6), fixture.helper(6), Map.of()));
            assertTrue(refreshing.await(10, TimeUnit.SECONDS));

            manager.beginShutdown();
            release.countDown();

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> admission.get(10, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IllegalStateException, failure.toString());
        }
    }

    @Test
    void nothingNewIsAdmittedAndNoPolicyIsWrittenOnceTheShutdownBegins() {
        manager.beginShutdown();

        assertThrows(IllegalStateException.class,
                () -> manager.register(fixture.endpoint(6), fixture.helper(6), Map.of()));
        assertThrows(IllegalStateException.class, () -> manager.createNamespace("lambda", "late", "111111111111",
                "us-east-1", Optional.empty(), Map.of(), Map.of()));
        assertThrows(IllegalStateException.class, () -> manager.createSharedNamespace("ecs", "late", "111111111111",
                "us-east-1", Optional.empty(), Map.of(), Map.of(), null, List.of()));
        manager.reconcileAll();
        manager.retireDnsOrigins();

        assertTrue(fixture.installs.isEmpty());
    }

    /** A reset removes the containers but goes on afterwards, so its retirements still refresh the peers. */
    @Test
    void aResetRefreshesThePeersOfEachRetirementAsBefore() {
        manager.unregister("eni-0");

        assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(0)));
        assertEquals(6, fixture.installs.size(), "One quarantine and one refresh of each peer");
        fixture.installs.clear();
        manager.stopManagedContainers();
        assertTrue(fixture.installs.isEmpty());
    }

    private void unregisterTogether(int count) throws Exception {
        CyclicBarrier start = new CyclicBarrier(count);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> retirements = IntStream.range(0, count).mapToObj(index -> executor.<Void>submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                manager.unregister("eni-" + index);
                return null;
            })).toList();
            for (Future<Void> retirement : retirements) {
                retirement.get(10, TimeUnit.SECONDS);
            }
        }
    }
}
