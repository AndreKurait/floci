package io.floci.aws.services.timestreaminfluxdb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.timestreaminfluxdb.TimestreamInfluxDbService.RestoreResult;
import io.floci.aws.services.timestreaminfluxdb.container.TimestreamInfluxDbContainerManager;
import io.floci.aws.services.timestreaminfluxdb.container.TimestreamInfluxDbContainerManager.InfluxDbEndpoint;
import io.floci.aws.services.timestreaminfluxdb.container.TimestreamInfluxDbContainerManager.InfluxDbSetup;
import io.floci.aws.services.timestreaminfluxdb.model.DbBackup;
import io.floci.aws.services.timestreaminfluxdb.model.DbCluster;
import io.floci.aws.services.timestreaminfluxdb.model.DbInstance;
import io.floci.aws.services.timestreaminfluxdb.model.DbParameterGroup;
import io.floci.aws.testing.StateResets;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TimestreamInfluxDbServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CURRENT_PREFIX = "floci-aws-timestream-influxdb-";
    private static final String LEGACY_PREFIX = "floci-timestream-influxdb-";
    private final AccountAwareStorageBackend<DbInstance> instances = AccountAwareStorageBackend.inMemory(ACCOUNT);

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private TimestreamInfluxDbContainerManager containerManager;
    private Executor executor = Runnable::run;
    private TimestreamInfluxDbService service;

    @BeforeEach
    void setUp() {
        containerManager = mock(TimestreamInfluxDbContainerManager.class);
        when(containerManager.isDockerReachable()).thenReturn(true);
        when(containerManager.volumeName(anyString())).thenAnswer(inv -> CURRENT_PREFIX + inv.getArgument(0));
        when(containerManager.legacyVolumeName(anyString())).thenAnswer(inv -> LEGACY_PREFIX + inv.getArgument(0));
        when(containerManager.start(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenReturn(new InfluxDbEndpoint("container-1", "localhost", 18086));
        when(containerManager.restart("container-1"))
                .thenReturn(new InfluxDbEndpoint("container-1", "localhost", 18086));
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        Secret secret = mock(Secret.class);
        when(secret.getArn()).thenReturn("arn:aws:secretsmanager:us-east-1:000000000000:secret:influx");
        when(secrets.createSecret(anyString(), anyString(), isNull(), anyString(), isNull(), isNull(), eq(REGION)))
                .thenReturn(secret);
        service = new TimestreamInfluxDbService(
                instances,
                AccountAwareStorageBackend.<DbCluster>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<DbParameterGroup>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<DbBackup>inMemory(ACCOUNT),
                new RegionResolver(REGION, ACCOUNT), secrets, objectMapper, containerManager, false,
                work -> executor.execute(work));
    }

    @Test
    void createInstanceStartsAContainerWithTheInitialAuthParametersAndBecomesAvailable() throws Exception {
        DbInstance created = service.createDbInstance(json("""
                {"name":"real-db","username":"operator","password":"password123","organization":"acme",
                 "bucket":"metrics","dbInstanceType":"db.influx.medium","allocatedStorage":20,
                 "vpcSubnetIds":["subnet-abc"],"vpcSecurityGroupIds":["sg-abc"]}
                """), REGION).resource();

        ArgumentCaptor<InfluxDbSetup> setup = ArgumentCaptor.forClass(InfluxDbSetup.class);
        verify(containerManager).start(eq(created.getId()), eq(CURRENT_PREFIX + created.getId()), eq(ACCOUNT), eq(REGION),
                setup.capture(), eq(Map.of()));
        assertEquals(new InfluxDbSetup("operator", "password123", "acme", "metrics"), setup.getValue());

        DbInstance stored = service.getDbInstance(json("{\"identifier\":\"" + created.getId() + "\"}"), REGION);
        assertEquals("AVAILABLE", stored.getStatus());
        assertEquals("localhost", stored.getEndpoint());
        assertEquals(18086, stored.getPort());
        assertEquals("container-1", stored.getContainerId());
    }

    @Test
    void instanceIsFailedWhenTheContainerDoesNotBecomeHealthy() throws Exception {
        doThrow(new IllegalStateException("not healthy")).when(containerManager).waitUntilReady(any());

        String id = createInstance("unhealthy-db", null).getId();

        assertEquals("FAILED", service.getDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION).getStatus());
    }

    @Test
    void instanceIsAvailableWithoutAContainerWhenNoDockerDaemonIsReachable() throws Exception {
        when(containerManager.isDockerReachable()).thenReturn(false);

        String id = createInstance("no-docker-db", null).getId();

        DbInstance stored = service.getDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);
        assertEquals("AVAILABLE", stored.getStatus());
        assertNull(stored.getContainerId());
        verify(containerManager, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyMap());
    }

    @Test
    void parameterGroupValuesReachTheContainerAsInfluxdEnvironment() throws Exception {
        String groupId = service.createDbParameterGroup(json("""
                {"name":"tuned","parameters":{"InfluxDBv2":{"logLevel":"debug",
                 "httpIdleTimeout":{"durationType":"minutes","value":5}}}}
                """), REGION).getId();

        createInstance("tuned-db", groupId);

        verify(containerManager).start(anyString(), anyString(), eq(ACCOUNT), eq(REGION), any(),
                eq(Map.of("INFLUXD_LOG_LEVEL", "debug", "INFLUXD_HTTP_IDLE_TIMEOUT", "5m")));
    }

    @Test
    void switchingParameterGroupRecreatesTheContainerWithoutSetup() throws Exception {
        String id = createInstance("switch-db", null).getId();
        String groupId = service.createDbParameterGroup(json("""
                {"name":"no-ui","parameters":{"InfluxDBv2":{"uiDisabled":true}}}
                """), REGION).getId();

        service.updateDbInstance(json("{\"identifier\":\"" + id + "\",\"dbParameterGroupIdentifier\":\"" + groupId + "\"}"),
                REGION);

        verify(containerManager).start(eq(id), eq(CURRENT_PREFIX + id), eq(ACCOUNT), eq(REGION), isNull(),
                eq(Map.of("INFLUXD_UI_DISABLED", "true")));
        assertEquals("AVAILABLE", service.getDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION).getStatus());
    }

    @Test
    void rebootRestartsTheContainerAndDeleteRemovesContainerAndVolumes() throws Exception {
        String id = createInstance("reboot-db", null).getId();

        service.rebootDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);
        verify(containerManager).restart("container-1");
        assertEquals("AVAILABLE", service.getDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION).getStatus());

        service.deleteDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);
        verify(containerManager).stop(id, "container-1");
        verify(containerManager).removeStorage(CURRENT_PREFIX + id);
    }

    @Test
    void rebootFailureIsReportedAsRebootFailed() throws Exception {
        String id = createInstance("reboot-fail-db", null).getId();
        doThrow(new IllegalStateException("restart failed")).when(containerManager).restart("container-1");

        service.rebootDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);

        assertEquals("REBOOT_FAILED", service.getDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION).getStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rebootProbesAndPersistsTheRediscoveredEndpoint(boolean unhealthy) throws Exception {
        String id = createInstance("reboot-moved-db", null).getId();
        InfluxDbEndpoint moved = new InfluxDbEndpoint("container-1", "reassigned-host", 28086);
        when(containerManager.restart("container-1")).thenReturn(moved);
        if (unhealthy) {
            doThrow(new IllegalStateException("not healthy")).when(containerManager).waitUntilReady(moved);
        }

        service.rebootDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);

        verify(containerManager).waitUntilReady(moved);
        DbInstance stored = service.getDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);
        assertEquals(unhealthy ? "REBOOT_FAILED" : "AVAILABLE", stored.getStatus());
        assertEquals("reassigned-host", stored.getEndpoint());
        assertEquals(28086, stored.getPort());
        assertEquals("container-1", stored.getContainerId());
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void rebootPropagatesTheRediscoveredEndpointToClusterAndMembers(boolean memberReboot, boolean unhealthy)
            throws Exception {
        String id = service.createDbCluster(json("""
                {"name":"moved-cluster","dbInstanceType":"db.influx.large","allocatedStorage":20,
                 "username":"admin","password":"password123","organization":"org","bucket":"bucket",
                 "vpcSubnetIds":["subnet-1"],"vpcSecurityGroupIds":["sg-1"]}
                """), REGION).resource().getId();
        InfluxDbEndpoint moved = new InfluxDbEndpoint("container-1", "reassigned-host", 28086);
        when(containerManager.restart("container-1")).thenReturn(moved);

        if (unhealthy) {
            doThrow(new IllegalStateException("not healthy")).when(containerManager).waitUntilReady(moved);
        }
        List<DbInstance> before = service.listDbInstancesForCluster(
                json("{\"dbClusterId\":\"" + id + "\"}"), REGION).items();
        assertTrue(before.size() > 1);
        if (memberReboot) {
            String memberId = before.getFirst().getId();
            service.rebootDbInstance(json("{\"identifier\":\"" + memberId + "\"}"), REGION);
        } else {
            service.rebootDbCluster(json("{\"dbClusterId\":\"" + id + "\"}"), REGION);
        }

        verify(containerManager).waitUntilReady(moved);
        DbCluster stored = service.getDbCluster(json("{\"dbClusterId\":\"" + id + "\"}"), REGION);
        assertEquals(unhealthy ? "REBOOT_FAILED" : "AVAILABLE", stored.getStatus());
        assertEquals("reassigned-host", stored.getEndpoint());
        assertEquals("reassigned-host", stored.getReaderEndpoint());
        List<DbInstance> members = service.listDbInstancesForCluster(
                json("{\"dbClusterId\":\"" + id + "\"}"), REGION).items();
        assertTrue(!members.isEmpty());
        for (DbInstance member : members) {
            assertEquals("reassigned-host", member.getEndpoint());
            assertEquals(28086, member.getPort());
            assertEquals(unhealthy ? "REBOOT_FAILED" : "AVAILABLE", member.getStatus());
        }
    }

    @Test
    void backupCapturesContainerDataAndRestoreLoadsItIntoANewContainer() throws Exception {
        String sourceId = createInstance("backup-db", null).getId();

        DbBackup backup = service.createDbBackup(json("{\"name\":\"snap\",\"dbResourceId\":\"" + sourceId + "\"}"), REGION)
                .resource();
        verify(containerManager).backup("container-1", backup.getId());
        DbBackup stored = service.getDbBackup(json("{\"identifier\":\"" + backup.getId() + "\"}"), REGION);
        assertEquals("COMPLETED", stored.getStatus());
        assertTrue(stored.isDataCaptured());

        when(containerManager.start(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenReturn(new InfluxDbEndpoint("container-2", "localhost", 18087));
        RestoreResult result = service.restoreFromDbBackup(
                json("{\"name\":\"restored\",\"dbBackupId\":\"" + backup.getId() + "\"}"), REGION);

        verify(containerManager).restore("container-2", backup.getId());
        DbInstance restored = service.getDbInstance(json("{\"identifier\":\"" + result.restoredDbResourceId() + "\"}"),
                REGION);
        assertEquals("AVAILABLE", restored.getStatus());
        assertEquals(18087, restored.getPort());

        service.deleteDbBackup(json("{\"identifier\":\"" + backup.getId() + "\"}"), REGION);
        verify(containerManager).deleteBackupArtifacts(backup.getId());
    }

    @Test
    void failedCaptureMarksTheBackupFailedAndBlocksRestore() throws Exception {
        String sourceId = createInstance("failed-backup-db", null).getId();
        doThrow(new IllegalStateException("influx backup failed")).when(containerManager).backup(anyString(), anyString());

        String backupId = service.createDbBackup(json("{\"name\":\"broken\",\"dbResourceId\":\"" + sourceId + "\"}"),
                REGION).resource().getId();

        assertEquals("FAILED", service.getDbBackup(json("{\"identifier\":\"" + backupId + "\"}"), REGION).getStatus());
        AwsException error = assertThrows(AwsException.class, () -> service.restoreFromDbBackup(
                json("{\"name\":\"never\",\"dbBackupId\":\"" + backupId + "\"}"), REGION));
        assertEquals("ConflictException", error.getErrorCode());
    }

    @Test
    void readReplicaClusterSharesOneContainerAcrossItsNodes() throws Exception {
        String clusterId = service.createDbCluster(json("""
                {"name":"replicas","password":"password123","dbInstanceType":"db.influx.large",
                 "vpcSubnetIds":["subnet-abc"],"vpcSecurityGroupIds":["sg-abc"]}
                """), REGION).resource().getId();

        verify(containerManager).start(eq(clusterId), eq(CURRENT_PREFIX + clusterId), eq(ACCOUNT), eq(REGION), any(), anyMap());
        DbCluster cluster = service.getDbCluster(json("{\"dbClusterId\":\"" + clusterId + "\"}"), REGION);
        assertEquals("AVAILABLE", cluster.getStatus());
        List<DbInstance> members = service.listDbInstancesForCluster(
                json("{\"dbClusterId\":\"" + clusterId + "\"}"), REGION).items();
        assertEquals(2, members.size());
        for (DbInstance member : members) {
            assertEquals("AVAILABLE", member.getStatus());
            assertEquals(18086, member.getPort());
        }
    }

    @Test
    void influxDb3ClustersHaveNoInfluxDb2Container() throws Exception {
        String groupId = service.createDbParameterGroup(json("{\"name\":\"core\",\"parameters\":{\"InfluxDBv3Core\":{}}}"),
                REGION).getId();

        String clusterId = service.createDbCluster(json("""
                {"name":"core-cluster","dbInstanceType":"db.influx.large","dbParameterGroupIdentifier":"%s",
                 "vpcSubnetIds":["subnet-abc"],"vpcSecurityGroupIds":["sg-abc"]}
                """.formatted(groupId)), REGION).resource().getId();

        verify(containerManager, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyMap());
        DbCluster cluster = service.getDbCluster(json("{\"dbClusterId\":\"" + clusterId + "\"}"), REGION);
        assertEquals("AVAILABLE", cluster.getStatus());
        assertEquals(8181, cluster.getPort());
        List<DbInstance> members = service.listDbInstancesForCluster(
                json("{\"dbClusterId\":\"" + clusterId + "\"}"), REGION).items();
        assertEquals(1, members.size());
        assertEquals(List.of("INGEST", "QUERY", "COMPACT", "PROCESS"), members.get(0).getInstanceModes());
    }

    @Test
    void restoreToTimeIsRejectedBecausePointInTimeRestoreNeedsContinuousBackups() throws Exception {
        String sourceId = createInstance("pitr-db", null).getId();
        String backupId = service.createDbBackup(json("{\"name\":\"pitr\",\"dbResourceId\":\"" + sourceId + "\"}"),
                REGION).resource().getId();

        AwsException error = assertThrows(AwsException.class, () -> service.restoreFromDbBackup(json(
                "{\"name\":\"pitr-copy\",\"dbBackupId\":\"" + backupId + "\",\"restoreToTime\":1700000000}"), REGION));

        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains("continuous"), error.getMessage());
        verify(containerManager, never()).restore(anyString(), anyString());
    }

    @Test
    void replaceExistingRejectsOverridesAndRestoresDataWithoutThem() throws Exception {
        String sourceId = createInstance("replace-db", null).getId();
        String backupId = service.createDbBackup(json("{\"name\":\"replace\",\"dbResourceId\":\"" + sourceId + "\"}"),
                REGION).resource().getId();
        String replaceBase = "{\"name\":\"replace-db\",\"dbBackupId\":\"" + backupId
                + "\",\"restoreMode\":\"REPLACE_EXISTING\"";

        AwsException error = assertThrows(AwsException.class, () -> service.restoreFromDbBackup(
                json(replaceBase + ",\"port\":9100}"), REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains("port"), error.getMessage());
        verify(containerManager, never()).restore(anyString(), anyString());
        assertEquals(18086, service.getDbInstance(json("{\"identifier\":\"" + sourceId + "\"}"), REGION).getPort());

        service.restoreFromDbBackup(json(replaceBase + "}"), REGION);
        verify(containerManager).restore("container-1", backupId);
    }

    /**
     * IAM's lookup reads the tags of the resource the ARN names, as the tag calls leave them, and nothing for another
     * account's, another Region's or an unknown resource.
     */
    @Test
    void storedTagsAreTheTagsOfTheResourceTheArnNames() throws Exception {
        DbInstance instance = createInstance("tagged-db", null);
        String instanceArn = instance.getArn();
        service.tagResource(json("{\"resourceArn\":\"" + instanceArn
                + "\",\"tags\":{\"team\":\"data\",\"env\":\"dev\"}}"));
        service.untagResource(json("{\"resourceArn\":\"" + instanceArn + "\",\"tagKeys\":[\"env\"]}"));
        DbParameterGroup group = service.createDbParameterGroup(
                json("{\"name\":\"tagged-group\",\"tags\":{\"team\":\"web\"}}"), REGION);

        assertEquals("timestream-influxdb", service.namespace());
        assertEquals(Map.of("team", "data"), service.storedTags(instanceArn));
        assertEquals(Map.of("team", "web"), service.storedTags(group.getArn()));
        assertTrue(service.storedTags(instanceArn.replace(ACCOUNT, "111122223333")).isEmpty());
        assertTrue(service.storedTags(instanceArn.replace(REGION, "us-west-2")).isEmpty());
        assertTrue(service.storedTags(instanceArn.replace("db-instance/", "db-cluster/")).isEmpty());
        assertTrue(service.storedTags(group.getArn().replace(group.getId(), "missing123")).isEmpty());
        assertTrue(service.storedTags("arn:aws:timestream:us-east-1:000000000000:database/db").isEmpty());
    }

    /** A parameter group stored before storage was account-aware is read in place: the lookup migrates nothing. */
    @Test
    void storedTagsReadAPreAccountAwareRecordInPlace() {
        InMemoryStorage<String, DbParameterGroup> raw = new InMemoryStorage<>();
        TimestreamInfluxDbService legacyState = new TimestreamInfluxDbService(
                AccountAwareStorageBackend.<DbInstance>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<DbCluster>inMemory(ACCOUNT),
                new AccountAwareStorageBackend<>(raw, null, ACCOUNT),
                AccountAwareStorageBackend.<DbBackup>inMemory(ACCOUNT),
                new RegionResolver(REGION, ACCOUNT), mock(SecretsManagerService.class), objectMapper, containerManager,
                true, Runnable::run);
        DbParameterGroup legacy = new DbParameterGroup();
        legacy.setId("legacy1234");
        legacy.setArn("arn:aws:timestream-influxdb:us-east-1:000000000000:db-parameter-group/legacy1234");
        legacy.setTags(Map.of("team", "data"));
        raw.put(REGION + ":legacy1234", legacy);

        assertEquals(Map.of("team", "data"), legacyState.storedTags(legacy.getArn()));
        assertEquals(Set.of(REGION + ":legacy1234"), raw.keys());
    }

    @Test
    void tagsBeyondTheQuotaAreRejected() throws Exception {
        String arn = createInstance("quota-db", null).getArn();
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            tags.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":\"v\"");
        }
        service.tagResource(json("{\"resourceArn\":\"" + arn + "\",\"tags\":{" + tags + "}}"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.tagResource(json("{\"resourceArn\":\"" + arn + "\",\"tags\":{\"extra\":\"v\"}}")));
        assertEquals("ServiceQuotaExceededException", error.getErrorCode());
    }

    @Test
    void higherStorageTiersRequireAtLeast400GiB() {
        AwsException error = assertThrows(AwsException.class, () -> service.createDbInstance(json("""
                {"name":"t2-db","password":"password123","dbInstanceType":"db.influx.medium","allocatedStorage":100,
                 "dbStorageType":"InfluxIOIncludedT2","vpcSubnetIds":["subnet-abc"],"vpcSecurityGroupIds":["sg-abc"]}
                """), REGION));
        assertEquals("ValidationException", error.getErrorCode());
    }

    /**
     * The upgrade path: a record persisted before the volume name was stamped is backfilled with
     * the legacy name, so deleting it removes the volumes its data lives in, not freshly named
     * empty ones.
     */
    @Test
    void recordsWithoutAPersistedVolumeNameKeepTheirLegacyVolumes() throws Exception {
        String id = createInstance("legacy-db", null).getId();
        DbInstance stored = instances.getForAccount(ACCOUNT, REGION + ":" + id).orElseThrow();
        stored.setDockerVolumeName(null);
        instances.putForAccount(ACCOUNT, REGION + ":" + id, stored);

        service.deleteDbInstance(json("{\"identifier\":\"" + id + "\"}"), REGION);

        verify(containerManager).removeStorage(LEGACY_PREFIX + id);
        assertEquals(LEGACY_PREFIX + id, stored.getDockerVolumeName());
    }

    // Catches: a closed account's databases, volumes or backup files stay, or another account's go with them.
    @Test
    void purgingAnAccountRemovesItsContainersVolumesAndBackupFilesOnly() throws Exception {
        String id = createInstance("purged-db", null).getId();
        String backup = service.createDbBackup(json("{\"name\":\"snap\",\"dbResourceId\":\"" + id + "\"}"), REGION)
                .resource().getId();
        DbInstance other = new DbInstance();
        other.setId("other");
        other.setContainerId("container-of-another-account");
        other.setDockerVolumeName("volume-of-another-account");
        instances.putForAccount("111111111111", REGION + ":other", other);

        service.purgeAccount(ACCOUNT);

        verify(containerManager).removeContainers(ACCOUNT);
        verify(containerManager).removeContainerStrict("container-1");
        verify(containerManager).removeStorageStrict(CURRENT_PREFIX + id);
        verify(containerManager).deleteBackupArtifactsStrict(backup);
        verify(containerManager, never()).removeContainers("111111111111");
        verify(containerManager, never()).removeContainerStrict("container-of-another-account");
        verify(containerManager, never()).removeStorageStrict("volume-of-another-account");
    }

    // Catches: a volume that stays is taken for removed, so the purge is never tried again, or keeps the rest there.
    @Test
    void whatCannotBeRemovedFailsThePurgeAndIsTriedAgain() throws Exception {
        String first = createInstance("first-db", null).getId();
        String second = createInstance("second-db", null).getId();
        doThrow(new IllegalStateException("volume in use")).doNothing()
                .when(containerManager).removeStorageStrict(CURRENT_PREFIX + first);

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));
        verify(containerManager).removeStorageStrict(CURRENT_PREFIX + second);
        service.purgeAccount(ACCOUNT);

        verify(containerManager, times(2)).removeStorageStrict(CURRENT_PREFIX + first);
    }

    // Catches: a start handed over before the purge brings up a container after it, which nothing will remove.
    @Test
    void aStartThatWaitsFailsThePurgeAndStartsNothingOnceItRuns() throws Exception {
        List<Runnable> waiting = new ArrayList<>();
        executor = waiting::add;
        createInstance("waiting-db", null);

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));
        waiting.forEach(Runnable::run);
        service.purgeAccount(ACCOUNT);

        verify(containerManager, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyMap());
    }

    // Catches: a start that ends between the listing of the containers and the look at the work in progress leaves its
    // container behind with the purge taken for finished.
    @Test
    void aStartThatEndsWhileThePurgeLooksFailsThePurge() throws Exception {
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch looked = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        when(containerManager.start(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenAnswer(start -> {
                    starting.countDown();
                    assertTrue(looked.await(5, TimeUnit.SECONDS));
                    return new InfluxDbEndpoint("late", "localhost", 18086);
                });
        doAnswer(look -> {
            looked.countDown();
            assertTrue(ended.await(5, TimeUnit.SECONDS));
            return null;
        }).doNothing().when(containerManager).removeContainers(ACCOUNT);
        executor = work -> Thread.ofVirtual().start(() -> {
            work.run();
            ended.countDown();
        });
        createInstance("ending-db", null);
        assertTrue(starting.await(5, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));

        service.purgeAccount(ACCOUNT);
        verify(containerManager, times(2)).removeContainers(ACCOUNT);
    }

    // Catches: without a Docker daemon the purge of an account whose database never had a container never finishes.
    @Test
    void aDatabaseWithoutAContainerNeedsNoDockerToBePurged() throws Exception {
        when(containerManager.isDockerReachable()).thenReturn(false);
        createInstance("no-docker-db", null);

        service.purgeAccount(ACCOUNT);

        verify(containerManager, never()).removeContainerStrict(anyString());
        verify(containerManager, never()).removeStorageStrict(anyString());
    }

    // Catches: a reset that forgets the databases and leaves their volumes and backup files on disk.
    @Test
    void aResetRemovesTheContainersVolumesAndBackupFilesOfEveryAccountBeforeTheWipe() throws Exception {
        DbInstance own = createInstance("own-db", null);
        String id = own.getId();
        String arn = own.getArn();
        String backup = service.createDbBackup(json("{\"name\":\"snap\",\"dbResourceId\":\"" + id + "\"}"), REGION)
                .resource().getId();
        storeForAnotherAccount();

        reset(() -> {
            verify(containerManager).removeAllContainers();
            verify(containerManager).removeContainerStrict("container-1");
            verify(containerManager).removeStorageStrict(CURRENT_PREFIX + id);
            verify(containerManager).deleteBackupArtifactsStrict(backup);
            verify(containerManager).removeContainerStrict("container-of-another-account");
            verify(containerManager).removeStorageStrict("volume-of-another-account");
            for (Executable change : List.<Executable>of(
                    () -> createInstance("late-db", null),
                    () -> service.createDbParameterGroup(json("{\"name\":\"late-group\"}"), REGION),
                    () -> service.tagResource(json("{\"resourceArn\":\"" + arn + "\",\"tags\":{\"team\":\"data\"}}")),
                    () -> service.untagResource(json("{\"resourceArn\":\"" + arn + "\",\"tagKeys\":[\"team\"]}")))) {
                assertEquals("ServiceUnavailable", assertThrows(AwsException.class, change).getErrorCode());
            }
        });

        assertEquals(List.of(), instances.scanAllAccounts());
        assertEquals("CREATING", service.createDbInstance(json("""
                {"name":"next-db","password":"password123","dbInstanceType":"db.influx.medium","allocatedStorage":20,
                 "vpcSubnetIds":["subnet-abc"],"vpcSecurityGroupIds":["sg-abc"]}
                """), REGION).status());
    }

    // Catches: a database forgotten although its volume is still there.
    @Test
    void aVolumeThatCannotBeRemovedFailsTheResetAndKeepsItsDatabaseForTheNextOne() throws Exception {
        String stuck = createInstance("stuck-db", null).getId();
        storeForAnotherAccount();
        doThrow(new IllegalStateException("volume in use")).doNothing()
                .when(containerManager).removeStorageStrict(CURRENT_PREFIX + stuck);

        assertThrows(IllegalStateException.class, () -> reset(() -> fail("the storage is kept")));

        assertEquals(List.of(stuck), instances.scanAllAccounts().stream().map(DbInstance::getId).toList());
        reset(() -> { });
        verify(containerManager, times(2)).removeStorageStrict(CURRENT_PREFIX + stuck);
        verify(containerManager, times(1)).removeStorageStrict("volume-of-another-account");
    }

    // Catches: records given up for want of Docker although a container this process started is still there.
    @Test
    void aContainerOfThisProcessThatStaysKeepsEveryRecord() throws Exception {
        createInstance("held-db", null);
        doThrow(new IllegalStateException("no Docker")).when(containerManager).removeAllContainers();
        when(containerManager.givesUpForReset(anyString())).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> reset(() -> fail("the storage is kept")));

        assertEquals(1, instances.scanAllAccounts().size());
    }

    // Catches: a reset of every service that fails for good over one stored database where Docker is gone.
    @Test
    void aContainerOfAnEarlierRunIsGivenUpWithoutDocker() {
        storeForAnotherAccount();
        when(containerManager.givesUpForReset("container-of-another-account")).thenReturn(true);

        reset(() -> { });

        verify(containerManager, never()).removeContainerStrict(anyString());
        verify(containerManager, never()).removeStorageStrict(anyString());
        assertEquals(List.of(), instances.scanAllAccounts());
    }

    // Catches: a start handed over before the reset that brings up a container after it.
    @Test
    void aResetIsRefusedWhileAStartWaitsAndRunsOnceItIsOver() throws Exception {
        service.gate = new ResetGate("Timestream for InfluxDB", Duration.ofMillis(50));
        List<Runnable> waiting = new ArrayList<>();
        executor = waiting::add;
        createInstance("waiting-db", null);

        AwsException refused = assertThrows(AwsException.class, () -> reset(() -> fail("the storage is kept")));
        assertEquals("ServiceUnavailable", refused.getErrorCode());
        verify(containerManager, never()).removeAllContainers();
        waiting.forEach(Runnable::run);
        reset(() -> { });

        verify(containerManager).removeContainerStrict("container-1");
        assertEquals(List.of(), instances.scanAllAccounts());
    }

    private void storeForAnotherAccount() {
        DbInstance other = new DbInstance();
        other.setId("other");
        other.setContainerId("container-of-another-account");
        other.setDockerVolumeName("volume-of-another-account");
        instances.putForAccount("111111111111", REGION + ":other", other);
    }

    /** Resets the state, with {@code atTheWipe} run before the storage goes. */
    private void reset(Runnable atTheWipe) {
        StorageFactory factory = mock(StorageFactory.class);
        doAnswer(wipe -> {
            atTheWipe.run();
            instances.clear();
            return null;
        }).when(factory).clearAll(anySet());
        StateResets.reset(factory, service);
    }

    private DbInstance createInstance(String name, String parameterGroupId) throws Exception {
        String groupField = parameterGroupId == null ? "" : ",\"dbParameterGroupIdentifier\":\"" + parameterGroupId + "\"";
        return service.createDbInstance(json("""
                {"name":"%s","password":"password123","dbInstanceType":"db.influx.medium","allocatedStorage":20,
                 "vpcSubnetIds":["subnet-abc"],"vpcSecurityGroupIds":["sg-abc"]%s}
                """.formatted(name, groupField)), REGION).resource();
    }

    private JsonNode json(String value) {
        try {
            return objectMapper.readTree(value);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }
}
