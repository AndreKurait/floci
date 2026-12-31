package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A new instance whose volume was still being set up when Floci stopped gets a new volume at the next start, and no
 * other instance does. No start removes a volume.
 */
class RdsVolumeSetupTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final String ID = "new-db";
    private static final String ARN = "arn:aws:rds:us-east-1:123456789012:db:new-db";

    /** The two ways a new instance starts: CreateDBInstance answers before its database runs, a stack waits for it. */
    private enum Create {
        REQUEST {
            @Override
            void begin(RdsService service, String engine, String version) {
                service.beginCreateDbInstance(ID, engine, version, "admin", "password", "app", "db.t3.micro", 20, false,
                        null, null, null, null, false, false, null, Map.of(), List.of(), null, null, true,
                        DbInstanceSettings.defaults(), null, null, null);
            }
        },
        STACK {
            @Override
            void begin(RdsService service, String engine, String version) {
                service.createDbInstance(ID, engine, version, "admin", "password", "app", "db.t3.micro", 20, false,
                        null, null, null);
            }
        };

        abstract void begin(RdsService service, String engine, String version);

        void begin(RdsService service) {
            begin(service, "mysql", "8.0");
        }

        /** Ends once the start of the instance has ended. */
        void run(RdsService service) {
            begin(service);
            finishStarts(service);
        }
    }

    /** The volumes of one Docker, which outlive every Floci. */
    private final Set<String> volumes = ConcurrentHashMap.newKeySet();
    private final EmulatorConfig config = RdsDisk.config();
    private final RdsDisk disk = new RdsDisk();
    private final RdsContainerManager containers = containers();
    private final RdsProxyManager proxies = mock(RdsProxyManager.class);
    private final List<RdsService> services = new ArrayList<>();

    @AfterEach
    void stopStarts() {
        services.forEach(RdsService::shutdownInstanceStarts);
    }

    private RdsContainerManager containers() {
        RdsContainerManager manager = mock(RdsContainerManager.class);
        when(manager.setsUpNewVolume(any(), any())).thenAnswer(call -> !volumes.contains(call.<String>getArgument(1)));
        when(manager.isDockerReachable()).thenReturn(true);
        onStart(manager, () -> { });
        return manager;
    }

    /** {@code during} runs once the container of an instance has its volume. */
    private void onStart(RdsContainerManager manager, Runnable during) {
        doAnswer(call -> {
            volumes.add(call.getArgument(3));
            during.run();
            return new RdsContainerHandle("container on " + call.getArgument(3), call.getArgument(0), "localhost",
                    3306);
        }).when(manager).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private RdsService service(RdsContainerManager manager, RdsProxyManager proxyManager, RdsDisk stores) {
        RdsService service = stores.service(manager, proxyManager, RdsDisk.ec2Service(), config);
        services.add(service);
        return service;
    }

    private RdsService start(RdsContainerManager manager, RdsDisk stores) {
        RdsService service = service(manager, mock(RdsProxyManager.class), stores);
        service.restorePersistedRuntime();
        finishStarts(service);
        return service;
    }

    private static void finishStarts(RdsService service) {
        service.checkReset();
        service.afterReset();
    }

    private static DbInstance instance(RdsDisk stores) {
        return stores.copiedInstance();
    }

    /** What a Floci leaves behind that is killed while the volume of the instance is being set up. */
    private RdsDisk killedDuringSetup(Create create) {
        AtomicReference<RdsDisk> killed = new AtomicReference<>();
        onStart(containers, () -> killed.set(disk.copy()));
        create.run(service(containers, proxies, disk));
        return killed.get();
    }

    private static void verifyStartedOn(RdsContainerManager manager, String volume, int starts) {
        verify(manager, times(starts)).tryStart(any(), eq(ID), any(), eq(volume), any(), any(), any(), any(), any(),
                any());
    }

    private static void verifyNothingStarted(RdsContainerManager manager) {
        verify(manager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private static void verifyNoVolumeRemoved(RdsContainerManager manager) {
        verify(manager, never()).removeVolume(any(), any(), any());
    }

    private static void verifyNobodyLetIn(RdsProxyManager proxyManager) {
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(), any(),
                any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(Create.class)
    void anInstanceKilledWhileItsVolumeIsSetUpGetsANewVolumeAndKeepsTheOldOne(Create create) {
        RdsDisk killed = killedDuringSetup(create);
        String half = instance(killed).getDockerVolumeName();
        String resourceId = instance(killed).getDbiResourceId();
        assertEquals(DbInstanceStatus.CREATING, instance(killed).getStatus());
        assertEquals(half, instance(killed).getVolumeBeingSetUp());
        assertEquals(List.of(half), killed.volumeSetups());

        RdsContainerManager after = containers();
        start(after, killed);

        DbInstance again = instance(killed);
        assertEquals(DbInstanceStatus.AVAILABLE, again.getStatus());
        assertNotEquals(half, again.getDockerVolumeName());
        assertTrue(again.getDockerVolumeName().contains(again.getVolumeId()), again.getDockerVolumeName());
        assertEquals(resourceId, again.getDbiResourceId());
        assertNull(again.getVolumeBeingSetUp());
        assertEquals(List.of(), killed.volumeSetups());
        verify(after).stopForDelete(ARN, half);
        verifyStartedOn(after, half, 0);
        verifyStartedOn(after, again.getDockerVolumeName(), 1);
        verify(after).awaitListening(eq(again.getContainerId()), any(), any());
        verifyNoVolumeRemoved(after);
    }

    /** The note is off the disk before the first client gets in, the record says available later. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aKillAfterTheServerIsReadyKeepsTheVolume(Create create) {
        RdsService service = service(containers, proxies, disk);
        AtomicReference<RdsDisk> whenLetIn = new AtomicReference<>();
        doAnswer(call -> {
            whenLetIn.set(disk.copy());
            return null;
        }).when(proxies).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(), any(), any(), any(),
                any(), any(), any());

        create.run(service);

        RdsDisk killed = whenLetIn.get();
        String volume = instance(killed).getDockerVolumeName();
        assertEquals(DbInstanceStatus.CREATING, instance(killed).getStatus());
        assertEquals(List.of(), killed.volumeSetups());
        RdsContainerManager after = containers();
        start(after, killed);
        assertEquals(volume, instance(killed).getDockerVolumeName());
        assertEquals(DbInstanceStatus.AVAILABLE, instance(killed).getStatus());
        verifyStartedOn(after, volume, 1);
        verify(after, never()).stopForDelete(any(), any());
        verifyNoVolumeRemoved(after);
    }

    /** Whatever write is the last before a kill, the next start has the instance available on a whole volume. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aKillAfterAnyWriteIsMendedByTheNextStart(Create create) {
        RdsService service = service(containers, proxies, disk);
        Set<String> whole = ConcurrentHashMap.newKeySet();
        doAnswer(call -> whole.add(instance(disk).getDockerVolumeName())).when(containers)
                .awaitListening(any(), any(), any());
        AtomicInteger kills = new AtomicInteger();
        Answer<Object> thenKill = call -> {
            Object result = call.callRealMethod();
            RdsDisk killed = disk.copy();
            if (!killed.stores.get(RdsDisk.INSTANCES).scanAllAccounts().isEmpty()) {
                kills.incrementAndGet();
                String volume = instance(killed).getDockerVolumeName();
                boolean made = volumes.contains(volume);
                start(containers(), killed);
                assertEquals(DbInstanceStatus.AVAILABLE, instance(killed).getStatus());
                assertEquals(!made || whole.contains(volume), volume.equals(instance(killed).getDockerVolumeName()));
                if (!made) {
                    volumes.remove(volume);
                }
            }
            return result;
        };
        AccountAwareStorageBackend<Object> notes = disk.stores.get(RdsDisk.VOLUME_SETUPS);
        doAnswer(thenKill).when(notes).putAllDurablyForAccount(any(), any());
        doAnswer(thenKill).when(notes).deleteForAccount(any(), any());
        doAnswer(thenKill).when(disk.stores.get(RdsDisk.INSTANCES)).putForAccount(any(), any(), any());

        create.run(service);

        assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
        assertEquals(3, kills.get(), "after the first record, after the note is off and after the last record");
    }

    /**
     * Both halves of the note have to be there: an earlier version drops the one in the record and leaves the file.
     * One that left the address of the server beside them may have let a client in.
     */
    @ParameterizedTest
    @CsvSource({"false, false, CREATING, false", "true, false, CREATING, false", "false, true, CREATING, false",
            "true, false, FAILED, false", "false, false, FAILED, false", "true, true, FAILED, true",
            "true, true, AVAILABLE, false", "true, true, STOPPED, false"})
    void anyOtherInstanceKeepsItsVolume(boolean inTheFile, boolean inTheRecord, DbInstanceStatus status,
                                        boolean withAnAddress) {
        RdsDisk killed = killedDuringSetup(Create.REQUEST);
        DbInstance stored = instance(killed);
        String volume = stored.getDockerVolumeName();
        stored.setStatus(status);
        if (!inTheRecord) {
            stored.setVolumeBeingSetUp(null);
        }
        if (!inTheFile) {
            killed.stores.get(RdsDisk.VOLUME_SETUPS).deleteForAccount(ACCOUNT, stored.getDbiResourceId());
        }
        if (withAnAddress) {
            leaveFailedWithAnAddress(stored);
        }

        RdsContainerManager after = containers();
        RdsService service = start(after, killed);
        if (status == DbInstanceStatus.STOPPED) {
            service.startDbInstance(ID, REGION);
        }

        assertEquals(volume, instance(killed).getDockerVolumeName());
        assertEquals(DbInstanceStatus.AVAILABLE, instance(killed).getStatus());
        assertNull(instance(killed).getVolumeBeingSetUp());
        verifyStartedOn(after, volume, 1);
        verify(after, never()).stopForDelete(any(), any());
        verifyNoVolumeRemoved(after);
    }

    /** A volume that Docker has already, or does not tell about, was not made by this create. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aVolumeThatWasThereBeforeIsNeverReplaced(Create create) {
        doAnswer(call -> false).when(containers).setsUpNewVolume(any(), any());
        RdsDisk killed = killedDuringSetup(create);
        String volume = instance(killed).getDockerVolumeName();
        assertNull(instance(killed).getVolumeBeingSetUp());
        assertEquals(List.of(), killed.volumeSetups());

        RdsContainerManager after = containers();
        start(after, killed);

        assertEquals(volume, instance(killed).getDockerVolumeName());
        verifyStartedOn(after, volume, 1);
    }

    /** As when Docker does not answer, or has a container of the name that this Floci did not make. */
    @Test
    void anInstanceWhoseOldContainerStaysIsFailedAndSetUpByALaterStart() {
        RdsDisk killed = killedDuringSetup(Create.STACK);
        String half = instance(killed).getDockerVolumeName();
        RdsContainerManager without = containers();
        doThrow(new IllegalStateException("not ours")).when(without).stopForDelete(any(), any());

        RdsService service = start(without, killed);

        assertEquals(DbInstanceStatus.FAILED, instance(killed).getStatus());
        assertEquals(half, instance(killed).getDockerVolumeName());
        assertEquals(List.of(half), killed.volumeSetups());
        verifyNothingStarted(without);
        AwsRefusals.assertRefused("InvalidDBInstanceState", 400, "DB instance new-db is not in available state: the"
                + " set-up of its database did not end, and its volume " + half + " may be unfinished. The next start"
                + " of Floci sets it up on a new volume.", () -> service.rebootDbInstance(ID, REGION));

        RdsContainerManager after = containers();
        start(after, killed);

        assertEquals(DbInstanceStatus.AVAILABLE, instance(killed).getStatus());
        assertNotEquals(half, instance(killed).getDockerVolumeName());
        verifyStartedOn(after, half, 0);
        verifyNoVolumeRemoved(after);
    }

    /** One new volume for a set-up that failed by itself; the second one is left to the user. */
    @Test
    void aSetUpThatFailsTwiceIsNotStartedAgain() {
        onStart(containers, () -> {
            throw new IllegalStateException("the server stopped");
        });
        Create.REQUEST.run(service(containers, proxies, disk));
        String first = instance(disk).getDockerVolumeName();
        assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());
        assertEquals(List.of(first), disk.volumeSetups());

        RdsDisk stopped = disk.copy();
        RdsContainerManager second = containers();
        onStart(second, () -> {
            throw new IllegalStateException("the server stopped");
        });
        start(second, stopped);
        String last = instance(stopped).getDockerVolumeName();
        assertNotEquals(first, last);
        assertEquals(DbInstanceStatus.FAILED, instance(stopped).getStatus());

        RdsContainerManager third = containers();
        RdsService service = start(third, stopped.copy());

        assertEquals(DbInstanceStatus.FAILED, service.getDbInstance(ID).getStatus());
        assertEquals(last, service.getDbInstance(ID).getDockerVolumeName());
        verifyNothingStarted(third);
        AwsRefusals.assertRefused("InvalidDBInstanceState", 400, "DB instance new-db is not in available state: the"
                + " set-up of its database did not end, and its volume " + last + " may be unfinished. Delete it and"
                + " create it again.", () -> service.rebootDbInstance(ID, REGION));
        service.deleteDbInstance(ID, REGION);
        verify(third).removeVolume(any(), any(), eq(last));
    }

    /** Two quick restarts of Floci are no failure of the server. */
    @Test
    void aSetUpThatIsCutOffTwiceStartsOnceMore() {
        RdsDisk killed = killedDuringSetup(Create.REQUEST);
        String first = instance(killed).getDockerVolumeName();
        AtomicReference<RdsDisk> again = new AtomicReference<>();
        RdsContainerManager second = containers();
        onStart(second, () -> again.set(killed.copy()));
        start(second, killed);
        String cutOff = instance(again.get()).getDockerVolumeName();

        start(containers(), again.get());

        assertEquals(DbInstanceStatus.AVAILABLE, instance(again.get()).getStatus());
        assertEquals(3, Set.of(first, cutOff, instance(again.get()).getDockerVolumeName()).size());
    }

    /** Killed between the record with the new volume's name and the note of it, or before a volume was ever made. */
    @ParameterizedTest
    @CsvSource({"true, CREATING", "false, CREATING", "true, FAILED"})
    void anInstanceWhoseVolumeDockerDoesNotHaveIsSetUpOnIt(boolean noted, DbInstanceStatus status) {
        RdsDisk killed = killedDuringSetup(Create.STACK);
        DbInstance stored = instance(killed);
        stored.setStatus(status);
        stored.setDockerVolumeName("floci-rds-never-made");
        stored.setVolumeBeingSetUp(noted ? "floci-rds-never-made" : null);
        AtomicReference<RdsDisk> again = new AtomicReference<>();
        RdsContainerManager after = containers();
        onStart(after, () -> again.set(killed.copy()));

        start(after, killed);

        assertEquals(List.of("floci-rds-never-made"), again.get().volumeSetups());
        assertEquals("floci-rds-never-made", instance(killed).getDockerVolumeName());
        assertEquals(DbInstanceStatus.AVAILABLE, instance(killed).getStatus());
        verify(after).awaitListening(eq("container on floci-rds-never-made"), any(), any());
    }

    /** The record is creating and noted until Floci is gone, and nobody was let in. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aStopDuringTheSetUpLeavesTheInstanceToTheNextStart(Create create) throws Exception {
        CountDownLatch waits = new CountDownLatch(1);
        waitUntilUnwanted(containers, waits);
        RdsService service = service(containers, proxies, disk);
        CompletableFuture<Void> creation = CompletableFuture.runAsync(() -> create.begin(service));
        assertTrue(waits.await(10, TimeUnit.SECONDS));
        assertNull(instance(disk).getContainerHost());

        // In the order of a stop of Floci: the teardown ends the waits before the starts are shut down.
        service.beginShutdown();
        service.beginTeardown();

        if (create == Create.REQUEST) {
            creation.join();
        } else {
            CompletionException failure = assertThrows(CompletionException.class, creation::join);
            AwsRefusals.assertRefused("ServiceUnavailable", 503, "Floci stopped while it set up DB instance new-db."
                    + " Its next start sets the instance up again.", rethrow(failure));
        }
        RdsDisk stopped = disk.copy();
        String half = instance(stopped).getDockerVolumeName();
        assertEquals(DbInstanceStatus.CREATING, instance(stopped).getStatus());
        assertEquals(List.of(half), stopped.volumeSetups());
        verify(containers).stopByRuntimeId(ARN);
        verifyNobodyLetIn(proxies);
        verifyNoVolumeRemoved(containers);

        start(containers(), stopped);
        assertEquals(DbInstanceStatus.AVAILABLE, instance(stopped).getStatus());
        assertNotEquals(half, instance(stopped).getDockerVolumeName());
    }

    private static Executable rethrow(CompletionException failure) {
        return () -> {
            throw failure.getCause();
        };
    }

    /** Lets a wait for the server last until it is given up. */
    private static void waitUntilUnwanted(RdsContainerManager manager, CountDownLatch waits) {
        doAnswer(call -> {
            BooleanSupplier wanted = call.getArgument(2);
            waits.countDown();
            while (wanted.getAsBoolean()) {
                Thread.onSpinWait();
            }
            return true;
        }).when(manager).awaitListening(any(), any(), any());
    }

    /** The instance is let go as before the reset, so its volume is one that nobody may replace. */
    @Test
    void aResetThatIsRefusedOpensTheInstanceAndEndsItsNote() throws Exception {
        CountDownLatch waits = new CountDownLatch(1);
        waitUntilUnwanted(containers, waits);
        RdsService service = service(containers, proxies, disk);
        Create.REQUEST.begin(service);
        assertTrue(waits.await(10, TimeUnit.SECONDS));

        service.checkReset();
        service.cancelResetCheck();

        assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
        assertNull(instance(disk).getVolumeBeingSetUp());
        assertEquals(List.of(), disk.volumeSetups());
    }

    /** RDS Data and the endpoints ask for the backend of an instance whatever its status is. */
    @ParameterizedTest
    @EnumSource(value = DbInstanceStatus.class, names = {"CREATING", "FAILED"})
    void nobodyGetsIntoAnInstanceThatIsNotSetUp(DbInstanceStatus status) {
        RdsDisk killed = killedDuringSetup(Create.REQUEST);
        instance(killed).setStatus(status);
        RdsContainerManager after = containers();
        RdsProxyManager afterwards = mock(RdsProxyManager.class);
        RdsService service = service(after, afterwards, killed);

        DbInstance asked = service.ensureInstanceBackend(ID, REGION);

        assertEquals(status, asked.getStatus());
        assertNull(asked.getContainerHost());
        verifyNothingStarted(after);
        verifyNobodyLetIn(afterwards);
    }

    @Test
    void aFailedSetUpIsNeitherRebootedNorModifiedAndGoesWithItsVolume() {
        onStart(containers, () -> {
            throw new IllegalStateException("the server stopped");
        });
        RdsService service = service(containers, proxies, disk);
        Create.REQUEST.run(service);
        String volume = instance(disk).getDockerVolumeName();
        for (Executable request : List.<Executable>of(() -> service.rebootDbInstance(ID, REGION),
                () -> service.createDbSnapshot("snap", ID),
                () -> service.modifyDbInstance(ID, "new-password", null, null, null, null, REGION, null,
                        DbInstanceSettings.unchanged(), null))) {
            AwsRefusals.assertRefused("InvalidDBInstanceState", 400, "DB instance new-db is not in available state: the"
                    + " set-up of its database did not end, and its volume " + volume + " may be unfinished. The next"
                    + " start of Floci sets it up on a new volume.", request);
            assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());
        }

        service.deleteDbInstance(ID, REGION, false);

        verifyStartedOn(containers, volume, 1);
        verify(containers).removeVolume(any(), any(), eq(volume));
        assertEquals(List.of(), disk.volumeSetups());
        assertTrue(service.listDbInstances(null).isEmpty());
    }

    /** The database is new and empty, but a backup that the delete keeps can be restored. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aDeleteDuringTheFirstStartKeepsItsBackup(Create create) {
        RdsService service = service(containers, proxies, disk);
        when(containers.createPostgresSnapshot(any(), any())).thenReturn("DUMP");
        deleteDuringTheStart(service, () -> { });

        createAndDelete(create, service);

        verify(containers).createPostgresSnapshot("starting", "admin");
        verify(containers).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertDeleted(service, disk, true);
        verifyNobodyLetIn(proxies);
    }

    /** Nothing was started for the instance then, in this run of Floci or in the one that was killed. */
    @ParameterizedTest
    @CsvSource({"REQUEST, false", "REQUEST, true", "STACK, true"})
    void aDeleteBeforeTheVolumeIsMadeKeepsItsBackup(Create create, boolean killed) {
        RdsService service = service(containers, proxies, disk);
        when(containers.createPostgresSnapshot(any(), any())).thenReturn("DUMP");
        AtomicReference<RdsDisk> deleting = new AtomicReference<>();
        AccountAwareStorageBackend<Object> instances = disk.stores.get(RdsDisk.INSTANCES);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (first.getAndSet(false)) {
                service.deleteDbInstance(ID, REGION, false);
                deleting.set(disk.copy());
            }
            return result;
        }).when(instances).putForAccount(any(), any(), any());
        createAndDelete(create, service);
        RdsDisk left = killed ? deleting.get() : disk;
        RdsContainerManager manager = containers;
        RdsService last = service;
        if (killed) {
            volumes.clear();
            manager = containers();
            when(manager.createPostgresSnapshot(any(), any())).thenReturn("DUMP");
            last = start(manager, left);
        }

        verify(manager).createPostgresSnapshot(any(), eq("admin"));
        verify(manager).removeVolume(any(), any(), any());
        assertDeleted(last, left, true);
    }

    /** Its volume may be unfinished, and nothing is in it: the delete does not start a server on it, and ends. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aDeleteThatWasCutOffWithTheSetUpEndsWithoutABackup(Create create) {
        RdsService service = service(containers, proxies, disk);
        AtomicReference<RdsDisk> killed = new AtomicReference<>();
        deleteDuringTheStart(service, () -> killed.set(disk.copy()));
        createAndDelete(create, service);
        String half = instance(killed.get()).getDockerVolumeName();
        assertEquals(DbInstanceStatus.DELETING, instance(killed.get()).getStatus());

        RdsContainerManager after = containers();
        RdsService next = start(after, killed.get());

        verifyNothingStarted(after);
        verify(after).removeVolume(any(), any(), eq(half));
        assertDeleted(next, killed.get(), false);
    }

    @Test
    void aFailedFirstStartLeavesNoBackup() {
        onStart(containers, () -> {
            throw new IllegalStateException("the server stopped");
        });
        RdsService service = service(containers, proxies, disk);
        createAndDelete(Create.REQUEST, service);
        assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());

        service.deleteDbInstance(ID, REGION, false);

        verify(containers).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertDeleted(service, disk, false);
    }

    private void deleteDuringTheStart(RdsService service, Runnable then) {
        onStart(containers, () -> {
            when(containers.getActiveHandle(ARN))
                    .thenReturn(new RdsContainerHandle("starting", ARN, "localhost", 5432));
            service.deleteDbInstance(ID, REGION, false);
            then.run();
        });
    }

    /** No modify takes such an instance, so nobody could turn its protection off. */
    @Test
    void deletionProtectionDoesNotKeepAnInstanceWhoseFirstStartFailed() {
        RdsService service = service(containers, proxies, disk);
        onStart(containers, () -> {
            instance(disk).setDeletionProtection(true);
            AwsRefusals.assertRefused("InvalidParameterCombination", "Cannot delete protected DB Instance, please"
                    + " disable deletion protection and try again.", () -> service.deleteDbInstance(ID, REGION));
            throw new IllegalStateException("the server stopped");
        });
        Create.REQUEST.run(service);
        assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());

        service.deleteDbInstance(ID, REGION);

        assertDeleted(service, disk, false);
    }

    /** Without Docker a new instance is available without a server, but not on a volume that may be unfinished. */
    @ParameterizedTest
    @CsvSource({"postgres, 16.3", "mysql, 8.0"})
    void anInstanceWhoseDockerGoesAwayDuringTheSetUpIsSetUpAgain(String engine, String version) {
        doAnswer(call -> {
            volumes.add(call.getArgument(3));
            return engine.equals("postgres") ? null : new RdsContainerHandle("gone", ARN, "localhost", 3306);
        }).when(containers).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        when(containers.awaitListening(any(), any(), any())).thenAnswer(call -> {
            when(containers.isDockerReachable()).thenReturn(false);
            return engine.equals("postgres");
        });
        RdsService service = service(containers, proxies, disk);
        Create.REQUEST.begin(service, engine, version);
        finishStarts(service);
        String half = instance(disk).getDockerVolumeName();
        assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());
        assertEquals(List.of(half), disk.volumeSetups());
        verifyNobodyLetIn(proxies);

        RdsDisk stopped = disk.copy();
        start(containers(), stopped);

        assertEquals(DbInstanceStatus.AVAILABLE, instance(stopped).getStatus());
        assertNotEquals(half, instance(stopped).getDockerVolumeName());
    }

    /** One ping may go unanswered on a busy machine. */
    @ParameterizedTest
    @CsvSource({"REQUEST, postgres, 16.3", "REQUEST, mysql, 8.0", "STACK, postgres, 16.3", "STACK, mysql, 8.0"})
    void aServerThatAnswersIsAvailableWhateverDockerSays(Create create, String engine, String version) {
        onStart(containers, () -> when(containers.isDockerReachable()).thenReturn(false));
        when(containers.awaitListening(any(), any(), any())).thenReturn(true);
        RdsService service = service(containers, proxies, disk);

        create.begin(service, engine, version);
        finishStarts(service);

        assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
        assertEquals("localhost", instance(disk).getContainerHost());
        assertEquals(List.of(), disk.volumeSetups());
    }

    /** Only a volume that this start sets up can be left unfinished. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aSlowServerOnAVolumeThatWasThereIsLeftToFinishWhateverDockerSays(Create create) {
        doAnswer(call -> false).when(containers).setsUpNewVolume(any(), any());
        onStart(containers, () -> when(containers.isDockerReachable()).thenReturn(false));

        create.run(service(containers, proxies, disk));

        assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
        assertEquals("localhost", instance(disk).getContainerHost());
    }

    /** Whatever its next start does: of a database without data, a deletion takes no snapshot. */
    @ParameterizedTest
    @CsvSource({"true, false", "true, true", "false, false"})
    void aDatabaseThatAClientMayHaveUsedCountsAsHoldingData(boolean inTheFile, boolean parameterGroupRefused) {
        RdsDisk killed = killedDuringSetup(Create.REQUEST);
        leaveFailedWithAnAddress(instance(killed));
        if (!inTheFile) {
            killed.stores.get(RdsDisk.VOLUME_SETUPS).deleteForAccount(ACCOUNT, instance(killed).getDbiResourceId());
        }
        String volume = instance(killed).getDockerVolumeName();
        RdsContainerManager after = containers();
        doAnswer(call -> null).when(after).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        when(after.refusedParameterGroup(ARN)).thenReturn(parameterGroupRefused);
        when(after.isDockerReachable()).thenReturn(parameterGroupRefused);

        RdsService service = start(after, killed);

        verifyStartedOn(after, volume, 1);
        assertEquals(volume, instance(killed).getDockerVolumeName());
        assertNull(service.snapshotImpossibleReason(instance(killed)));
        assertFalse(instance(killed).isBackendRefusedFirstStart());
    }

    /** As an earlier version did when it could not stop the container of a first start that failed. */
    private static void leaveFailedWithAnAddress(DbInstance stored) {
        stored.setStatus(DbInstanceStatus.FAILED);
        stored.setBackendRefusedFirstStart(true);
        stored.setContainerId("still-running");
        stored.setContainerHost("localhost");
        stored.setContainerPort(3306);
    }

    /**
     * The server may finish its set-up later. RDS Data connects to the address of the record, and what it wrote then
     * would be left behind on the former volume.
     */
    @ParameterizedTest
    @CsvSource({"mysql, 8.0, false", "mysql, 8.0, true", "postgres, 16.3, true"})
    void aFailedInstanceWhoseContainerStillRunsHasNoAddress(String engine, String version, boolean serverWasReady) {
        RdsService service = service(containers, proxies, disk);
        if (serverWasReady) {
            doThrow(new UncheckedIOException(new IOException("disk full")))
                    .when(disk.stores.get(RdsDisk.VOLUME_SETUPS)).flushOrThrow();
        } else {
            doThrow(new IllegalStateException("Docker went away")).when(containers)
                    .awaitListening(any(), any(), any());
        }
        doThrow(new IllegalStateException("no answer")).when(containers).stopByRuntimeId(any());

        Create.REQUEST.begin(service, engine, version);
        finishStarts(service);

        String half = instance(disk).getDockerVolumeName();
        assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());
        assertEquals("container on " + half, instance(disk).getContainerId());
        assertNull(service.ensureInstanceBackend(ID, REGION).getContainerHost());
        assertEquals(0, instance(disk).getContainerPort());
        verifyStartedOn(containers, half, 1);
        verifyNobodyLetIn(proxies);
        if (!serverWasReady) {
            RdsContainerManager after = containers();
            start(after, disk);
            assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
            assertNotEquals(half, instance(disk).getDockerVolumeName());
            verify(after).stopForDelete(ARN, half);
        }
    }

    /** Creates a PostgreSQL instance, whose data a kept backup holds; a stack is told when it was deleted meanwhile. */
    private static void createAndDelete(Create create, RdsService service) {
        try {
            create.begin(service, "postgres", "16.3");
        } catch (AwsException gone) {
            assertEquals("DBInstanceNotFound", gone.getErrorCode());
        }
        finishStarts(service);
    }

    private static void assertDeleted(RdsService service, RdsDisk stores, boolean withBackup) {
        assertTrue(service.listDbInstances(null).isEmpty());
        assertEquals(List.of(), stores.volumeSetups());
        assertEquals(withBackup ? List.of(true) : List.of(), stores.stores.get("rds-instance-automated-backups.json")
                .scanAllAccounts().stream().map(backup -> ((DbInstanceAutomatedBackup) backup).isDataSaved()).toList());
    }

    /** The server refused the parameter group before anybody could connect: a reboot starts it, as on AWS. */
    @ParameterizedTest
    @EnumSource(Create.class)
    void aFirstStartRefusedByTheParameterGroupIsRebooted(Create create) {
        doAnswer(call -> null).when(containers).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        when(containers.refusedParameterGroup(ARN)).thenReturn(true);
        RdsService service = service(containers, proxies, disk);
        create.run(service);
        assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
        assertEquals(List.of(), disk.volumeSetups());

        onStart(containers, () -> { });
        service.rebootDbInstance(ID, REGION);
        service.ensureInstanceBackend(ID, REGION);

        assertEquals("container on " + instance(disk).getDockerVolumeName(), instance(disk).getContainerId());
    }

    @ParameterizedTest
    @EnumSource(Create.class)
    void nothingStartsWithoutTheNoteOnDisk(Create create) {
        RdsService service = service(containers, proxies, disk);
        doThrow(new UncheckedIOException(new IOException("disk full"))).when(disk.stores.get(RdsDisk.VOLUME_SETUPS))
                .putAllDurablyForAccount(any(), any());

        assertThrows(UncheckedIOException.class, () -> create.run(service));

        verifyNothingStarted(containers);
        assertTrue(service.listDbInstances(null).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Create.class)
    void nobodyIsLetInWhileTheNoteStaysOnDisk(Create create) {
        RdsService service = service(containers, proxies, disk);
        AccountAwareStorageBackend<Object> notes = disk.stores.get(RdsDisk.VOLUME_SETUPS);
        doThrow(new UncheckedIOException(new IOException("disk full"))).when(notes).flushOrThrow();

        if (create == Create.STACK) {
            assertThrows(UncheckedIOException.class, () -> create.run(service));
            assertTrue(service.listDbInstances(null).isEmpty());
        } else {
            create.run(service);
            assertEquals(DbInstanceStatus.FAILED, instance(disk).getStatus());
            assertEquals("InvalidDBInstanceState", assertThrows(AwsException.class,
                    () -> service.rebootDbInstance(ID, REGION)).getErrorCode());
        }

        verifyNobodyLetIn(proxies);
    }

    @Test
    void anInstanceOfAStackThatDoesNotStartLeavesNeitherARecordNorANote() {
        onStart(containers, () -> {
            throw new IllegalStateException("the server stopped");
        });
        RdsService service = service(containers, proxies, disk);

        assertThrows(IllegalStateException.class, () -> Create.STACK.run(service));

        assertTrue(service.listDbInstances(null).isEmpty());
        assertEquals(List.of(), disk.volumeSetups());
    }

    /** What the record says of its container is what RDS Data connects to. */
    @Test
    void theRecordNamesNoServerWhileItsVolumeIsSetUp() {
        AtomicBoolean waited = new AtomicBoolean();
        doAnswer(call -> {
            waited.set(true);
            assertNull(instance(disk).getContainerHost());
            assertFalse(disk.volumeSetups().isEmpty());
            return true;
        }).when(containers).awaitListening(any(), any(), any());

        Create.STACK.run(service(containers, proxies, disk));

        assertTrue(waited.get());
        assertEquals("localhost", instance(disk).getContainerHost());
        assertEquals(List.of(), disk.volumeSetups());
    }

    /** A copy has its own note, which fails it. */
    @Test
    void aCopyIsNotNotedAsBeingSetUp() {
        RdsService service = service(containers, proxies, disk);
        service.createDbInstance("source", "postgres", "16.3", "admin", "password", "app", "db.t3.medium", 20, false,
                null, null, null);
        when(containers.createPostgresSnapshot(any(), any())).thenReturn("DUMP");
        service.createDbSnapshot("snap", "source");
        Answer<Object> noted = call -> {
            assertEquals(List.of(), disk.volumeSetups());
            assertEquals(List.of("snapshot snap"), disk.unfinished());
            return true;
        };
        doAnswer(noted).when(containers).awaitListening(any(), any(), any());

        service.restoreDbInstanceFromDbSnapshot(ID, "snap", null, null, false, null, List.of(), Map.of());

        assertEquals(DbInstanceStatus.AVAILABLE, instance(disk).getStatus());
    }
}
