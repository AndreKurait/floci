package io.floci.aws.services.dsql;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.dsql.dataplane.DsqlDatabases;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.services.dsql.model.DsqlCluster;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How the data plane treats a cluster whose database is still starting when Floci stops, and one
 * whose server refuses it.
 */
class DsqlDataPlaneTest {

    private final DsqlDatabases databases = mock(DsqlDatabases.class);
    private final DsqlEndpoint endpoint = mock(DsqlEndpoint.class);
    private final CountDownLatch startBegun = new CountDownLatch(1);
    private final CountDownLatch startMayFinish = new CountDownLatch(1);
    private final List<Boolean> readies = new CopyOnWriteArrayList<>();
    private final AtomicReference<CompletableFuture<Void>> shutdown = new AtomicReference<>();
    private final List<Boolean> shutdownReturnedWhenDropped = new CopyOnWriteArrayList<>();

    @Test
    void withInMemoryStorageAClusterStillStartingAtShutdownIsDroppedAndNeverServed() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("memory"), databases, endpoint);
        DsqlCluster cluster = cluster();
        startsSlowly(cluster);

        plane.provision(cluster, readies::add);
        assertTrue(startBegun.await(10, TimeUnit.SECONDS));
        stopFlociOnceTheStartHasBegun(plane);
        shutdown.get().get(10, TimeUnit.SECONDS);

        verify(databases, timeout(5_000)).stop(cluster, true);
        verify(endpoint, never()).register(any(), any());
        assertEquals(List.of(), readies, "a cluster stopped with Floci is neither ready nor FAILED");
    }

    @Test
    void withPersistentStorageAClusterStillStartingAtShutdownKeepsItsDataAndIsNeverServed() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("persistent"), databases, endpoint);
        DsqlCluster cluster = cluster();
        startsSlowly(cluster);

        plane.provision(cluster, readies::add);
        assertTrue(startBegun.await(10, TimeUnit.SECONDS));
        stopFlociOnceTheStartHasBegun(plane);
        shutdown.get().get(10, TimeUnit.SECONDS);

        verify(databases, timeout(5_000)).stop(cluster, false);
        verify(databases, never()).stop(cluster, true);
        verify(endpoint, never()).register(any(), any());
        assertEquals(List.of(), readies, "so the next start of Floci starts it again");
    }

    @Test
    void shutdownWaitsForAStartStillRunning() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("memory"), databases, endpoint);
        DsqlCluster cluster = cluster();
        startsSlowly(cluster);
        recordWhetherShutdownReturnedWhenDropped(cluster);

        plane.provision(cluster, readies::add);
        assertTrue(startBegun.await(10, TimeUnit.SECONDS));
        stopFlociOnceTheStartHasBegun(plane);

        verify(databases, timeout(5_000)).stop(cluster, true);
        shutdown.get().get(10, TimeUnit.SECONDS);
        assertEquals(List.of(false), shutdownReturnedWhenDropped, "the start finished before Floci stopped");
    }

    @Test
    void shutdownWaitsForADeletionStillRunning() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("memory"), databases, endpoint);
        DsqlCluster cluster = cluster();
        when(databases.rolesToDrop(cluster)).thenAnswer(invocation -> {
            startBegun.countDown();
            assertTrue(startMayFinish.await(10, TimeUnit.SECONDS));
            return List.of();
        });
        recordWhetherShutdownReturnedWhenDropped(cluster);
        CountDownLatch gone = new CountDownLatch(1);

        plane.deprovision(cluster, false, roles -> { }, gone::countDown);
        assertTrue(startBegun.await(10, TimeUnit.SECONDS));
        stopFlociOnceTheStartHasBegun(plane);

        shutdown.get().get(10, TimeUnit.SECONDS);
        assertEquals(List.of(false), shutdownReturnedWhenDropped, "the deletion finished before Floci stopped");
        assertEquals(0, gone.getCount());
    }

    /** A start the server refuses, as it refuses a wrong superuser password, leaves the cluster not ready. */
    @Test
    void aStartTheServerRefusesLeavesTheClusterNotReady() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("memory"), databases, endpoint);
        DsqlCluster cluster = cluster();
        when(databases.start(cluster)).thenThrow(new SQLException("password authentication failed", "28P01"));
        CountDownLatch reported = new CountDownLatch(1);

        plane.provision(cluster, ready -> {
            readies.add(ready);
            reported.countDown();
        });

        assertTrue(reported.await(10, TimeUnit.SECONDS));
        assertEquals(List.of(false), readies, "so the cluster is FAILED");
        verify(endpoint, never()).register(any(), any());
    }

    /**
     * A FAILED cluster whose server refuses the deletion is deleted anyway once its backend names
     * what may remain there, as AWS deletes a FAILED cluster.
     */
    @Test
    void aFailedClusterWhoseServerRefusesTheDeletionIsDeletedAnyway() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("memory"), databases, endpoint);
        DsqlCluster cluster = cluster();
        when(databases.rolesToDrop(cluster)).thenThrow(new SQLException("password authentication failed", "28P01"));
        when(databases.leftoversOfFailed(cluster)).thenReturn(Optional.of("database dsql_abcdefghijklmnopqrstuvwxyz"));
        CountDownLatch gone = new CountDownLatch(1);

        plane.deprovision(cluster, true, roles -> { }, gone::countDown);

        assertTrue(gone.await(10, TimeUnit.SECONDS), "the deletion finishes");
        verify(databases, never()).stop(any(), anyBoolean());
    }

    /** What purging an account waits for: the answer comes once the database is dropped, and says when it was not. */
    @Test
    void aDeletionOnTheCallersThreadAnswersWhetherTheDatabaseIsGone() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("persistent"), databases, endpoint);
        DsqlCluster cluster = cluster();
        when(databases.rolesToDrop(cluster)).thenReturn(List.of("dabc_app"));
        List<List<String>> saved = new CopyOnWriteArrayList<>();

        assertTrue(plane.deprovisionNow(cluster, false, saved::add));

        verify(endpoint).unregister(cluster);
        verify(databases).stop(cluster, true);
        assertEquals(List.of(List.of("dabc_app")), saved);

        doThrow(new IllegalStateException("no Docker")).when(databases).stop(cluster, true);
        assertFalse(plane.deprovisionNow(cluster, false, saved::add));
    }

    @Test
    void aResetSeesAStartThatIsNotOverYet() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("persistent"), databases, endpoint);
        DsqlCluster cluster = cluster();
        startsSlowly(cluster);

        plane.provision(cluster, readies::add);
        assertTrue(startBegun.await(10, TimeUnit.SECONDS));

        assertEquals(1, plane.awaitWork(Duration.ofMillis(50)).size());
        startMayFinish.countDown();
        assertEquals(List.of(), plane.awaitWork(Duration.ofSeconds(10)));
        assertEquals(List.of(true), readies);
    }

    // Catches: a reset that forgets a database of this process because its backend does not answer, at once or on the
    // second try.
    @Test
    void aResetGivesUpOnlyADatabaseThisProcessDoesNotHold() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("persistent"), databases, endpoint);
        DsqlCluster cluster = cluster();
        when(databases.givesUpForReset(cluster, false)).thenReturn(true);
        when(databases.rolesToDrop(cluster)).thenReturn(List.of());

        assertTrue(plane.deprovisionForReset(cluster, false, roles -> { }), "stored, not started here");
        verify(databases, never()).stop(any(), anyBoolean());

        plane.provision(cluster, readies::add);
        assertEquals(List.of(), plane.awaitWork(Duration.ofSeconds(10)));
        doThrow(new IllegalStateException("no Docker")).when(databases).stop(cluster, true);
        assertFalse(plane.deprovisionForReset(cluster, false, roles -> { }));
        assertFalse(plane.deprovisionForReset(cluster, false, roles -> { }));
        doNothing().when(databases).stop(cluster, true);
        assertTrue(plane.deprovisionForReset(cluster, false, roles -> { }));
        verify(databases, times(3)).stop(cluster, true);
        verify(endpoint, times(4)).unregister(cluster);
    }

    /** What can end a cluster. */
    private enum End { SHUTDOWN, DELETION, DELETION_WHILE_STARTING, ACCOUNT_CLOSED, RESET }

    // Catches: a run in memory drops the database and the roles that a cluster on its state directory still uses.
    @ParameterizedTest
    @EnumSource(End.class)
    void aRunInMemoryKeepsTheDatabaseOfAClusterItFoundAtItsStartAndDropsThatOfOneItMade(End end) throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("memory"), databases, endpoint);
        DsqlCluster found = cluster();
        DsqlCluster made = cluster();
        made.setIdentifier("made");
        made.setArn(found.getArn() + "-made");
        when(databases.rolesToDrop(any())).thenReturn(List.of("a_role"));
        plane.foundAtStart(found);

        for (DsqlCluster cluster : List.of(found, made)) {
            if (end == End.DELETION_WHILE_STARTING) {
                when(databases.start(cluster)).thenAnswer(started -> {
                    assertTrue(plane.deprovisionNow(cluster, false, roles -> { }));
                    return null;
                });
            }
            plane.provision(cluster, readies::add);
        }
        assertEquals(List.of(), plane.awaitWork(Duration.ofSeconds(10)));
        for (DsqlCluster cluster : List.of(found, made)) {
            switch (end) {
                case DELETION -> plane.deprovision(cluster, false, roles -> { }, () -> { });
                case ACCOUNT_CLOSED -> assertTrue(plane.deprovisionNow(cluster, false, roles -> { }));
                case RESET -> assertTrue(plane.deprovisionForReset(cluster, false, roles -> { }));
                case SHUTDOWN, DELETION_WHILE_STARTING -> { }
            }
        }
        plane.onStop(null);

        verify(databases, atLeastOnce()).stop(found, false);
        verify(databases, never()).stop(found, true);
        verify(databases, never()).rolesToDrop(found);
        verify(databases, atLeastOnce()).stop(made, true);
        verify(databases, never()).stop(made, false);
    }

    @Test
    void withPersistentStorageADeletionDropsTheDatabaseOfAClusterFoundAtTheStart() throws Exception {
        DsqlDataPlane plane = new DsqlDataPlane(config("persistent"), databases, endpoint);
        DsqlCluster cluster = cluster();
        when(databases.rolesToDrop(cluster)).thenReturn(List.of());
        plane.foundAtStart(cluster);

        assertTrue(plane.deprovisionNow(cluster, false, roles -> { }));

        verify(databases).stop(cluster, true);
    }

    /**
     * Stops Floci on another thread and lets the start or deletion go on once the shutdown has
     * stopped the endpoint, so the shutdown is past its first step when the work finishes.
     */
    private void stopFlociOnceTheStartHasBegun(DsqlDataPlane plane) {
        doAnswer(invocation -> {
            startMayFinish.countDown();
            return null;
        }).when(endpoint).stop();
        shutdown.set(CompletableFuture.runAsync(() -> plane.onStop(null)));
    }

    /** Records, when the cluster's data is dropped, whether the shutdown had already returned. */
    private void recordWhetherShutdownReturnedWhenDropped(DsqlCluster cluster) {
        doAnswer(invocation -> {
            CompletableFuture<Void> stopping = shutdown.get();
            shutdownReturnedWhenDropped.add(stopping != null && stopping.isDone());
            return null;
        }).when(databases).stop(cluster, true);
    }

    private void startsSlowly(DsqlCluster cluster) throws Exception {
        when(databases.start(cluster)).thenAnswer(invocation -> {
            startBegun.countDown();
            assertTrue(startMayFinish.await(10, TimeUnit.SECONDS));
            return null;
        });
        when(databases.rolesToDrop(cluster)).thenReturn(List.of());
    }

    private static EmulatorConfig config(String storageMode) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dsql().mock()).thenReturn(false);
        when(config.storage().mode()).thenReturn(storageMode);
        return config;
    }

    private static DsqlCluster cluster() {
        DsqlCluster cluster = new DsqlCluster();
        cluster.setIdentifier("abcdefghijklmnopqrstuvwxyz");
        cluster.setArn("arn:aws:dsql:eu-west-1:111122223333:cluster/abcdefghijklmnopqrstuvwxyz");
        cluster.setEndpoint("abcdefghijklmnopqrstuvwxyz.dsql.eu-west-1.on.aws");
        return cluster;
    }
}
