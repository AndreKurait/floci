package io.floci.aws.services.codeartifact;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.PerKeyContainerPool;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SidecarRepositoryLeaseTest {

    @Test
    void unhealthyReplacementPreservesBothAdmittedUses() throws IOException {
        verifyRetirement(false);
    }

    @Test
    void resetProtectsRetiredAndCurrentContainersUntilUsesFinish() throws IOException {
        verifyRetirement(true);
    }

    @Test
    void shutdownStopsAContainerWithActiveUsesAndALateEndUseIsANoOp() throws IOException {
        HttpServer server = server(new AtomicBoolean());
        try {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            PerKeyContainerPool pool = new PerKeyContainerPool(lifecycle, "/health");
            SidecarRepositoryLease lease = new SidecarRepositoryLease("test", pool);
            lease.registerRepository("repository");
            lease.beginUse("repository");
            pool.ensureReady("repository", () -> new PerKeyContainerPool.StartedContainer("container", url(server)));

            lease.beginShutdown();
            lease.stopManagedContainers();
            verify(lifecycle).stopAndRemoveStrict("container", null);
            assertThrows(IllegalStateException.class, () -> lease.beginUse("repository"));

            lease.endUse("repository");
            lease.stopManagedContainers();
            verifyNoMoreInteractions(lifecycle);
        } finally {
            server.stop(0);
        }
    }

    /**
     * A use admitted before shutdown can still reach the pool after the shutdown stop and its final
     * sweep, an npm publish still receiving its body say. A container started then would outlive
     * Floci, since the use's own end skips a lease the shutdown already stopped.
     */
    @Test
    void aUseAdmittedBeforeShutdownStartsNoContainerAfterTheShutdownStop() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        PerKeyContainerPool pool = new PerKeyContainerPool(lifecycle, "/health");
        SidecarRepositoryLease lease = new SidecarRepositoryLease("test", pool);
        lease.registerRepository("repository");
        lease.beginUse("repository");

        lease.beginShutdown();
        lease.stopManagedContainers();
        AtomicBoolean started = new AtomicBoolean();
        assertThrows(IllegalStateException.class, () -> pool.ensureReady("repository", () -> {
            started.set(true);
            return new PerKeyContainerPool.StartedContainer("late", "http://127.0.0.1:1");
        }));

        assertFalse(started.get());
        lease.endUse("repository");
        verifyNoInteractions(lifecycle);
    }

    /**
     * A start that passed the pool's refusal check before shutdown can still be building its container
     * when the shutdown stop runs. The stop must wait for it and stop what it registers: the final sweep
     * skips a key the lease still tracks, and the use's own end skips a lease already stopped.
     */
    @Test
    void theShutdownStopWaitsForAStartInFlightAndStopsTheContainerItRegisters() throws Exception {
        HttpServer server = server(new AtomicBoolean());
        try {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            PerKeyContainerPool pool = new PerKeyContainerPool(lifecycle, "/health");
            SidecarRepositoryLease lease = new SidecarRepositoryLease("test", pool);
            lease.registerRepository("repository");
            lease.beginUse("repository");
            CountDownLatch building = new CountDownLatch(1);
            CountDownLatch built = new CountDownLatch(1);
            Thread start = Thread.ofVirtual().start(() -> pool.ensureReady("repository", () -> {
                building.countDown();
                awaitQuietly(built);
                return new PerKeyContainerPool.StartedContainer("in-flight", url(server));
            }));
            assertTrue(building.await(5, TimeUnit.SECONDS));

            lease.beginShutdown();
            Thread shutdown = Thread.ofPlatform().daemon().start(lease::stopManagedContainers);
            awaitBlocked(shutdown);
            built.countDown();
            start.join(Duration.ofSeconds(10));
            shutdown.join(Duration.ofSeconds(10));

            verify(lifecycle).stopAndRemoveStrict("in-flight", null);
            lease.endUse("repository");
        } finally {
            server.stop(0);
        }
    }

    /** Waits for {@code thread} to block on a monitor, the key's start lock the in-flight start holds. */
    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED && thread.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(Thread.State.BLOCKED, thread.getState(),
                "the shutdown stop should wait on the start lock of the start still building its container");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void verifyRetirement(boolean reset) throws IOException {
        AtomicBoolean unhealthy = new AtomicBoolean();
        HttpServer previous = server(unhealthy);
        HttpServer replacement = server(new AtomicBoolean());
        try {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            PerKeyContainerPool pool = new PerKeyContainerPool(lifecycle, "/health");
            SidecarRepositoryLease lease = new SidecarRepositoryLease("test", pool);
            lease.registerRepository("repository");
            lease.beginUse("repository");
            pool.ensureReady("repository", () -> new PerKeyContainerPool.StartedContainer("previous", url(previous)));
            unhealthy.set(true);
            lease.beginUse("repository");
            assertEquals(url(replacement), pool.ensureReady("repository",
                    () -> new PerKeyContainerPool.StartedContainer("replacement", url(replacement))));
            if (reset) {
                lease.stopManagedContainers();
                assertThrows(IllegalStateException.class, () -> lease.beginUse("repository"));
            }
            verifyNoInteractions(lifecycle);
            lease.endUse("repository");
            verifyNoInteractions(lifecycle);
            lease.endUse("repository");
            verify(lifecycle).stopAndRemoveStrict("previous", null);
            if (reset) {
                verify(lifecycle).stopAndRemoveStrict("replacement", null);
            }
            verifyNoMoreInteractions(lifecycle);
        } finally {
            previous.stop(0);
            replacement.stop(0);
        }
    }

    private HttpServer server(AtomicBoolean unhealthy) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(unhealthy.get() ? 503 : 200, -1);
            }
        });
        server.start();
        return server;
    }

    private String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }


    private final PerKeyContainerPool pool = mock(PerKeyContainerPool.class);
    private final PerKeyContainerPool.Starter starter = mock(PerKeyContainerPool.Starter.class);
    private final SidecarRepositoryLease lease = new SidecarRepositoryLease("test", pool);

    @Test
    void evenAnUnleasedCallerCannotRestartASoleAdmittedRequest() {
        lease.registerRepository("repo");
        lease.beginUse("repo");
        lease.ensureReady("repo", starter);
        verify(pool).ensureReady("repo", starter, false);
        lease.endUse("repo");
        lease.ensureReady("repo", starter);
        verify(pool).ensureReady("repo", starter, true);
    }

    @Test
    void directFirstUseRetainsThePublicManagerContract() {
        lease.ensureReady("repo", starter);
        verify(pool).ensureReady("repo", starter, true);
    }

    @Test
    void healthFailureRetiresOnlyAfterTheFinalUseAndPermitsTheNextStart() {
        lease.registerRepository("repo");
        lease.beginUse("repo");
        lease.beginUse("repo");
        when(pool.ensureReady("repo", starter, false)).thenThrow(new IllegalStateException("health timeout"));
        assertThrows(IllegalStateException.class, () -> lease.ensureReady("repo", starter));
        lease.endUse("repo");
        verify(pool, never()).stopContainerStrict("repo");
        lease.endUse("repo");
        verify(pool).stopContainerStrict("repo");
        doReturn("ready").when(pool).ensureReady("repo", starter, false);
        lease.beginUse("repo");
        lease.ensureReady("repo", starter);
        verify(pool, times(2)).ensureReady("repo", starter, false);
    }

    @Test
    void failedRetirementRemainsPendingAndRetriesBeforeANewAdmission() {
        lease.registerRepository("repo");
        lease.beginUse("repo");
        when(pool.ensureReady("repo", starter, false)).thenThrow(new IllegalStateException("health timeout"));
        assertThrows(IllegalStateException.class, () -> lease.ensureReady("repo", starter));
        doThrow(new IllegalStateException("Docker busy")).doNothing().when(pool).stopContainerStrict("repo");
        lease.endUse("repo");
        lease.beginUse("repo");
        verify(pool, times(2)).stopContainerStrict("repo");
    }

    @Test
    void recoveredHealthCancelsPendingRetirement() {
        lease.registerRepository("repo");
        lease.beginUse("repo");
        when(pool.ensureReady("repo", starter, false)).thenThrow(new IllegalStateException("health timeout"))
                .thenReturn("ready");
        assertThrows(IllegalStateException.class, () -> lease.ensureReady("repo", starter));
        lease.ensureReady("repo", starter);
        lease.endUse("repo");
        verify(pool, never()).stopContainerStrict("repo");
    }
    @Test
    void releaseDuringReadinessReturnsWithoutWaitingAndRetiresAfterTheProbe() throws Exception {
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch ready = new CountDownLatch(1);
        when(pool.ensureReady("repo", starter, true)).thenAnswer(call -> {
            checking.countDown();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            return "ready";
        });
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<String> probe = executor.submit(() -> lease.ensureReady("repo", starter));
            try {
                assertTrue(checking.await(5, TimeUnit.SECONDS));
                executor.submit(() -> lease.release("repo")).get(2, TimeUnit.SECONDS);
                verify(pool, never()).stopContainerStrict("repo");
            } finally {
                ready.countDown();
            }
            assertEquals("ready", probe.get(5, TimeUnit.SECONDS));
            verify(pool).stopContainerStrict("repo");
            assertThrows(IllegalStateException.class, () -> lease.beginUse("repo"));
        }
    }

    @Test
    void finalUseCanFinishDuringReadinessAndFailedProbeRetiresAfterward() throws Exception {
        lease.registerRepository("repo");
        lease.beginUse("repo");
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch ready = new CountDownLatch(1);
        when(pool.ensureReady("repo", starter, false)).thenAnswer(call -> {
            checking.countDown();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            throw new IllegalStateException("health timeout");
        });
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<String> probe = executor.submit(() -> lease.ensureReady("repo", starter));
            try {
                assertTrue(checking.await(5, TimeUnit.SECONDS));
                executor.submit(() -> lease.endUse("repo")).get(2, TimeUnit.SECONDS);
                verify(pool, never()).stopContainerStrict("repo");
            } finally {
                ready.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> probe.get(5, TimeUnit.SECONDS));
            assertEquals("health timeout", failure.getCause().getMessage());
            verify(pool).stopContainerStrict("repo");
        }
    }


}
