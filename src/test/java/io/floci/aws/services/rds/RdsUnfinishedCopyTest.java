package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.ClusterReadReplicaRequest;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.stubbing.Answer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A database that is filled from another one is creating until it has all of it, and failed if Floci stops before. */
class RdsUnfinishedCopyTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final String INSTANCES = "rds-instances.json";
    private static final String CLUSTERS = "rds-clusters.json";
    private static final String UNFINISHED = "rds-unfinished-copies.json";
    private static final String COPY_ARN = "arn:aws:rds:eu-west-1:123456789012:cluster:copy";
    private static final JsonMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * Every request that makes a database out of another one's data; "source" has it, "copy" gets it. A cluster asks
     * for deletion protection.
     */
    private enum Way {
        SNAPSHOT(false, "snapshot snap") {
            @Override
            void copy(RdsService service) {
                service.createDbSnapshot("snap", "source");
                service.restoreDbInstanceFromDbSnapshot("copy", "snap", null, null, false, null, List.of(), Map.of());
            }
        },
        POINT_IN_TIME(false, "DB instance source") {
            @Override
            void copy(RdsService service) {
                service.restoreDbInstanceToPointInTime(new PointInTimeRestoreRequest("copy", "source", null, null, null,
                        true, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, Map.of()), REGION);
            }
        },
        READ_REPLICA(false, "DB instance source") {
            @Override
            void copy(RdsService service) {
                service.createDbInstanceReadReplica(new ReadReplicaRequest("copy", "source", null, null, null, null,
                        null, null, null, null, null, null, null, null, null, Map.of()), REGION);
            }
        },
        GREEN(false, "DB instance source") {
            @Override
            void copy(RdsService service) {
                service.createBlueGreenDeployment(new RdsService.BlueGreenDeploymentRequest("deployment",
                        "arn:aws:rds:us-east-1:123456789012:db:source", null, null, null, null, null, null, Map.of()),
                        REGION);
            }
        },
        CLUSTER_SNAPSHOT(true, "cluster snapshot snap") {
            @Override
            void copy(RdsService service) {
                service.createDbClusterSnapshot("snap", "source", Map.of());
                service.restoreDbClusterFromSnapshot("copy", "snap", "aurora-postgresql", null, null, null, null, null,
                        null, null, null, true, null, REGION, null);
            }
        },
        CLUSTER_POINT_IN_TIME(true, "DB cluster source") {
            @Override
            void copy(RdsService service) {
                service.restoreDbClusterToPointInTime("copy", "source", null, null, null, true, null, null, null, null,
                        null, true, Map.of(), REGION, null);
            }
        },
        CLUSTER_REPLICA(true, "arn:aws:rds:us-east-1:123456789012:cluster:source") {
            @Override
            void copy(RdsService service) {
                service.createDbClusterReadReplica(new ClusterReadReplicaRequest("copy",
                        "arn:aws:rds:us-east-1:123456789012:cluster:source", "aurora-postgresql", "16.3", null, null,
                        null, null, false, null, null, null, false, null, null, null, false, null, null, false, null,
                        null, true, Map.of()), REGION, null);
            }
        },
        GLOBAL_SECONDARY(true, "DB cluster source") {
            @Override
            void copy(RdsService service) {
                service.createGlobalCluster("global", "source", null, null, null, null, null, Map.of(), REGION);
                service.createDbClusterInGlobalCluster("global", "copy", "aurora-postgresql", null, null, null, null,
                        false, null, null, null, false, "eu-west-1", null, null, null, false, null, null, false, null,
                        true, Map.of());
            }
        };

        private final boolean cluster;
        private final String source;

        Way(boolean cluster, String source) {
            this.cluster = cluster;
            this.source = source;
        }

        abstract void copy(RdsService service);
    }

    /** The stores of one Floci. */
    private static final class Disk {
        private final Map<String, AccountAwareStorageBackend<Object>> stores = new HashMap<>();
        private final Map<String, TypeReference<Map<String, Object>>> types = new HashMap<>();

        private StorageFactory factory() {
            StorageFactory factory = mock(StorageFactory.class);
            when(factory.create(eq("rds"), any(), any())).thenAnswer(call -> {
                String name = call.getArgument(1);
                types.put(name, call.getArgument(2));
                return stores.computeIfAbsent(name, ignored -> spy(AccountAwareStorageBackend.inMemory(ACCOUNT)));
            });
            return factory;
        }

        /** What a Floci that stops at this moment leaves behind. */
        private Disk copy() {
            Disk copy = new Disk();
            copy.types.putAll(types);
            stores.forEach((name, store) -> {
                AccountAwareStorageBackend<Object> copied = AccountAwareStorageBackend.inMemory(ACCOUNT);
                MAPPER.readValue(MAPPER.writeValueAsString(store.scanAllAccountsWithRawKeys()), types.get(name))
                        .forEach((key, value) -> copied.putForAccount(key.substring(0, 12), key.substring(13), value));
                copy.stores.put(name, copied);
            });
            return copy;
        }

        private DbInstance copiedInstance() {
            return stores.get(INSTANCES).scanAllAccounts().stream().map(DbInstance.class::cast)
                    .filter(instance -> !"source".equals(instance.getDbInstanceIdentifier())).findFirst().orElseThrow();
        }

        private DbCluster copiedCluster() {
            return stores.get(CLUSTERS).scanAllAccounts().stream().map(DbCluster.class::cast)
                    .filter(cluster -> !"source".equals(cluster.getDbClusterIdentifier())).findFirst().orElseThrow();
        }

        private boolean hasTheCopy(boolean cluster) {
            return stores.get(cluster ? CLUSTERS : INSTANCES).scanAllAccounts().size() > 1;
        }

        private DbInstanceStatus statusOfTheCopy(boolean cluster) {
            return cluster ? copiedCluster().getStatus() : copiedInstance().getStatus();
        }

        private List<Object> unfinished() {
            return stores.get(UNFINISHED).scanAllAccounts();
        }
    }

    private EmulatorConfig config;
    private Ec2Service ec2Service;
    private final Disk disk = new Disk();
    private final RdsContainerManager containers = containers();

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().rds().proxyBasePort()).thenReturn(7000);
        when(config.services().rds().proxyMaxPort()).thenReturn(7099);
        when(config.services().rds().mock()).thenReturn(false);
        ec2Service = mock(Ec2Service.class);
        when(ec2Service.resolveDefaultVpcId(any())).thenReturn("vpc-default");
        when(ec2Service.describeSubnets(any(), anyList(), any())).thenAnswer(call -> List.of("a", "b").stream()
                .map(zone -> {
                    Subnet subnet = new Subnet();
                    subnet.setSubnetId("subnet-" + zone);
                    subnet.setVpcId("vpc-default");
                    subnet.setAvailabilityZone(call.getArgument(0) + zone);
                    return subnet;
                }).toList());
    }

    private static RdsContainerManager containers() {
        RdsContainerManager containers = mock(RdsContainerManager.class);
        AtomicInteger port = new AtomicInteger(5432);
        when(containers.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> new RdsContainerHandle("container of " + call.getArgument(1), call.getArgument(0),
                        call.getArgument(1), "localhost", port.getAndIncrement()));
        when(containers.createPostgresSnapshot(any(), any())).thenReturn("DUMP");
        when(containers.isDockerReachable()).thenReturn(true);
        return containers;
    }

    private RdsService service(RdsContainerManager manager, Disk stores) {
        return new RdsService(manager, mock(RdsProxyManager.class), ec2Service, new RegionResolver(REGION, ACCOUNT),
                config, stores.factory(), null, null, null, null, null, null);
    }

    private RdsService withSource(boolean cluster) {
        return withSource(cluster, containers, disk);
    }

    private RdsService withSource(boolean cluster, RdsContainerManager containers, Disk disk) {
        RdsService service = service(containers, disk);
        if (cluster) {
            service.createDbCluster("source", "aurora-postgresql", "16.3", "admin", "password", "app", false, null);
        } else {
            service.createDbInstance("source", "postgres", "16.3", "admin", "password", "app", "db.t3.medium", 20,
                    false, null, null, null, null, false);
        }
        return service;
    }

    private void whileCopying(Runnable check) {
        doAnswer(call -> {
            check.run();
            return null;
        }).when(containers).restorePostgresSnapshot(any(), any(), any());
    }

    /** What is left where Floci stops while {@code way} copies. */
    private Disk stoppedWhileCopying(Way way) {
        AtomicReference<Disk> stopped = new AtomicReference<>();
        whileCopying(() -> stopped.set(disk.copy()));
        way.copy(withSource(way.cluster));
        return stopped.get();
    }

    private static void assertRefused(String code, String part, Executable request) {
        AwsException refusal = assertThrows(AwsException.class, request);
        assertEquals(code, refusal.getErrorCode());
        assertTrue(refusal.getMessage().contains(part), refusal.getMessage());
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aCopyIsCreatingUntilItsEndAndFailedForGoodWhereFlociStoppedBefore(Way way) {
        Disk stopped = stoppedWhileCopying(way);

        assertEquals(DbInstanceStatus.AVAILABLE, disk.statusOfTheCopy(way.cluster));
        assertEquals(List.of(), disk.unfinished());
        assertEquals(DbInstanceStatus.CREATING, stopped.statusOfTheCopy(way.cluster));
        assertEquals(List.of(way.source), stopped.unfinished());

        // Twice, as the first start could take away what tells the second.
        for (int start = 0; start < 2; start++) {
            RdsContainerManager after = containers();
            RdsService restarted = service(after, stopped);
            String container = way.cluster ? stopped.copiedCluster().getContainerId()
                    : stopped.copiedInstance().getContainerId();
            restarted.restorePersistedRuntime();
            String id;
            if (way.cluster) {
                DbCluster copy = stopped.copiedCluster();
                id = copy.getDbClusterIdentifier();
                restarted.ensureClusterBackend(id,
                        new RegionResolver(REGION, ACCOUNT).regionOf(copy.getDbClusterArn()));
            } else {
                id = stopped.copiedInstance().getDbInstanceIdentifier();
                restarted.ensureInstanceBackend(id, REGION);
            }

            assertEquals(DbInstanceStatus.FAILED, stopped.statusOfTheCopy(way.cluster));
            assertEquals(List.of(way.source), stopped.unfinished());
            verify(after, never()).tryStart(any(), eq(id), any(), any(), any(), any(), any(), any(), any(), any());
            verify(after).tryStart(any(), eq("source"), any(), any(), any(), any(), any(), any(), any(), any());
            if (start == 0) {
                verify(after).stop(argThat(handle -> container.equals(handle.getContainerId())));
            }
            stopped = stopped.copy();
        }
    }

    /** The record names no container yet, and the delete finds what there is of one by the volume's name. */
    @ParameterizedTest
    @EnumSource(value = Way.class, names = {"SNAPSHOT", "POINT_IN_TIME", "READ_REPLICA", "GREEN"})
    void aCopyWhoseContainerStillStartedWhenFlociStoppedIsFailedAndDeletedWithItsVolume(Way way) {
        RdsService service = withSource(false);
        AtomicReference<Disk> stopped = new AtomicReference<>();
        doAnswer(call -> {
            stopped.set(disk.copy());
            return new RdsContainerHandle("container of the copy", call.getArgument(0), "localhost", 5400);
        }).when(containers).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        way.copy(service);

        DbInstance starting = stopped.get().copiedInstance();
        assertEquals(DbInstanceStatus.CREATING, starting.getStatus());
        assertEquals(List.of(way.source), stopped.get().unfinished());
        assertNull(starting.getContainerId());
        RdsContainerManager after = containers();
        RdsService restarted = service(after, stopped.get());
        restarted.restorePersistedRuntime();
        assertEquals(DbInstanceStatus.FAILED, stopped.get().statusOfTheCopy(false));
        verify(after, never()).tryStart(any(), eq(starting.getDbInstanceIdentifier()), any(), any(), any(), any(),
                any(), any(), any(), any());

        restarted.deleteDbInstance(starting.getDbInstanceIdentifier(), REGION);

        verify(after).stopForDelete(starting.getDbInstanceArn(), starting.getDockerVolumeName());
        verify(after).removeVolume(starting.getDbInstanceArn(), starting.getContainerStorageResourceId(),
                starting.getDockerVolumeName());
        assertFalse(stopped.get().hasTheCopy(false));
        assertEquals(List.of(), stopped.get().unfinished());
    }

    /** An image that does not know the store says available at its next start, or a user stops the database there. */
    @ParameterizedTest
    @CsvSource({"SNAPSHOT, AVAILABLE", "SNAPSHOT, STOPPED", "CLUSTER_SNAPSHOT, AVAILABLE", "CLUSTER_SNAPSHOT, STOPPED"})
    void aHalfFilledDatabaseIsFailedWhateverAnEarlierVersionHasMadeOfIt(Way way, DbInstanceStatus meanwhile) {
        Disk stopped = stoppedWhileCopying(way);
        if (way.cluster) {
            stopped.copiedCluster().setStatus(meanwhile);
        } else {
            stopped.copiedInstance().setStatus(meanwhile);
        }

        service(containers(), stopped).restorePersistedRuntime();

        assertEquals(DbInstanceStatus.FAILED, stopped.statusOfTheCopy(way.cluster));
    }

    @Test
    void nothingTakesAnInstanceThatHasNotAllItsData() {
        RdsService service = withSource(false);
        AtomicReference<Disk> stopped = new AtomicReference<>();
        whileCopying(() -> {
            assertNothingTakesTheInstance(service, "it is being filled from snapshot snap");
            stopped.set(disk.copy());
        });
        Way.SNAPSHOT.copy(service);
        service.createDbSnapshot("later", "copy");

        RdsContainerManager after = containers();
        RdsService restarted = service(after, stopped.get());
        restarted.restorePersistedRuntime();
        assertNothingTakesTheInstance(restarted, "Floci stopped while it was being filled from snapshot snap");

        restarted.deleteDbInstance("copy", REGION, false);
        assertEquals(List.of("source"), restarted.listDbInstances(null).stream()
                .map(DbInstance::getDbInstanceIdentifier).toList());
        assertEquals(List.of(), stopped.get().unfinished());
        assertEquals(List.of(), stopped.get().stores.get("rds-instance-automated-backups.json").scanAllAccounts());
        verify(after, never()).createPostgresSnapshot(eq("container of copy"), any());
        verify(after).removeVolume(any(), any(), any());
    }

    private static void assertNothingTakesTheInstance(RdsService service, String why) {
        String state = "InvalidDBInstanceState";
        assertRefused(state, why, () -> service.createDbSnapshot("half", "copy"));
        assertRefused(state, "", () -> service.modifyDbInstance("copy", "new-password", null, null, null, null, REGION,
                null, DbInstanceSettings.unchanged(), null));
        assertRefused(state, "", () -> service.rebootDbInstance("copy", REGION));
        assertRefused(state, "", () -> service.stopDbInstance("copy", null, REGION));
        assertRefused(state, "", () -> service.deleteDbInstance("copy", REGION, true, "half"));
        assertRefused(state, "", () -> service.createDbInstanceReadReplica(new ReadReplicaRequest("half", "copy", null,
                null, null, null, null, null, null, null, null, null, null, null, null, Map.of()), REGION));
        assertRefused(state, "", () -> service.restoreDbInstanceToPointInTime(new PointInTimeRestoreRequest("half",
                "copy", null, null, null, true, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, Map.of()), REGION));
    }

    @Test
    void nothingTakesAClusterThatHasNotAllItsData() {
        RdsService service = withSource(true);
        AtomicReference<Disk> stopped = new AtomicReference<>();
        whileCopying(() -> {
            disk.copiedCluster().setDeletionProtection(false);
            assertNothingTakesTheCluster(service, "it is being filled from cluster snapshot snap");
            stopped.set(disk.copy());
        });
        Way.CLUSTER_SNAPSHOT.copy(service);
        service.createDbClusterSnapshot("later", "copy", Map.of());

        RdsContainerManager after = containers();
        RdsService restarted = service(after, stopped.get());
        restarted.restorePersistedRuntime();
        assertNothingTakesTheCluster(restarted, "Floci stopped while it was being filled from cluster snapshot snap");

        restarted.deleteDbCluster("copy", REGION, false);
        assertEquals(List.of("source"), restarted.listDbClusters(null).stream()
                .map(DbCluster::getDbClusterIdentifier).toList());
        assertEquals(List.of(), stopped.get().unfinished());
        assertEquals(List.of(), stopped.get().stores.get("rds-cluster-automated-backups.json").scanAllAccounts());
        verify(after, never()).createPostgresSnapshot(eq("container of copy"), any());
        verify(after).removeVolume(any(), any(), any());
    }

    private static void assertNothingTakesTheCluster(RdsService service, String why) {
        String state = "InvalidDBClusterStateFault";
        assertRefused(state, why, () -> service.modifyDbCluster("copy", "new-password", null, null, null, null, null,
                null, null, false, false, REGION, null));
        assertRefused(state, "", () -> service.createDbClusterSnapshot("half", "copy", Map.of()));
        assertRefused(state, "", () -> service.rebootDbCluster("copy", REGION));
        assertRefused(state, why, () -> service.createGlobalCluster("half", "copy", null, null, null, null, null,
                Map.of(), REGION));
        assertRefused(state, "", () -> service.stopDbCluster("copy", REGION));
        assertRefused(state, "", () -> service.deleteDbCluster("copy", REGION, true, "half"));
        assertRefused(state, "", () -> service.createDbInstance("member", "aurora-postgresql", "16.3", null, null, null,
                "db.r6g.large", 20, false, null, null, "copy"));
        assertRefused(state, "", () -> service.restoreDbClusterToPointInTime("half", "copy", null, null, null, true,
                null, null, null, null, null, false, Map.of(), REGION, null));
    }

    @Test
    void aGlobalClusterTakesNoPrimaryThatHasNotAllItsData() {
        RdsService service = withSource(true);
        AtomicReference<Disk> stopped = new AtomicReference<>();
        whileCopying(() -> {
            assertNotPromoted(service, "it is being filled from DB cluster source");
            stopped.set(disk.copy());
        });
        Way.GLOBAL_SECONDARY.copy(service);
        service.switchoverGlobalCluster("global", COPY_ARN, REGION);

        RdsService restarted = service(containers(), stopped.get());
        restarted.restorePersistedRuntime();
        String why = "Floci stopped while it was being filled from DB cluster source";
        assertNotPromoted(restarted, why);

        // An earlier version has promoted it.
        restarted.describeGlobalCluster("global").getMembers()
                .forEach(member -> member.setWriter(member.getDbClusterArn().equals(COPY_ARN)));
        assertRefused("InvalidDBClusterStateFault", why, () -> restarted.createDbClusterInGlobalCluster("global",
                "third", "aurora-postgresql", null, null, null, null, false, null, null, null, false, "ap-south-1",
                null, null, null, false, null, null, false, null, false, Map.of()));
    }

    private static void assertNotPromoted(RdsService service, String why) {
        assertRefused("InvalidDBClusterStateFault", why,
                () -> service.failoverGlobalCluster("global", COPY_ARN, true, null, REGION));
        assertRefused("InvalidDBClusterStateFault", why,
                () -> service.switchoverGlobalCluster("global", COPY_ARN, REGION));
        assertTrue(service.describeGlobalCluster("global").findPrimary().orElseThrow().getDbClusterArn()
                .endsWith(":cluster:source"));
    }

    @ParameterizedTest
    @EnumSource(value = Way.class, names = {"CLUSTER_.*", "GLOBAL_.*"}, mode = EnumSource.Mode.MATCH_ANY)
    void aProtectedClusterThatStaysHalfFilledCanBeDeleted(Way way) {
        RdsService service = withSource(true);
        String region = way == Way.GLOBAL_SECONDARY ? "eu-west-1" : REGION;
        Executable protectedDelete = () -> service.deleteDbCluster("copy", region);
        AtomicReference<Disk> stopped = new AtomicReference<>();
        whileCopying(() -> {
            assertRefused("InvalidParameterCombination", "Cannot delete protected Cluster", protectedDelete);
            stopped.set(disk.copy());
        });
        way.copy(service);
        assertRefused("InvalidParameterCombination", "Cannot delete protected Cluster", protectedDelete);

        RdsService restarted = service(containers(), stopped.get());
        restarted.restorePersistedRuntime();
        if (way == Way.GLOBAL_SECONDARY) {
            restarted.removeFromGlobalCluster("global", COPY_ARN, REGION);
        }
        restarted.deleteDbCluster("copy", region);

        assertThrows(NoSuchElementException.class, () -> stopped.get().copiedCluster());
        assertEquals(List.of(), stopped.get().unfinished());
    }

    /** Whatever write is the last before a stop: noted while data is missing, never both noted and available. */
    @ParameterizedTest
    @EnumSource(Way.class)
    void aStopAfterAnyWriteLeavesAHalfFilledDatabaseNotedAndAFullOneNotFailed(Way way) {
        RdsService service = withSource(way.cluster);
        AtomicBoolean filled = new AtomicBoolean();
        AtomicInteger full = new AtomicInteger();
        whileCopying(() -> filled.set(true));
        Answer<Object> thenStop = call -> {
            Object result = call.callRealMethod();
            Disk stopped = disk.copy();
            if (stopped.hasTheCopy(way.cluster)) {
                boolean noted = !stopped.unfinished().isEmpty();
                assertTrue(noted || filled.get(), "half filled without a note");
                assertFalse(noted && stopped.statusOfTheCopy(way.cluster) == DbInstanceStatus.AVAILABLE,
                        "available and noted");
                if (!noted) {
                    full.incrementAndGet();
                    assertFullAndProtectedAfterAStart(way, stopped);
                }
            }
            return result;
        };
        AccountAwareStorageBackend<Object> notes = disk.stores.get(UNFINISHED);
        doAnswer(thenStop).when(notes).putAllDurablyForAccount(any(), any());
        doAnswer(thenStop).when(notes).deleteForAccount(any(), any());
        doAnswer(thenStop).when(disk.stores.get(way.cluster ? CLUSTERS : INSTANCES)).putForAccount(any(), any(), any());

        way.copy(service);

        assertTrue(full.get() > 1, "a stop before and one after it says available");
    }

    private void assertFullAndProtectedAfterAStart(Way way, Disk stopped) {
        RdsService restarted = service(containers(), stopped);
        restarted.restorePersistedRuntime();
        assertEquals(DbInstanceStatus.AVAILABLE, stopped.statusOfTheCopy(way.cluster));
        if (way.cluster) {
            assertRefused("InvalidParameterCombination", "Cannot delete protected Cluster",
                    () -> restarted.deleteDbCluster("copy", way == Way.GLOBAL_SECONDARY ? "eu-west-1" : REGION));
        }
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aNoteThatStaysOnTheDiskFailsTheCopyAndLeavesNoDatabase(Way way) {
        RdsService service = withSource(way.cluster);
        doThrow(new UncheckedIOException(new IOException("disk full"))).when(disk.stores.get(UNFINISHED))
                .flushOrThrow();

        AwsException failure = assertThrows(AwsException.class, () -> way.copy(service));

        assertTrue(failure.getMessage().contains("disk full"), failure.getMessage());
        assertEquals(1, disk.stores.get(way.cluster ? CLUSTERS : INSTANCES).scanAllAccounts().size());
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aCopyThatFailsLeavesNeitherTheDatabaseNorTheNote(Way way) {
        RdsService service = withSource(way.cluster);
        doThrow(new IllegalStateException("no copy")).when(containers).restorePostgresSnapshot(any(), any(), any());

        assertThrows(AwsException.class, () -> way.copy(service));

        assertEquals(1, disk.stores.get(way.cluster ? CLUSTERS : INSTANCES).scanAllAccounts().size());
        assertEquals(List.of(), disk.unfinished());
    }

    /** Someone deletes the half filled database and makes another one of its name before the copy ends or fails. */
    @ParameterizedTest
    @EnumSource(Way.class)
    void aCopyWhoseNameAnotherDatabaseHasByNowLeavesThatOneAlone(Way way) {
        for (boolean fails : List.of(true, false)) {
            Disk disk = new Disk();
            RdsContainerManager containers = containers();
            RdsService service = withSource(way.cluster, containers, disk);
            String region = way == Way.GLOBAL_SECONDARY ? "eu-west-1" : REGION;
            AtomicReference<Object> other = new AtomicReference<>();
            doAnswer(call -> {
                if (way.cluster) {
                    disk.copiedCluster().setDeletionProtection(false);
                    if (way == Way.GLOBAL_SECONDARY) {
                        service.removeFromGlobalCluster("global", disk.copiedCluster().getDbClusterArn(), REGION);
                    }
                    service.deleteDbCluster("copy", region);
                    other.set(service.createDbCluster("copy", "aurora-postgresql", "16.3", "other", "password", "app",
                            false, null, null, null, false, region, null, null, null, false, null, null, false, null,
                            true));
                } else {
                    String id = disk.copiedInstance().getDbInstanceIdentifier();
                    service.deleteDbInstance(id, region);
                    other.set(service.createDbInstance(id, "postgres", "16.3", "other", "password", "app",
                            "db.t3.medium", 20, false, null, null, null, null, false));
                }
                if (fails) {
                    throw new IllegalStateException("no such container");
                }
                return null;
            }).when(containers).restorePostgresSnapshot(any(), any(), any());

            assertThrows(AwsException.class, () -> way.copy(service));

            if (way.cluster) {
                assertSame(other.get(), disk.copiedCluster());
                assertTrue(disk.copiedCluster().isDeletionProtection());
            } else {
                assertSame(other.get(), disk.copiedInstance());
            }
            assertEquals(DbInstanceStatus.AVAILABLE, disk.statusOfTheCopy(way.cluster));
        }
    }

    @Test
    void aStartForgetsTheNoteOfADatabaseThatIsNotStored() {
        RdsService service = withSource(false);
        disk.stores.get(UNFINISHED).putForAccount(ACCOUNT, "db-GONE", "snapshot snap");

        service.restorePersistedRuntime();

        assertEquals(List.of(), disk.unfinished());
        assertEquals(DbInstanceStatus.AVAILABLE, service.getDbInstance("source").getStatus());
    }
}
