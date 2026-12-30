package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A delete with {@code DeleteAutomatedBackups=false} removes a PostgreSQL database only once its automated backup is
 * stored with the data, whether its container runs or not.
 */
@ResourceLock(ParallelLocks.PORTS)
class RdsRetainedBackupTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";

    private final RdsContainerManager containers = mock(RdsContainerManager.class);
    private final InMemoryStorageFactory stores = new InMemoryStorageFactory(ACCOUNT);
    private RdsService rds;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().rds().proxyBasePort()).thenReturn(7000);
        when(config.services().rds().proxyMaxPort()).thenReturn(7099);
        when(config.services().rds().mock()).thenReturn(false);
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.resolveDefaultVpcId(any())).thenReturn("vpc-default");
        when(ec2.describeSubnets(any(), anyList(), any())).thenReturn(Stream.of("a", "b").map(zone -> {
            Subnet subnet = new Subnet();
            subnet.setSubnetId("subnet-" + zone);
            subnet.setVpcId("vpc-default");
            subnet.setAvailabilityZone(REGION + zone);
            return subnet;
        }).toList());
        containersStart(true);
        when(containers.createPostgresSnapshot(any(), any())).thenReturn("DUMP");
        when(containers.isDockerReachable()).thenReturn(true);
        for (String file : List.of("rds-instances.json", "rds-clusters.json", "rds-instance-automated-backups.json",
                "rds-cluster-automated-backups.json", "rds-snapshot-data.json")) {
            stores.withStore(file, spy(AccountAwareStorageBackend.inMemory(ACCOUNT)));
        }
        rds = new RdsService(containers, mock(RdsProxyManager.class), ec2, new RegionResolver(REGION, ACCOUNT), config,
                stores, null, null, null, null, null, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theDataOfAStoppedDatabaseIsInTheBackupItsDeleteKeeps(boolean cluster) {
        String arn = createOrders(cluster);
        String resourceId = resourceId(cluster);
        stop(cluster);
        clearInvocations(containers);

        delete(cluster, false);

        InOrder order = inOrder(containers);
        order.verify(containers).tryStart(eq(arn), any(), any(), any(), any(), any(), any(), any(), any(), any());
        order.verify(containers).createPostgresSnapshot("container of orders", "admin");
        order.verify(containers, atLeastOnce()).stopByRuntimeId(arn);
        order.verify(containers).removeVolume(eq(arn), any(), any());
        restore(cluster, resourceId);
        verify(containers).restorePostgresSnapshot("container of restored", "admin", "DUMP");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStoppedDatabaseWhoseDataCannotBeKeptStays(boolean cluster) {
        String arn = createOrders(cluster);
        stop(cluster);
        String code = cluster ? "InvalidDBClusterStateFault" : "InvalidDBInstanceState";
        String named = cluster ? "DB cluster orders" : "DB instance orders";

        String refusal = "Failed to save the automated backup of " + named + ": %s. To delete it without that backup,"
                + " set DeleteAutomatedBackups to true.";

        containersStart(false);
        AwsRefusals.assertRefused(code, refusal.formatted("its database could not be started"),
                () -> delete(cluster, false));
        when(containers.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("no such image"));
        AwsRefusals.assertRefused(code, refusal.formatted("no such image"), () -> delete(cluster, false));
        assertEquals(DbInstanceStatus.STOPPED, status(cluster));

        containersStart(true);
        doThrow(new IllegalStateException("no space left")).when(containers).createPostgresSnapshot(any(), any());
        clearInvocations(containers);
        AwsRefusals.assertRefused(code, refusal.formatted("no space left"), () -> delete(cluster, false));
        verify(containers).stopByRuntimeId(arn);

        doReturn("DUMP").when(containers).createPostgresSnapshot(any(), any());
        AccountAwareStorageBackend<Object> dumps = store("rds-snapshot-data.json");
        doThrow(new IllegalStateException("disk full")).when(dumps).put(anyString(), any());
        assertEquals("disk full",
                assertThrows(IllegalStateException.class, () -> delete(cluster, false)).getMessage());
        verify(containers, times(2)).stopByRuntimeId(arn);
        verify(containers, never()).removeVolume(any(), any(), any());
        assertEquals(DbInstanceStatus.STOPPED, status(cluster));

        delete(cluster, true);
        verify(containers).removeVolume(eq(arn), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeleteWhoseBackupIsNotStoredCanBeRepeated(boolean cluster) {
        createOrders(cluster);
        String resourceId = resourceId(cluster);
        AccountAwareStorageBackend<Object> backups = store(cluster ? "rds-cluster-automated-backups.json"
                : "rds-instance-automated-backups.json");
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(backups).put(anyString(), any());

        assertEquals("disk full",
                assertThrows(IllegalStateException.class, () -> delete(cluster, false)).getMessage());
        assertEquals(DbInstanceStatus.DELETING, status(cluster));
        delete(cluster, false);

        verify(containers, times(1)).createPostgresSnapshot(any(), any());
        restore(cluster, resourceId);
        verify(containers).restorePostgresSnapshot("container of restored", "admin", "DUMP");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeleteThatLeavesTheDatabaseKeepsNoBackupBesideIt(boolean cluster) {
        createOrders(cluster);
        AccountAwareStorageBackend<Object> databases = store(cluster ? "rds-clusters.json" : "rds-instances.json");
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(databases)
                .deleteForAccount(anyString(), anyString());

        assertThrows(IllegalStateException.class, () -> delete(cluster, false));
        assertEquals(0, keptBackups(cluster));
        delete(cluster, false);
        assertEquals(1, keptBackups(cluster));
    }

    /** Its volume is gone, so a container started for the copy would have an empty one. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStoppedDatabaseThatIsHalfDeletedIsNotStartedForItsBackup(boolean cluster) {
        String arn = createOrders(cluster);
        stop(cluster);
        AccountAwareStorageBackend<Object> databases = store(cluster ? "rds-clusters.json" : "rds-instances.json");
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(databases)
                .deleteForAccount(anyString(), anyString());
        assertThrows(IllegalStateException.class, () -> delete(cluster, true));
        verify(containers).removeVolume(eq(arn), any(), any());
        clearInvocations(containers);

        delete(cluster, false);

        verify(containers, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(containers, never()).createPostgresSnapshot(any(), any());
    }

    @Test
    void anInstanceWhoseFirstStartFailedHoldsNoDataAndIsDeleted() {
        when(containers.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("no such image"));
        rds.beginCreateDbInstance("orders", "postgres", "16.3", "admin", "password", "app", "db.t3.medium", 20, false,
                null, null, null, null, false, false, null, Map.of(), List.of(), null, null, true,
                DbInstanceSettings.defaults(), null, null, null);
        await().atMost(Duration.ofSeconds(10)).until(() -> status(false) == DbInstanceStatus.FAILED);

        delete(false, false);

        assertEquals(1, keptBackups(false));
        verify(containers).removeVolume(any(), any(), any());
        verify(containers, never()).createPostgresSnapshot(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aDatabaseThatNeverStartedHoldsNoDataAndIsDeleted(boolean cluster, boolean refusedParameterGroup) {
        containersStart(false);
        when(containers.refusedParameterGroup(any())).thenReturn(refusedParameterGroup);
        createOrders(cluster);
        retryStart(cluster);
        containersStart(true);
        clearInvocations(containers);

        delete(cluster, false);

        assertEquals(1, keptBackups(cluster));
        verify(containers, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDatabaseFirstStartedLaterHoldsDataFromThenOn(boolean cluster) {
        containersStart(false);
        createOrders(cluster);
        containersStart(true);
        retryStart(cluster);
        stop(cluster);

        delete(cluster, false);

        verify(containers).createPostgresSnapshot("container of orders", "admin");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theContainerOfTheCopyIsGoneWhenTheDeleteFailsAfterIt(boolean cluster) {
        String arn = createOrders(cluster);
        stop(cluster);
        AccountAwareStorageBackend<Object> databases = store(cluster ? "rds-clusters.json" : "rds-instances.json");
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(databases)
                .putForAccount(anyString(), anyString(), any());
        clearInvocations(containers);

        assertThrows(IllegalStateException.class, () -> delete(cluster, false));

        InOrder order = inOrder(containers);
        order.verify(containers).createPostgresSnapshot(any(), any());
        order.verify(containers).stopByRuntimeId(arn);
        verify(containers, never()).removeVolume(any(), any(), any());

        delete(cluster, false);
        assertEquals(1, keptBackups(cluster));
        verify(containers).removeVolume(eq(arn), any(), any());
    }

    private void containersStart(boolean start) {
        doAnswer(call -> start ? new RdsContainerHandle("container of " + call.getArgument(1), call.getArgument(0),
                call.getArgument(1), "localhost", 5432) : null).when(containers)
                .tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** Makes the database {@code orders} and returns its ARN. */
    private String createOrders(boolean cluster) {
        return cluster
                ? rds.createDbCluster("orders", "aurora-postgresql", "16.3", "admin", "password", "app", false, null)
                        .getDbClusterArn()
                : rds.createDbInstance("orders", "postgres", "16.3", "admin", "password", "app", "db.t3.medium", 20,
                        false, null, null, null, null, false).getDbInstanceArn();
    }

    private String resourceId(boolean cluster) {
        return cluster ? rds.getDbCluster("orders").getDbClusterResourceId()
                : rds.getDbInstance("orders").getDbiResourceId();
    }

    private DbInstanceStatus status(boolean cluster) {
        return cluster ? rds.getDbCluster("orders").getStatus() : rds.getDbInstance("orders").getStatus();
    }

    private void stop(boolean cluster) {
        if (cluster) {
            rds.stopDbCluster("orders", REGION);
        } else {
            rds.stopDbInstance("orders", null, REGION);
        }
    }

    private void retryStart(boolean cluster) {
        if (cluster) {
            rds.ensureClusterBackend("orders", REGION);
        } else {
            rds.ensureInstanceBackend("orders", REGION);
        }
    }

    private void delete(boolean cluster, boolean withBackups) {
        if (cluster) {
            rds.deleteDbCluster("orders", REGION, withBackups);
        } else {
            rds.deleteDbInstance("orders", REGION, withBackups);
        }
    }

    private void restore(boolean cluster, String resourceId) {
        if (cluster) {
            rds.restoreDbClusterToPointInTime("restored", null, resourceId, null, null, true, null, null, null, null,
                    null, false, Map.of(), REGION);
        } else {
            rds.restoreDbInstanceToPointInTime(new PointInTimeRestoreRequest("restored", null, resourceId, null, null,
                    true, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, Map.of()), REGION);
        }
    }

    private int keptBackups(boolean cluster) {
        return store(cluster ? "rds-cluster-automated-backups.json" : "rds-instance-automated-backups.json")
                .scan(key -> true).size();
    }

    private AccountAwareStorageBackend<Object> store(String file) {
        return stores.create("rds", file, null);
    }
}
