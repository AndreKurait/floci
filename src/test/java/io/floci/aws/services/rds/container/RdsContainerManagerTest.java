package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.command.PauseContainerCmd;
import com.github.dockerjava.api.command.UnpauseContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.BackendAuthenticator;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RunnableFile;
import io.floci.aws.testing.SideBySideStops;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class RdsContainerManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void quotePostgresIdentifierDoublesEmbeddedQuotes() {
        assertEquals("\"appdb\"", RdsContainerManager.quotePostgresIdentifier("appdb"));
        assertEquals("\"app\"\"db\"", RdsContainerManager.quotePostgresIdentifier("app\"db"));
    }

    @Test
    void mysql84UsesSupportedNativePasswordOptions() {
        assertEquals(
                List.of(
                        "--mysql-native-password=ON",
                        "--authentication-policy=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.MYSQL, "mysql:8.4"));
        assertEquals(
                List.of(
                        "--mysql-native-password=ON",
                        "--authentication-policy=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(
                        DatabaseEngine.MYSQL,
                        "registry.example.com:5000/mysql:8.4.3-oracle@sha256:abcdef"));
    }

    @Test
    void olderMysqlKeepsLegacyNativePasswordOption() {
        assertEquals(
                List.of("--default-authentication-plugin=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.MYSQL, "mysql:8.0.36"));
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.POSTGRES, "postgres:18").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MARIADB, "mariadb:11").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.SQLSERVER, "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04").isEmpty());
    }

    @Test
    void parameterGroupOverridesBecomeLooseServerOptionsAheadOfTheAuthenticationOptions() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("slow_query_log", "1");
        overrides.put("max_connections", "500");
        overrides.put("aurora_binlog_replication_max_yield_seconds", "0");
        overrides.put("innodb_buffer_pool_size", "{DBInstanceClassMemory*3/4}");
        overrides.put("port", "3307");
        overrides.put("bind-address", "127.0.0.1");
        overrides.put("default_authentication_plugin", "caching_sha2_password");
        overrides.put("max_connections --skip-grant-tables", "1");

        assertEquals(
                List.of(
                        "--loose-aurora_binlog_replication_max_yield_seconds=0",
                        "--loose-default_authentication_plugin=caching_sha2_password",
                        "--loose-max_connections=500",
                        "--loose-slow_query_log=1",
                        "--default-authentication-plugin=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.MYSQL, "mysql:8.0.36", overrides));
        assertEquals(
                List.of(
                        "--loose-max_connections=500",
                        "--mysql-native-password=ON",
                        "--authentication-policy=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(
                        DatabaseEngine.MYSQL, "mysql:8.4", Map.of("max_connections", "500")));
        assertEquals(List.of("--loose-max_connections=500"),
                RdsContainerManager.buildContainerCmd(
                        DatabaseEngine.MARIADB, "mariadb:11", Map.of("max_connections", "500")));
    }

    @Test
    void parameterGroupCannotTurnOnSettingsThatLockTheProxyOut() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("require_secure_transport", "ON");
        overrides.put("require-secure-transport", "1");
        overrides.put("skip_grant_tables", "ON");
        overrides.put("skip-grant-tables", "1");
        overrides.put("max_connections", "500");

        assertEquals(List.of("--loose-max_connections=500"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MYSQL, overrides));
        assertEquals(List.of("--loose-max_connections=500"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MARIADB, overrides));
    }

    @Test
    void timeZoneAndAuroraBinlogOffTakeTheServerOptionsThatSetThem() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("time_zone", "UTC");
        overrides.put("binlog_format", "OFF");

        assertEquals(List.of("--skip-log-bin", "--loose-default-time-zone=UTC"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MYSQL, overrides));
        assertEquals(List.of("--loose-binlog_format=ROW"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MYSQL, Map.of("binlog_format", "ROW")));
    }

    @Test
    void postgresLogicalReplicationParameterStartsTheServerWithLogicalWal() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("rds.logical_replication", "1");
        overrides.put("max_connections", "500");

        assertEquals(List.of("-c", "wal_level=logical"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.POSTGRES, "postgres:16-alpine", overrides));
        assertTrue(RdsContainerManager.engineParameterOptions(
                DatabaseEngine.POSTGRES, Map.of("rds.logical_replication", "0")).isEmpty());
    }

    @Test
    void parameterGroupOverridesAreNotPassedToOtherEngines() {
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.POSTGRES, "postgres:18", Map.of("max_connections", "500")).isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.SQLSERVER, "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04",
                Map.of("max_connections", "500")).isEmpty());
    }

    @Test
    void mysqlContainerIsCreatedWithItsParameterGroupOverrides() {
        EmulatorConfig config = config(tempDir.resolve("mysql-params-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "mysql-container", Map.of(3306,
                new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = databaseDockerClient("mysql-container");
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, detector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));

        manager.start("db1", "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL, "mysql:8.0.36",
                "root", "password", "db", Map.of("max_connections", "500"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(
                List.of("--loose-max_connections=500", "--default-authentication-plugin=mysql_native_password"),
                spec.getValue().cmd());
    }

    @Test
    void aServerThatStopsOnItsParameterGroupLeavesNoContainerAndIsReportedUntilItStarts() {
        EmulatorConfig config = config(tempDir.resolve("mysql-refused-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("refused-container", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo("accepted-container", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = databaseDockerClient("accepted-container");
        stubStoppedServer(dockerClient, "refused-container",
                "2026-10-23T10:00:00Z [ERROR] [MY-000077] [Server] mysqld: Error while setting value "
                        + "'NOT_A_MODE' to 'sql_mode'.\n2026-10-23T10:00:01Z [ERROR] [MY-010119] [Server] Aborting\n");
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, detector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL,
                "mysql:8.0.36", "root", "password", "db", Map.of("sql_mode", "NOT_A_MODE")));

        assertTrue(manager.refusedParameterGroup(runtimeId));
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager).stopAndRemoveStrict(eq("refused-container"), any(), anyInt(), eq(true));

        String renamed = "arn:aws:rds:us-east-1:000000000000:db:db2";
        manager.renameRuntime(runtimeId, renamed, "db2");
        assertTrue(manager.refusedParameterGroup(renamed));
        manager.renameRuntime(renamed, runtimeId, "db1");

        RdsContainerHandle accepted = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0.36", "root", "password", "db",
                Map.of("sql_mode", "STRICT_TRANS_TABLES"));

        assertEquals("accepted-container", accepted.getContainerId());
        assertFalse(manager.refusedParameterGroup(runtimeId));
    }

    @Test
    void aServerThatStopsOnItsParameterGroupIsReportedOnAnImageWithoutBash() {
        DockerClient dockerClient = databaseDockerClient("another");
        stubStoppedServer(dockerClient, "container-id",
                "2026-10-23T10:00:01Z [ERROR] [MY-010119] [Server] Aborting\n");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(state.getRunning()).thenReturn(true, false);
        when(response.getState()).thenReturn(state);
        when(inspect.exec()).thenReturn(response);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);
        stubExitCodes(dockerClient, 127L);
        RdsContainerManager manager = managerOn(dockerClient, 3306);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL,
                "registry.example.com/mysql:8.0", "root", "password", "db", Map.of("sql_mode", "NOT_A_MODE")));

        assertTrue(manager.refusedParameterGroup(runtimeId));
    }

    @ParameterizedTest
    @EnumSource(value = DatabaseEngine.class, names = {"MYSQL", "MARIADB"})
    void waitsUntilTheServerAcceptsConnections(DatabaseEngine engine) {
        DockerClient dockerClient = databaseDockerClient("container-id");
        stubExitCodes(dockerClient, 1L, 1L, 0L);

        managerOn(dockerClient, 3306).awaitListening("container-id", engine, () -> true);

        verify(dockerClient, times(3)).execCreateCmd("container-id");
    }

    @Test
    void aServerThatStopsWhileStartingIsReportedWithItsError() {
        DockerClient dockerClient = databaseDockerClient("another");
        stubStoppedServer(dockerClient, "container-id",
                "2026-10-23T10:00:01Z [ERROR] [MY-010119] [Server] Aborting\n");

        IllegalStateException stopped = assertThrows(IllegalStateException.class,
                () -> managerOn(dockerClient, 3306).awaitListening("container-id", DatabaseEngine.MYSQL, () -> true));

        assertTrue(stopped.getMessage().contains("[Server] Aborting"), stopped.getMessage());
    }

    @Test
    void aContainerRemovedWhileItsServerStartsEndsTheWait() {
        DockerClient dockerClient = databaseDockerClient("another");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenThrow(new NotFoundException("No such container: container-id"));
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);

        IllegalStateException removed = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThrows(IllegalStateException.class, () -> managerOn(dockerClient, 3306)
                        .awaitListening("container-id", DatabaseEngine.MYSQL, () -> true)));

        assertEquals("The database container was removed while its server was starting", removed.getMessage());
    }

    @Test
    void tellsWhetherTheServerListenedInTime() {
        DockerClient dockerClient = databaseDockerClient("container-id");
        stubExitCodes(dockerClient, 1L, 0L);
        RdsContainerManager manager = managerOn(dockerClient, 3306);
        manager.serverStartLimit = Duration.ZERO;

        assertFalse(manager.awaitListening("container-id", DatabaseEngine.MYSQL, () -> true));
        assertTrue(manager.awaitListening("container-id", DatabaseEngine.MYSQL, () -> true));
    }

    /** Its database may be an old one that takes long to start: one failed ping at the end of the wait is no reason. */
    @Test
    void aSlowServerWithAParameterGroupIsLeftToFinishWhateverDockerSays() {
        DockerClient dockerClient = databaseDockerClient("container-id");
        stubExitCodes(dockerClient, 1L);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = managerOn(dockerClient, 3306, lifecycleManager);
        manager.serverStartLimit = Duration.ZERO;
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        RdsContainerHandle started = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL,
                "mysql:8.0.36", "root", "password", "db", Map.of("sql_mode", "STRICT_TRANS_TABLES"));

        assertEquals("container-id", started.getContainerId());
        assertFalse(manager.refusedParameterGroup(runtimeId));
    }

    /** Only the parameter group stops a server for good; without its container there is none to blame. */
    @Test
    void aContainerRemovedWhileItsServerStartsWithAParameterGroupIsNoRefusedGroup() {
        DockerClient dockerClient = databaseDockerClient("another");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenThrow(new NotFoundException("No such container: container-id"));
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);
        RdsContainerManager manager = managerOn(dockerClient, 3306);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(IllegalStateException.class,
                () -> manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL,
                        "mysql:8.0.36", "root", "password", "db", Map.of("sql_mode", "STRICT_TRANS_TABLES"))));

        assertFalse(manager.refusedParameterGroup(runtimeId));
        assertNull(manager.getActiveHandle(runtimeId));
    }

    @Test
    void aDockerThatGivesNoAnswerIsNoStoppedServer() {
        DockerClient dockerClient = databaseDockerClient("another");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenThrow(new IllegalStateException("Read timed out"));
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);
        stubExitCodes(dockerClient, 1L, 1L, 0L);

        managerOn(dockerClient, 3306).awaitListening("container-id", DatabaseEngine.MYSQL, () -> true);

        verify(dockerClient, times(3)).execCreateCmd("container-id");
    }

    @ParameterizedTest
    @ValueSource(longs = {126, 127})
    void aServerWhoseImageHasNoBashIsNotWaitedFor(long exitCode) {
        DockerClient dockerClient = databaseDockerClient("container-id");
        stubExitCodes(dockerClient, exitCode);

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> managerOn(dockerClient, 3306)
                .awaitListening("container-id", DatabaseEngine.MYSQL, () -> true));

        verify(dockerClient).execCreateCmd("container-id");
    }

    @Test
    void asksDockerNothingWhenThereIsNothingToWaitFor() {
        DockerClient dockerClient = mock(DockerClient.class);
        RdsContainerManager manager = managerOn(dockerClient, 5432);

        assertTrue(manager.awaitListening("container-id", DatabaseEngine.POSTGRES, () -> true));
        assertTrue(manager.awaitListening(null, DatabaseEngine.MYSQL, () -> true));
        assertTrue(manager.awaitListening("container-id", DatabaseEngine.MYSQL, () -> false));

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(dockerClient, never()).inspectContainerCmd(anyString());
    }

    @Test
    void sqlServerUsesPersistentDataDirectory() {
        assertEquals("/var/opt/mssql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.SQLSERVER,
                        "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04"));
    }

    @Test
    void sqlServerContainerUsesOfficialImageEnvironmentAndPort() {
        EmulatorConfig config = config(tempDir.resolve("sqlserver-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "sqlserver-container", Map.of(1433,
                new ContainerLifecycleManager.EndpointInfo("db1", 1433))));
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, detector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));

        manager.tryStart("arn:aws:rds:us-east-1:000000000000:db:db1", "db1", "vol1", "floci-rds-db1",
                DatabaseEngine.SQLSERVER, "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04", "sa",
                "Password123!", null, Map.of(), new RdsServerOptions(
                        List.of("MSSQL_COLLATION=Latin1_General_BIN2", "TZ=Europe/Berlin"), false));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertTrue(spec.getValue().env().containsAll(List.of("MSSQL_COLLATION=Latin1_General_BIN2",
                "TZ=Europe/Berlin")));
        assertEquals("mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04", spec.getValue().image());
        assertTrue(spec.getValue().env().contains("ACCEPT_EULA=Y"));
        assertTrue(spec.getValue().env().contains("MSSQL_SA_PASSWORD=Password123!"));
        assertEquals(1433, spec.getValue().portBindings().keySet().iterator().next());
        assertEquals("/var/opt/mssql", spec.getValue().binds().getFirst().getVolume().getPath());
    }

    @Test
    void sqlServerMasterLoginDoesNotCreateDatabaseOrGrantSysadmin() {
        String sql = RdsContainerManager.sqlServerMasterLoginSql("admin", "Password123!");

        assertTrue(sql.contains("CREATE LOGIN [admin]"));
        assertFalse(sql.contains("CREATE DATABASE"));
        assertFalse(sql.contains("sysadmin"));
    }

    @Test
    void defersToServerAuthenticationForMysql9AndUnversionedImages() {
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MYSQL, "mysql:9.0").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MYSQL, "mysql:latest").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MYSQL, "mysql@sha256:abcdef").isEmpty());
    }

    @Test
    void postgresInitSqlCreatesRdsIamRoleWhenMissing() {
        String sql = RdsContainerManager.postgresIamRoleInitSql();

        assertTrue(sql.contains("pg_roles"));
        assertTrue(sql.contains("rolname = 'rds_iam'"));
        assertTrue(sql.contains("CREATE ROLE rds_iam"));
    }

    @Test
    void postgresInitSqlCreatesRdsReplicationRoleWhenMissing() {
        String sql = RdsContainerManager.postgresIamRoleInitSql();

        assertTrue(sql.contains("rolname = 'rds_replication'"));
        assertTrue(sql.contains("CREATE ROLE rds_replication"));
    }

    @Test
    void postgresIsInitializedAsRdsadminWithTheMasterCreatedByTheInitScript() {
        List<String> env = RdsContainerManager.buildEnvVars(DatabaseEngine.POSTGRES, "admin", "Secret1!", "appdb");

        assertTrue(env.contains("POSTGRES_USER=rdsadmin"));
        assertTrue(env.contains("POSTGRES_DB=appdb"));
        assertFalse(env.contains("POSTGRES_PASSWORD=Secret1!"), "rdsadmin must not get the master user's password");
        assertTrue(env.stream().anyMatch(variable -> variable.matches("POSTGRES_PASSWORD=[0-9a-f]{48}")));
    }

    @Test
    void postgresMasterNamedRdsadminStaysTheBootstrapSuperuser() {
        assertFalse(RdsContainerManager.bootstrapsAsAdminRole("rdsadmin"));
        assertTrue(RdsContainerManager.bootstrapsAsAdminRole("admin"));
        assertTrue(RdsContainerManager.bootstrapsAsAdminRole(null));
        assertEquals(List.of("POSTGRES_USER=rdsadmin", "POSTGRES_PASSWORD=Secret1!", "POSTGRES_DB=rdsadmin",
                        "POSTGRES_HOST_AUTH_METHOD=md5"),
                RdsContainerManager.buildEnvVars(DatabaseEngine.POSTGRES, "rdsadmin", "Secret1!", null));
    }

    @Test
    void postgresMasterInitSqlCreatesTheMasterAsAnOrdinaryRoleThatOwnsItsDatabases() {
        String sql = RdsContainerManager.postgresMasterInitSql("ad\"min", "it's", "appdb");

        assertTrue(sql.startsWith("CREATE ROLE \"ad\"\"min\" WITH LOGIN PASSWORD E'it''s';\n"));
        assertTrue(sql.contains("ALTER ROLE \"ad\"\"min\" WITH LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE"
                + " NOREPLICATION NOBYPASSRLS VALID UNTIL 'infinity';"));
        assertTrue(sql.contains("GRANT rds_superuser TO \"ad\"\"min\" WITH ADMIN OPTION;"));
        assertTrue(sql.contains("ALTER DATABASE postgres OWNER TO \"ad\"\"min\";"));
        assertTrue(sql.contains("ALTER DATABASE template1 OWNER TO \"ad\"\"min\";"));
        assertTrue(sql.endsWith("ALTER DATABASE \"appdb\" OWNER TO \"ad\"\"min\";\n"));
        assertFalse(RdsContainerManager.postgresMasterInitSql("admin", "pw", "postgres")
                .contains("ALTER DATABASE \"postgres\""));
        assertTrue(RdsContainerManager.postgresMasterInitSql("admin", "pw", "rdsadmin")
                .endsWith("ALTER DATABASE \"rdsadmin\" OWNER TO \"admin\";\n"),
                "A database requested as rdsadmin must be the master's, which the role setup closes to others");
    }

    @Test
    void theFirstStartMakesOnlyAnIamMasterAMemberOfRdsIam() {
        String ordinary = RdsContainerManager.postgresMasterInitSql("ad\"min", "it's", "appdb");
        String login = RdsContainerManager.postgresMasterLoginSql("ad\"min", true);

        assertEquals(ordinary, RdsContainerManager.postgresFirstStartSql("ad\"min", "it's", "appdb", false));
        assertEquals(ordinary + login, RdsContainerManager.postgresFirstStartSql("ad\"min", "it's", "appdb", true));
        assertEquals("", RdsContainerManager.postgresFirstStartSql("rdsadmin", "pw", null, false));
        String superuser = RdsContainerManager.postgresFirstStartSql("rdsadmin", "pw", null, true);
        assertTrue(superuser.contains("CREATE ROLE rds_iam"), superuser);
        assertTrue(superuser.endsWith(RdsContainerManager.postgresMasterLoginSql("rdsadmin", true)), superuser);
    }

    @Test
    void theMasterLoginSqlGrantsRdsIamAndTakesEveryGrantOfItBack() {
        String grant = RdsContainerManager.postgresMasterLoginSql("o'brien\\", true);
        assertTrue(grant.startsWith("SET search_path = pg_catalog;\n"), grant);
        assertTrue(grant.contains("format('GRANT rds_iam TO %I'"), grant);
        assertTrue(grant.contains("' WITH INHERIT TRUE, SET TRUE'"), grant);
        assertTrue(grant.contains(", E'o''brien\\\\')"), grant);
        assertTrue(grant.endsWith("\n\\gexec\n"), grant);

        String revoke = RdsContainerManager.postgresMasterLoginSql("admin", false);
        assertTrue(revoke.contains("format('REVOKE rds_iam FROM %I'"), revoke);
        assertTrue(revoke.contains("' GRANTED BY %I'"), revoke);
        assertTrue(revoke.contains("m.rolname = E'admin'"), revoke);
        assertFalse(revoke.contains("format('GRANT "), revoke);
    }

    /** A backend an earlier version initialized gets it as well, one whose master is the superuser can't. */
    @ParameterizedTest
    @CsvSource({"rdsadmin, true", "admin, false"})
    void eachStartKeepsTheServersFilesFromAMasterThatIsNoSuperuser(String superuser, boolean kept) {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, superuser + "\n"), 5432);

        manager.start("db1", "vol1", DatabaseEngine.POSTGRES, "postgres:15-alpine", "admin", "password", "db");

        String roles = RdsContainerManager.postgresServerFileRolesSql();
        assertEquals(kept, execEnvironments(execs).stream().anyMatch(environment -> environment.contains(roles)));
        assertTrue(RdsContainerManager.postgresRdsRolesSql("admin").contains(roles), "and so does a restore");
        assertTrue(RdsContainerManager.postgresDatabaseFunctionsScript().contains(
                RdsContainerManager.postgresServerFileOwnersSql()), "with what these roles own in each database");
        assertTrue(roles.contains("CREATE ROLE rds_superuser;"), "the owner it gets, which a master may have dropped");
    }

    @Test
    void aChangeOfTheMasterLoginRunsAsTheBootstrapSuperuser() {
        for (boolean iam : List.of(true, false)) {
            ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);

            RdsContainerManager manager = managerOn(recordingDockerClient(execs, "rdsadmin\n"), 5432);
            manager.start("db1", "vol1", DatabaseEngine.POSTGRES, "postgres:16-alpine", "admin", "password", "db");

            manager.changeMasterLogin("db1", "container-id", "admin", iam);

            assertTrue(execCommandLines(execs).getLast().contains("-U rdsadmin -d postgres"),
                    execCommandLines(execs).getLast());
            assertEquals(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS + "\n"
                    + ExecInput.environment(RdsContainerManager.postgresMasterLoginSql("admin", iam)),
                    execEnvironments(execs).getLast());
        }
    }

    /** An event trigger enabled for every session fires at each sign-in, where PostgreSQL has it, and the setting. */
    @ParameterizedTest
    @CsvSource({"160013, false", "170000, true", "190001, true"})
    void aStartTurnsEventTriggersOffWherePostgresHasOnesOfASignIn(String version, boolean off) {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, "rdsadmin\n" + version + "\n"), 5432);

        manager.start("db1", "vol1", DatabaseEngine.POSTGRES, "postgres:17-alpine", "admin", "password", "db");

        String environment = PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS
                + (off ? " -c event_triggers=off" : "");
        assertTrue(execEnvironments(execs).contains(environment), "the functions' script: " + execEnvironments(execs));
        assertTrue(execEnvironments(execs).stream().anyMatch(all -> all.startsWith(environment + "\n")), "the roles");
        assertEquals("rdsadmin", manager.postgresSuperuser("container-id", "admin"));
    }

    @Test
    void postgresRdsRolesSqlGrantsRdsSuperuserWhatRdsGrantsIt() {
        String sql = RdsContainerManager.postgresRdsRolesSql("admin");

        assertTrue(sql.contains("ARRAY['rds_superuser', 'rds_password', 'rds_replication', 'rds_iam']"));
        assertTrue(sql.contains("'pg_monitor', 'pg_read_all_data', 'pg_signal_backend'"));
        assertTrue(sql.contains("GRANT %I TO rds_superuser WITH ADMIN OPTION"));
        assertTrue(sql.contains("GRANT rds_iam TO rds_superuser WITH ADMIN OPTION, INHERIT FALSE, SET FALSE"),
                "The master must be able to grant rds_iam without becoming an IAM-only member of it");
        assertTrue(sql.contains("SELECT 'CREATE DATABASE rdsadmin' WHERE NOT EXISTS"));
        assertTrue(sql.contains("\n\\gexec\n"));
        assertTrue(sql.endsWith("REVOKE ALL ON DATABASE rdsadmin FROM PUBLIC;\n"));
    }

    @Test
    void restoreScriptSignsEveryoneOutAndTakesTheKeptDatabasesFromTheRolesItDrops() {
        String script = RdsContainerManager.postgresRestoreScript();

        int previous = -1;
        for (String step : List.of("format('ALTER ROLE %I NOLOGIN', role)", "pg_terminate_backend(pid)",
                "DROP DATABASE IF EXISTS", "ALTER DATABASE postgres OWNER TO CURRENT_USER",
                "ALTER DATABASE template1 OWNER TO CURRENT_USER", "DROP ROLE IF EXISTS",
                "-d postgres -f /tmp/dump.sql")) {
            int at = script.indexOf(step);
            assertTrue(at > previous, step);
            previous = at;
        }
    }

    /** The replay creates extensions, and changes to roles that may not ask for a superuser's settings. */
    @Test
    void restoreScriptReplaysTheDumpWithTheSettingsAnyRoleMayAskFor() throws Exception {
        Files.writeString(tempDir.resolve("dump.sql"), "SELECT 1;\n");
        writeStubPsql("""
                case "$*" in
                  *"SHOW server_version_num"*) echo 170000 ;;
                  *dump.sql*) printf '%s' "$PGOPTIONS" > "$CAPTURE/options" ;;
                esac
                """);

        runStubbedScript("export PGOPTIONS=given\n" + RdsContainerManager.postgresRestoreScript());

        assertEquals(PostgresSuperuserSession.OPTIONS_BUT_SEARCH_PATH, Files.readString(tempDir.resolve("options")));
    }

    /** A view of the dump may name a renamed built-in, and an extension must find Floci's own triggers. */
    @ParameterizedTest
    @ValueSource(strings = {"rdsadmin", "admin"})
    void aRestoreInstallsTheDatabaseFunctionsInEachDatabaseBeforeItsSchema(String superuser) {
        String script = restored(superuser, """
                CREATE ROLE other;
                \\connect template1
                SELECT 1;
                \\connect -reuse-previous=on "dbname='app db'"
                CREATE VIEW changes AS SELECT 1;
                """);

        String install = "SET search_path = pg_catalog, pg_temp;\n"
                + RdsContainerManager.postgresDatabaseFunctionsSql();
        for (String database : List.of("template1", "app db")) {
            String connect = "\\connect -reuse-previous=on \"dbname='" + database + "' user='" + superuser + "'\"\n";
            assertTrue(script.contains(connect + install), connect);
        }
        assertTrue(script.lastIndexOf(install) < script.indexOf("CREATE VIEW changes"), script);
    }

    /** What a dump of an earlier version does not have, and in an instance as RDS keeps it what makes it one. */
    @Test
    void aRestoreMakesTheRolesADumpLacks() {
        String ofMaster = restored("admin", "CREATE ROLE other;\n\\connect postgres\n");
        String ofRdsadmin = restored("rdsadmin", "CREATE ROLE other;\n\\connect postgres\n");

        assertTrue(ofMaster.lastIndexOf("\\connect ") < ofMaster.indexOf(RdsContainerManager.postgresIamRoleInitSql()));
        assertFalse(ofMaster.contains("rds_superuser TO"), ofMaster);
        int roles = ofRdsadmin.indexOf(RdsContainerManager.postgresServerFileRolesSql());
        assertTrue(roles > ofRdsadmin.indexOf("CREATE ROLE other;") && roles < ofRdsadmin.indexOf("COMMIT;"),
                "in one transaction with those of the dump");
        assertTrue(ofRdsadmin.contains(RdsContainerManager.postgresServerFileOwnersSql()));
        assertTrue(ofRdsadmin.lastIndexOf("\\connect ") < ofRdsadmin.indexOf("SELECT 'CREATE DATABASE rdsadmin'"));
    }

    private static String restored(String superuser, String dump) {
        return new String(PostgresRestorePlan.script(dump, superuser, "floci_0a1b",
                RdsContainerManager.postgresRestoreAdditions("admin", superuser)), StandardCharsets.ISO_8859_1);
    }

    @Test
    void databaseFunctionsScriptRunsTheSqlAsTheSuperuserInEveryDatabaseItListsWhateverItsName() throws Exception {
        writeStubPsql("""
                while [ $# -gt 0 ]; do
                  case "$1" in
                    -U) user=$2 ;;
                    -o) out=$2 ;;
                    -c) sql=$2 ;;
                    -v) variable=$2 ;;
                  esac
                  shift
                done
                if [ -n "$out" ]; then
                  printf 'postgres\\0t\\0odd\\nname \\0f\\0template1\\0t\\0' > "$out"
                  exit 0
                fi
                if [ -z "$sql" ]; then
                  printf '%s %s\\0' "$variable" "$(cat)" >> "$CAPTURE/runs"
                  exit 0
                fi
                printf '%s:%s\\0' "$user" "$PGDATABASE" >> "$CAPTURE/runs"
                printf '%s' "$sql" > "$CAPTURE/sql"
                """);

        runStubbedScript(RdsContainerManager.postgresDatabaseFunctionsScript());

        assertEquals("admin:postgres\0name=odd\nname  ALTER DATABASE :\"name\" ALLOW_CONNECTIONS true\0"
                        + "admin:odd\nname \0name=odd\nname  ALTER DATABASE :\"name\" ALLOW_CONNECTIONS false\0"
                        + "admin:template1\0", Files.readString(tempDir.resolve("runs")),
                "a database closed to connections is open for its own turn");
        assertEquals(RdsContainerManager.postgresDatabaseFunctionsSql().stripTrailing(),
                Files.readString(tempDir.resolve("sql")));
    }

    /**
     * They go to the server as one query, where a BEGIN behind another statement can no longer change the isolation
     * level that a database's owner set as its default.
     */
    @Test
    void eachPartOfTheDatabaseFunctionsStartsItsOwnTransaction() {
        String[] parts = RdsContainerManager.postgresDatabaseFunctionsSql().split("(?<=\nCOMMIT;\n)");

        assertTrue(parts.length > 1);
        for (String part : parts) {
            assertTrue(part.startsWith("BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;\n"), part);
        }
    }

    @Test
    void untrustedExtensionControlsScriptMarksOnlyTheListedControlsTrustedAndIsRepeatable() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "comment = 'x'\nrelocatable = true");
        Files.writeString(extension.resolve("dblink--1.1.control"), "trusted = false\nrelocatable = true\n");
        Files.writeString(extension.resolve("dblink--1.2.control"), "relocatable = true\n");
        Files.writeString(extension.resolve("pg_cron.control"), "relocatable = false\n");
        Files.writeString(extension.resolve("pg_stat_statements.control"), "trusted = false\ntrusted = false\n");
        Files.writeString(extension.resolve("file_fdw.control"), "comment = 'y'\n");
        writeStubPsql("printf '160004\\n'\n");
        writeStubPgConfig();

        assertEquals(0, runControlsScript());
        assertEquals(0, runControlsScript());

        assertEquals("comment = 'x'\nrelocatable = true\ntrusted = true\n",
                Files.readString(extension.resolve("dblink.control")));
        assertEquals("trusted = true\nrelocatable = true\n", Files.readString(extension.resolve("dblink--1.1.control")));
        assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink--1.2.control")));
        assertEquals("relocatable = false\ntrusted = true\n", Files.readString(extension.resolve("pg_cron.control")));
        assertEquals("trusted = true\n", Files.readString(extension.resolve("pg_stat_statements.control")));
        assertEquals("comment = 'y'\n", Files.readString(extension.resolve("file_fdw.control")));
        assertFalse(Files.exists(extension.resolve("vector.control")));
        try (Stream<Path> files = Files.list(extension)) {
            assertEquals(6, files.count());
        }
    }

    @Test
    void untrustedExtensionControlsScriptLeavesAServerBeforeVersion13Alone() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "relocatable = true\n");
        writeStubPsql("printf '120015\\n'\n");
        writeStubPgConfig();

        assertEquals(0, runControlsScript());

        assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink.control")));
    }

    @Test
    void untrustedExtensionControlsScriptFailsWherePgConfigFails() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "relocatable = true\n");
        writeStubPsql("printf '160004\\n'\n");
        RunnableFile.write(tempDir.resolve("pg_config"), "#!/bin/sh\nexit 1\n");

        assertNotEquals(0, runControlsScript());
        assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink.control")));
    }

    @Test
    void untrustedExtensionControlsScriptFailsWhereTheExtensionDirectoryIsReadOnly() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "relocatable = true\n");
        writeStubPsql("printf '160004\\n'\n");
        writeStubPgConfig();
        assertTrue(extension.toFile().setWritable(false));
        try {
            Assumptions.assumeFalse(Files.isWritable(extension), "the runner ignores directory permissions");
            assertNotEquals(0, runControlsScript());
            assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink.control")));
        } finally {
            assertTrue(extension.toFile().setWritable(true));
        }
    }

    @Test
    void controlsFailureLeavesThemUntrustedWarnsAndRunsTheScriptOnce() {
        RdsContainerManager manager = Mockito.spy(new RdsContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(EmulatorConfig.class),
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class)));
        Mockito.doReturn(new ContainerExec.Result(127, "", "sh: pg_config: not found", false))
                .when(manager).execInContainer(eq("container-id"), any(), anyList(), anyInt());
        List<String> warnings = new ArrayList<>();
        Logger logger = Logger.getLogger(RdsContainerManager.class.getName());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record.getMessage() + " " + Arrays.toString(record.getParameters()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            assertDoesNotThrow(() -> manager.prepareUntrustedExtensionControls("floci-rds-db1", "container-id", "admin"));
        } finally {
            logger.removeHandler(handler);
        }

        verify(manager, times(1)).execInContainer(eq("container-id"), any(), anyList(), anyInt());
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("floci-rds-db1") && warnings.getFirst().contains("pg_config: not found"),
                warnings.getFirst());
    }

    @Test
    void controlsExecExceptionDoesNotFailTheStartEither() {
        RdsContainerManager manager = Mockito.spy(new RdsContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(EmulatorConfig.class),
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class)));
        Mockito.doThrow(new IllegalStateException("exec refused"))
                .when(manager).execInContainer(eq("container-id"), any(), anyList(), anyInt());

        assertDoesNotThrow(() -> manager.prepareUntrustedExtensionControls("floci-rds-db1", "container-id", "admin"));

        verify(manager, times(1)).execInContainer(eq("container-id"), any(), anyList(), anyInt());
    }

    @Test
    void extensionGuardNamesExactlyTheUntrustedExtensions() {
        String sql = RdsContainerManager.postgresExtensionPrivilegeSql();

        assertTrue(sql.contains("ANY ('{" + String.join(",", RdsContainerManager.UNTRUSTED_EXTENSIONS)
                + "}'::name[])"));
        assertFalse(sql.contains("@UNTRUSTED_EXTENSIONS@"));
        assertFalse(sql.contains("@USER_EVENT_TRIGGERS@"));
        assertFalse(sql.contains("@RUNNING_COMMANDS@"));
        assertTrue(sql.indexOf("GRANT USAGE ON SCHEMA cron") < sql.indexOf("ALTER EVENT TRIGGER %I ENABLE'"),
                "the superuser's GRANT comes before the event triggers of users fire again");
    }

    /**
     * Logical decoding can leave the transaction's resource owner current, which a SQL function's query cannot
     * release its snapshot under: each built-in is called only from a PL/pgSQL block with an exception handler,
     * which puts the owner back, and both SQL functions reach it through that block.
     */
    @Test
    void slotFunctionsCallEachBuiltInOnlyFromAPlpgsqlBlockThatRaisesAgain() {
        String sql = RdsContainerManager.postgresSlotFunctionsSql().replaceAll("\\s+", " ");

        assertEquals(1, sql.split("'floci_' \\|\\| builtin.base, arguments", -1).length - 1,
                "the renamed built-in is called from one place: " + sql);
        assertTrue(sql.contains("EXECUTE format('CREATE FUNCTION pg_catalog.%I(%s) RETURNS %s LANGUAGE plpgsql %s'"
                + " || ' SET search_path = pg_catalog, pg_temp AS %L', 'floci_call_' || builtin.base,"));
        assertTrue(sql.contains("format('BEGIN %s EXCEPTION WHEN OTHERS THEN RAISE; END', CASE"
                + " WHEN builtin.proretset THEN format('RETURN QUERY SELECT * FROM %s;', call)"
                + " WHEN outputs IS NOT NULL THEN format('SELECT * INTO %s FROM %s;', targets, call)"
                + " WHEN builtin.result = 'void' THEN format('PERFORM %s;', call)"
                + " ELSE format('RETURN %s;', call) END)"));
        assertTrue(sql.contains("format('SELECT floci_check_slot_permissions(%s, %L); SELECT * FROM %I(%s)',"
                + " physical, builtin.wrapper, 'floci_call_' || builtin.base, arguments)"));
        assertTrue(sql.contains("format('SELECT * FROM %I(%s) WHERE floci_slot_native()'"
                + " || ' UNION ALL SELECT * FROM %I(%s) WHERE NOT floci_slot_native()',"
                + " 'floci_call_' || builtin.base, arguments, 'floci_member_' || builtin.base, arguments)"));
        assertEquals(1, sql.split("SECURITY DEFINER", -1).length - 1, "only the member function runs as its owner");
        assertTrue(sql.contains("IF EXISTS (SELECT FROM pg_proc WHERE proname = "
                + "'floci_call_pg_create_logical_replication_slot' AND pronamespace = 'pg_catalog'::regnamespace)"));
    }

    private void writeStubPgConfig() throws IOException {
        Path pgConfig = tempDir.resolve("pg_config");
        RunnableFile.write(pgConfig, "#!/bin/sh\nprintf '%s\\n' \"" + tempDir + "/share\"\n");
    }

    private int runControlsScript() throws Exception {
        ProcessBuilder builder = new ProcessBuilder("sh", "-c",
                RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", "admin")
                .redirectErrorStream(true);
        builder.environment().put("PATH", tempDir + ":" + System.getenv("PATH"));
        Process process = builder.start();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }

    private void writeStubPsql(String body) throws IOException {
        Path psql = tempDir.resolve("psql");
        RunnableFile.write(psql, "#!/bin/sh\n" + body + "exit 0\n");
    }

    /** Runs {@code script} as the superuser admin, its files under the temp directory and psql stubbed. */
    private void runStubbedScript(String script) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("sh", "-c", script.replace("/tmp/", tempDir + "/"), "sh",
                "admin").redirectErrorStream(true);
        builder.environment().put("CAPTURE", tempDir.toString());
        builder.environment().put("PATH", tempDir + ":" + System.getenv("PATH"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    @Test
    void mysqlMasterGrantSqlGrantsGlobalPrivilegesWithGrantOption() {
        String sql = RdsContainerManager.mysqlMasterGrantSql("admin");

        assertTrue(sql.contains("GRANT ALL PRIVILEGES ON *.*"));
        assertTrue(sql.contains("'admin'@'%'"));
        assertTrue(sql.contains("WITH GRANT OPTION"));
    }

    @Test
    void mysqlMasterGrantSqlEscapesQuotesAndBackslashes() {
        // Floci does not enforce AWS's MasterUsername charset, so a quote must not be able to
        // break out of the string literal in SQL executed as root.
        assertEquals("GRANT ALL PRIVILEGES ON *.* TO 'we\\'ird\\\\'@'%' WITH GRANT OPTION;",
                RdsContainerManager.mysqlMasterGrantSql("we'ird\\"));
    }

    @Test
    void passwordRotationCommandRunsAsTheMasterUserWithTheOldPassword() {
        RdsContainerManager.ExecCommand mysql = RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.MYSQL, "admin", "old-pass", "new-pass");
        assertEquals(List.of("mysql", "-uadmin"), client(mysql));
        assertEquals(List.of("MYSQL_PWD=old-pass", ExecInput.environment("SET PASSWORD = 'new-pass';")),
                mysql.env());

        assertEquals(List.of("mariadb", "-uadmin"), client(RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.MARIADB, "admin", "old-pass", "new-pass")));

        // PostgreSQL: local socket connections are trusted, so no old password appears at all.
        RdsContainerManager.ExecCommand postgres = RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.POSTGRES, "admin", "old-pass", "new-pass");
        assertEquals(List.of("psql", "-X", "-q", "-1", "-v", "ON_ERROR_STOP=1", "-U", "admin", "-d", "postgres",
                "-f", "-"), client(postgres));
        assertEquals(List.of(PostgresSuperuserSession.ENVIRONMENT,
                ExecInput.environment("ALTER ROLE \"admin\" WITH PASSWORD E'new-pass';")), postgres.env());

        RdsContainerManager.ExecCommand sqlServer = RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.SQLSERVER, "admin", "old-pass", "new-pass");
        assertEquals(List.of("/opt/mssql-tools18/bin/sqlcmd", "-S", "127.0.0.1", "-C", "-U", "admin",
                "-i", "/dev/stdin"), client(sqlServer));
        assertEquals(List.of("SQLCMDPASSWORD=old-pass", ExecInput.environment(
                "ALTER LOGIN [admin] WITH PASSWORD = N'new-pass' OLD_PASSWORD = N'old-pass';\nGO")),
                sqlServer.env());
    }

    @Test
    void aPostgresBackendsPasswordsStayOffEveryExecCommandLine() throws Exception {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, "rdsadmin\n"), 5432);

        RdsContainerHandle handle = manager.start("db1", "vol1", DatabaseEngine.POSTGRES, "postgres:16-alpine",
                "admin", "Master-Secret-1", "db");
        manager.restorePostgresSnapshot("container-id", "admin", "-- dump\n");

        String generated = handle.getPostgresSuperuser().password();
        assertEquals("rdsadmin", handle.getPostgresSuperuser().user());
        assertNoCommandLineNames(execs, generated, "Master-Secret-1");
        assertFalse(execEnvironments(execs).stream().anyMatch(env -> env.contains(generated)),
                "the server gets the verifier, never the password");
        Pattern verifier = Pattern.compile("ALTER ROLE \"rdsadmin\" WITH PASSWORD E'(SCRAM-SHA-256\\$4096:([^$]+)\\$.*)';");
        List<MatchResult> set = execEnvironments(execs).stream().flatMap(env -> verifier.matcher(env).results()).toList();
        assertEquals(2, set.size(), "the start and the restore each set the generated password");
        for (MatchResult statement : set) {
            byte[] salt = Base64.getDecoder().decode(statement.group(2));
            assertEquals(BackendAuthenticator.scramVerifier(generated, salt, 4096), statement.group(1));
        }
    }

    @Test
    void aPostgresServerWithoutScramGetsTheGeneratedPassword() {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, "rdsadmin\n90624\n"), 5432);

        RdsContainerHandle handle = manager.start("db1", "vol1", DatabaseEngine.POSTGRES, "postgres:9.6-alpine",
                "admin", "Master-Secret-1", "db");
        manager.restorePostgresSnapshot("container-id", "admin", "-- dump\n");

        String statement = "ALTER ROLE \"rdsadmin\" WITH PASSWORD E'" + handle.getPostgresSuperuser().password() + "';";
        assertEquals(2, execEnvironments(execs).stream().filter(env -> env.contains(statement)).count(),
                "the start and the restore each set the generated password");
        assertNoCommandLineNames(execs, handle.getPostgresSuperuser().password());
    }

    @Test
    void aSqlServerMastersPasswordStaysOffEveryExecCommandLine() {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, ""), 1433);

        manager.start("db1", "vol1", DatabaseEngine.SQLSERVER,
                "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04", "admin", "Master-Secret-1", null);

        assertOnlyInTheEnvironment(execs, "Master-Secret-1");
    }

    @Test
    void aRotationsPasswordsStayOffEveryExecCommandLine() {
        for (DatabaseEngine engine : List.of(DatabaseEngine.POSTGRES, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB,
                DatabaseEngine.SQLSERVER)) {
            ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
            RdsContainerManager manager = managerOn(recordingDockerClient(execs, ""), 5432);

            manager.rotateMasterPassword("db1", "container-id", engine, "admin", "Old-Secret-1", "New-Secret-2");

            List<String> secrets = engine == DatabaseEngine.POSTGRES
                    ? List.of("New-Secret-2") : List.of("Old-Secret-1", "New-Secret-2");
            assertOnlyInTheEnvironment(execs, secrets.toArray(String[]::new));
        }
    }

    @ParameterizedTest
    @EnumSource(value = DatabaseEngine.class, names = {"MYSQL", "MARIADB", "SQLSERVER"})
    void aPasswordChangeThatWasCutOffIsRepeatedWithTheNewPassword(DatabaseEngine engine) {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        DockerClient docker = recordingDockerClient(execs, "");
        ExecStartCmd start = docker.execStartCmd("exec");
        doThrow(new IllegalStateException("connection reset")).doAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        }).when(start).exec(any());

        managerOn(docker, 3306).rotateMasterPassword("db1", "container-id", engine, "admin", "Old-1", "New-2");

        String variable = engine == DatabaseEngine.SQLSERVER ? "SQLCMDPASSWORD=" : "MYSQL_PWD=";
        List<String> environments = execEnvironments(execs);
        assertEquals(2, environments.size());
        assertTrue(environments.getFirst().contains(variable + "Old-1"), environments.toString());
        assertTrue(environments.getLast().contains(variable + "New-2"), environments.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPasswordChangeSaysWhetherTheDatabaseMayHaveTheNewOne(boolean cutOff) {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        DockerClient docker = recordingDockerClient(execs, "");
        ExecStartCmd start = docker.execStartCmd("exec");
        doAnswer(invocation -> {
            if (cutOff) {
                // Ends the wait before the next try, so that the test doesn't take the minute the tries go on for.
                Thread.currentThread().interrupt();
                throw new IllegalStateException("connection reset");
            }
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        }).when(start).exec(any());
        InspectExecCmd inspect = docker.inspectExecCmd("exec");
        when(inspect.exec()).thenAnswer(invocation -> {
            Thread.currentThread().interrupt();
            InspectExecResponse refused = mock(InspectExecResponse.class);
            when(refused.getExitCodeLong()).thenReturn(1L);
            return refused;
        });
        try {
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> managerOn(docker, 3306)
                    .rotateMasterPassword("db1", "container-id", DatabaseEngine.MYSQL, "admin", "Old-1", "New-2"));

            assertEquals(cutOff, failure instanceof RdsContainerManager.UnconfirmedPasswordException);
        } finally {
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void passwordRotationSqlUsesEngineSyntaxAndEscapes() {
        assertEquals("SET PASSWORD = 'a\\'b';",
                RdsContainerManager.mysqlPasswordRotationSql(DatabaseEngine.MYSQL, "a'b"));
        // MariaDB only accepts the PASSWORD() form.
        assertEquals("SET PASSWORD = PASSWORD('a\\'b');",
                RdsContainerManager.mysqlPasswordRotationSql(DatabaseEngine.MARIADB, "a'b"));
        assertEquals("ALTER ROLE \"we\"\"ird\" WITH PASSWORD E'a''b';",
                RdsContainerManager.postgresPasswordRotationSql("we\"ird", "a'b"));
        // An escape string, so a backslash before the quote cannot end it with standard_conforming_strings off.
        assertEquals("ALTER ROLE \"admin\" WITH PASSWORD E'a\\\\'';\\\\! id';",
                RdsContainerManager.postgresPasswordRotationSql("admin", "a\\';\\! id"));
    }

    @Test
    void needsMasterGrantSkipsRootAndPostgres() {
        assertTrue(RdsContainerManager.needsMasterGrant(DatabaseEngine.MYSQL, "admin"));
        assertTrue(RdsContainerManager.needsMasterGrant(DatabaseEngine.MARIADB, "admin"));
        assertFalse(RdsContainerManager.needsMasterGrant(DatabaseEngine.MYSQL, "root"));
        assertFalse(RdsContainerManager.needsMasterGrant(DatabaseEngine.POSTGRES, "admin"));
        assertFalse(RdsContainerManager.needsMasterGrant(DatabaseEngine.MYSQL, null));
    }

    @Test
    void mysqlRootMasterStartDoesNotInstallAnInitScript() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        verify(lifecycleManager, never()).getDockerClient();
    }

    @Test
    void aLogReadThatTimesOutFailsAndClosesTheStream() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        DockerClient dockerClient = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        LogContainerCmd logCmd = mock(LogContainerCmd.class);
        when(dockerClient.logContainerCmd("slow")).thenReturn(logCmd);
        when(logCmd.withStdOut(true)).thenReturn(logCmd);
        when(logCmd.withStdErr(true)).thenReturn(logCmd);
        when(logCmd.withTimestamps(true)).thenReturn(logCmd);
        when(logCmd.withTail(RdsContainerManager.MAX_LOG_LINES)).thenReturn(logCmd);
        Closeable stream = mock(Closeable.class);
        // Docker starts the stream and sends one frame, then never completes.
        when(logCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onStart(stream);
            callback.onNext(new Frame(StreamType.STDOUT,
                    "2026-10-15T10:00:00Z partial\n".getBytes(StandardCharsets.UTF_8)));
            return callback;
        });

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        IllegalStateException timedOut = assertThrows(IllegalStateException.class,
                () -> manager.readLog("slow", Duration.ofMillis(50)));
        assertTrue(timedOut.getMessage().contains("Timed out"), timedOut.getMessage());
        verify(stream).close();
    }

    @Test
    void mysqlNonRootMasterStartInstallsGrantInitScriptBeforeStart() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class);
        when(dockerClient.copyArchiveToContainerCmd(any())).thenReturn(copyCmd);
        when(copyCmd.withRemotePath(any())).thenReturn(copyCmd);
        when(copyCmd.withTarInputStream(any())).thenReturn(copyCmd);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "admin", "password", "db");

        verify(copyCmd).withRemotePath("/docker-entrypoint-initdb.d");
        ArgumentCaptor<InputStream> tarCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(copyCmd).withTarInputStream(tarCaptor.capture());
        try (TarArchiveInputStream tar = new TarArchiveInputStream(tarCaptor.getValue())) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertEquals("floci-master-grants.sql", entry.getName());
            assertEquals(RdsContainerManager.mysqlMasterGrantSql("admin"),
                    new String(tar.readAllBytes(), StandardCharsets.UTF_8));
        }
        // The script lands on the created container before it starts, so the entrypoint's
        // one-time init phase is the thing that runs it.
        InOrder order = Mockito.inOrder(dockerClient, lifecycleManager);
        order.verify(dockerClient).copyArchiveToContainerCmd("container-id");
        order.verify(lifecycleManager).startCreated(ArgumentMatchers.eq("container-id"), any());
    }

    @Test
    void postgres18UsesParentDataMount() {
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:18.4-alpine"));
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "registry.example.com/postgres:18-alpine"));
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES,
                        "postgres:18.4-alpine@sha256:1234567890abcdef"));
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES,
                        "localhost:5000/postgres:18.4-alpine"));
    }

    @Test
    void olderPostgresUsesLegacyDataMount() {
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:16-alpine"));
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:17.6"));
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:latest"));
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "localhost:5000/postgres"));
    }

    @Test
    void containerizedHostPathModeDoesNotCreateHostDataDirectory() {
        Path hostRoot = tempDir.resolve("host-root");
        Path dbPath = hostRoot.resolve("rds").resolve("db1");
        EmulatorConfig config = config(hostRoot);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertFalse(Files.exists(dbPath));
        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        Bind bind = spec.getValue().binds().getFirst();
        assertEquals(dbPath.toString(), bind.getPath());
        assertEquals("/var/lib/mysql", bind.getVolume().getPath());
    }

    @Test
    void legacyForeignAccountRuntimeReusesBareHostPath() {
        Path hostRoot = tempDir.resolve("host-root");
        Path dbPath = hostRoot.resolve("rds").resolve("db1");
        EmulatorConfig config = config(hostRoot);
        when(config.defaultAccountId()).thenReturn("000000000000");
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-id", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        String runtimeId = "arn:aws:rds:us-west-2:222222222222:db:db1";
        manager.start(runtimeId, "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(dbPath.toString(), spec.getValue().binds().getFirst().getPath());
        assertEquals("floci-aws-rds-db1", spec.getValue().name());
        verify(logStreamer).attachPolledForAccount(
                "222222222222", "container-id", "/aws/rds/instance/db1/error",
                "log-stream", "us-west-2", "rds:" + runtimeId);
    }

    @Test
    void startLabelsContainerWithResourceIdentityFromRuntimeArn() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-west-2:222222222222:db:db1", "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(
                Map.of("io.floci", "aws",
                        "io.floci.service", "rds",
                        "io.floci.resource-id", "db1",
                        "io.floci.account", "222222222222",
                        "io.floci.region", "us-west-2",
                        "io.floci.owner", ContainerStorageHelper.ownerIdentity(config)),
                spec.getValue().labels());
    }

    @Test
    void startLabelsContainerWithResourceIdentityFallingBackToDefaultAccountAndRegion() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(
                Map.of("io.floci", "aws",
                        "io.floci.service", "rds",
                        "io.floci.resource-id", "db1",
                        "io.floci.account", "000000000000",
                        "io.floci.region", "us-east-1",
                        "io.floci.owner", ContainerStorageHelper.ownerIdentity(config)),
                spec.getValue().labels());
    }

    @Test
    void sameNamedResourcesKeepIndependentActiveContainerEntries() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3307))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-east-1:111111111111:db:db1", "db1",
                "db-RESOURCE-A", "floci-rds-volume-a", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        manager.start("arn:aws:rds:us-east-1:222222222222:db:db1", "db1",
                "db-RESOURCE-B", "floci-rds-volume-b", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        SideBySideStops stops = new SideBySideStops(2);
        doAnswer(stops).when(lifecycleManager).stopAndRemoveStrict(any(), any(), anyInt(), anyBoolean());

        manager.stopAll();

        stops.assertBegunTogether();
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(
                any(), ArgumentMatchers.isNull(), anyInt(), eq(true));
    }

    @Test
    void sameNamedResourcesWithEqualVolumeIdsUseIndependentNamedVolumes() {
        EmulatorConfig config = config(Path.of("data"));
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().mode()).thenReturn("memory");
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3307))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeA = "arn:aws:rds:us-east-1:111111111111:db:db1";
        String runtimeB = "arn:aws:rds:us-east-1:222222222222:db:db1";
        String volumeA = "floci-rds-111111111111-us-east-1-db_db1-shared-volume";
        String volumeB = "floci-rds-222222222222-us-east-1-db_db1-shared-volume";

        RdsContainerHandle handleA = manager.start(
                runtimeA, "db1", "db-RESOURCE-A", volumeA, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        manager.start(runtimeB, "db1", "db-RESOURCE-B", volumeB, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        verify(lifecycleManager).ensureOwnedVolume(eq(volumeA), any());
        verify(lifecycleManager).ensureOwnedVolume(eq(volumeB), any());
        verify(lifecycleManager, never()).ensureVolume(anyString());
        manager.stop(handleA);
        manager.removeVolume(runtimeA, "db-RESOURCE-A", volumeA);
        verify(lifecycleManager).removeOwnedVolumeStrict(volumeA);
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(volumeB);
    }

    @Test
    void competingLegacyHostPathClaimFailsBeforeTouchingDocker() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-east-1:111111111111:db:same", "same", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:cluster:same", "same", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).removeIfFlociCreatedExistsStrict(eq("floci-rds-same"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-rds-same");
        verify(lifecycleManager, times(1)).create(any());
    }

    @Test
    void competingLegacyContainerNameClaimFailsBeforeTouchingDocker() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String sharedLegacyName = "floci-rds-shared-volume";

        manager.start("arn:aws:rds:us-east-1:111111111111:db:first", "first",
                "first-storage", sharedLegacyName, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:db:second", "second",
                "second-storage", sharedLegacyName, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).removeIfFlociCreatedExistsStrict(eq(sharedLegacyName), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict(sharedLegacyName);
        verify(lifecycleManager, times(1)).create(any());
    }

    @Test
    void activeNamedVolumeIsNotRemovedUntilOwnerStops() {
        EmulatorConfig config = config(Path.of("data"));
        when(config.storage().mode()).thenReturn("memory");
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtime = "arn:aws:rds:us-east-1:111111111111:db:db1";
        String volume = "floci-rds-legacy-volume";

        RdsContainerHandle handle = manager.start(
                runtime, "db1", "db1", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        assertThrows(IllegalStateException.class, () ->
                manager.removeVolume(runtime, "db1", volume));
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(volume);

        manager.stop(handle);
        manager.removeVolume(runtime, "db1", volume);
        verify(lifecycleManager).removeOwnedVolumeStrict(volume);
    }

    @Test
    void aVolumeDockerDoesNotHaveIsSetUpByItsServer() {
        RdsContainerManager manager = volumeManager(Path.of("data"),
                new NotFoundException("no such volume: floci-aws-rds-db1"));

        assertTrue(manager.setsUpNewVolume(DatabaseEngine.MYSQL, "floci-aws-rds-db1"));
        assertTrue(manager.setsUpNewVolume(DatabaseEngine.MARIADB, "floci-aws-rds-db1"));
        assertTrue(manager.setsUpNewVolume(DatabaseEngine.POSTGRES, "floci-aws-rds-db1"));
        assertFalse(manager.setsUpNewVolume(DatabaseEngine.SQLSERVER, "floci-aws-rds-db1"));
        assertFalse(manager.setsUpNewVolume(DatabaseEngine.MYSQL, null));
    }

    @Test
    void aVolumeDockerHasOrSaysNothingAboutIsNotNew() {
        assertFalse(volumeManager(Path.of("data"), null)
                .setsUpNewVolume(DatabaseEngine.MYSQL, "floci-aws-rds-db1"));
        assertFalse(volumeManager(Path.of("data"), new IllegalStateException("Docker does not answer"))
                .setsUpNewVolume(DatabaseEngine.MYSQL, "floci-aws-rds-db1"));
    }

    @Test
    void aHostPathIsNotANewVolume() {
        assertFalse(volumeManager(tempDir.resolve("host-root"), new NotFoundException("no such volume"))
                .setsUpNewVolume(DatabaseEngine.MYSQL, "floci-aws-rds-db1"));
    }

    /** A manager whose Docker answers a look at any volume, or fails it with {@code failure}. */
    private static RdsContainerManager volumeManager(Path storage, RuntimeException failure) {
        InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
        if (failure != null) {
            when(inspect.exec()).thenThrow(failure);
        }
        DockerClient docker = mock(DockerClient.class);
        when(docker.inspectVolumeCmd(anyString())).thenReturn(inspect);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        EmulatorConfig config = config(storage);
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));
    }

    @Test
    void tryStartReportsUnavailableInsteadOfThrowingWhenNoDockerDaemonIsReachable() {
        // Floci running inside Docker without a mounted daemon socket: the RDS control plane must
        // keep working, so the failure is reported rather than propagated.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("Failed to inspect stale container floci-aws-rds-db1"))
                .when(lifecycleManager).removeIfFlociCreatedExistsStrict(any(), anyBoolean(), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        for (int attempt = 0; attempt < 3; attempt++) {
            assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                    DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()),
                    "attempt " + attempt + " should report unavailable");
        }
        assertFalse(manager.isDockerReachable());
        // No container was created, so no cleanup identity is retained for the runtime.
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
    }

    @Test
    void tryStartPropagatesFailuresRaisedWhileTheDaemonIsReachable() {
        // A reachable daemon that cannot start the container is a genuine failure, not a
        // degraded mode: CreateDBInstance must still surface it.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("no such image: mysql:8.0"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.tryStart("arn:aws:rds:us-east-1:000000000000:db:db1", "db1", "db1",
                        "floci-rds-db1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));

        assertEquals("no such image: mysql:8.0", failure.getMessage());
        assertTrue(manager.isDockerReachable());
    }

    @Test
    void aRenamedRuntimeKeepsItsPostgresSuperuserLogin() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "blue-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("blue", 3306))));
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String blue = "arn:aws:rds:us-east-1:000000000000:db:blue";
        String green = "arn:aws:rds:us-east-1:000000000000:db:green";
        manager.start(blue, "blue", null, DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        RdsContainerHandle.PostgresSuperuser login = new RdsContainerHandle.PostgresSuperuser("rdsadmin", "secret",
                "verifier");
        manager.getActiveHandle(blue).setPostgresSuperuser(login);

        manager.renameRuntime(blue, green, "green");

        assertSame(login, manager.postgresHandoverLogin(green));
        assertEquals("rdsadmin", manager.postgresSuperuser("blue-container", "admin"));
        assertNull(manager.postgresHandoverLogin(blue));
    }

    @Test
    void tryStartSucceedsForTheSameRuntimeOnceADaemonAppears() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        // With the daemon away, the stale-name check and the cleanup after it each fail on their own.
        doAnswer(invocation -> {
            throw new IllegalStateException("Failed to inspect stale container floci-aws-rds-db1");
        }).when(lifecycleManager).removeIfFlociCreatedExistsStrict(any(), anyBoolean(), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));

        // A Docker daemon appears.
        Mockito.reset(lifecycleManager);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "late-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("late-container", handle.getContainerId());
        assertEquals(3306, handle.getPort());
        assertEquals(handle, manager.getActiveHandle(runtimeId));
    }

    @Test
    void tryStartKeepsAndLaterCleansTheIdentityOfAContainerCreatedBeforeTheDaemonWentAway() {
        // Docker answered the create and then went away: the created container must stay known
        // so the retry removes it once the daemon is back, rather than being forgotten.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("created-container");
        when(lifecycleManager.startCreated(any(), any()))
                .thenThrow(new IllegalStateException("java.net.SocketException: Connection reset"));
        doThrow(new IllegalStateException("Failed to remove container created-container"))
                .when(lifecycleManager).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("created-container", manager.getActiveHandle(runtimeId).getContainerId());

        // Still no daemon: the retry keeps the identity rather than dropping it.
        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("created-container", manager.getActiveHandle(runtimeId).getContainerId());

        // The daemon is back: the leftover is removed first, then the start goes through.
        Mockito.reset(lifecycleManager);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "late-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("late-container", handle.getContainerId());
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("created-container"), any(), anyInt(), eq(true));
    }

    @Test
    void tryStartKeepsFixedNameWhenCreateResponseAndCleanupAreLost() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("connection reset after Docker create"));
        // The name is clear before the create; the cleanup after the lost response then fails.
        doNothing()
                .doThrow(new IllegalStateException("fixed-name cleanup unavailable"))
                .when(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-db1"), eq(true), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("floci-aws-rds-db1", manager.getActiveHandle(runtimeId).getContainerId());

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("floci-aws-rds-db1", manager.getActiveHandle(runtimeId).getContainerId());

        Mockito.reset(lifecycleManager);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "late-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("late-container", handle.getContainerId());
        // The retained name is cleared through the label check, then checked again before the create.
        verify(lifecycleManager, times(2))
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-db1"), eq(true), any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(eq("floci-aws-rds-db1"), any(), anyInt(), anyBoolean());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-aws-rds-db1");
    }

    @Test
    void tryStartRetriesACleanupThatFailedAfterAStop() {
        // The service stops a container whose auth proxy did not start. When that stop fails
        // the handle and claim stay retained, and the runtime's next start must clean them up
        // rather than fail on the claim forever.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("first-container",
                        Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo("second-container",
                        Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        doThrow(new IllegalStateException("Failed to remove container first-container"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(
                        ArgumentMatchers.eq("first-container"), any(), anyInt(), eq(true));
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        RdsContainerHandle first = manager.start(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        assertThrows(IllegalStateException.class, () -> manager.stop(first));
        assertEquals(first, manager.getActiveHandle(runtimeId));

        RdsContainerHandle retried = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("second-container", retried.getContainerId());
        assertEquals(retried, manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(
                ArgumentMatchers.eq("first-container"), any(), anyInt(), eq(true));
    }

    @Test
    void resolveBackendEndpointUsesTheActiveRuntimeContainerAndPreferredNetwork() {
        EmulatorConfig config = config(tempDir.resolve("endpoint-root"));
        when(config.services().rds().dockerNetwork()).thenReturn(Optional.of("rds-network"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-a", Map.of(3306,
                new ContainerLifecycleManager.EndpointInfo("old-address", 3306))));
        ContainerLifecycleManager.EndpointInfo currentEndpoint =
                new ContainerLifecycleManager.EndpointInfo("current-address", 3306);
        when(lifecycleManager.resolveEndpoint("container-a", 3306, "rds-network"))
                .thenReturn(currentEndpoint);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";
        manager.start(runtimeId, "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ContainerLifecycleManager.EndpointInfo resolved =
                manager.resolveBackendEndpoint(runtimeId, DatabaseEngine.MYSQL);

        assertSame(currentEndpoint, resolved);
        verify(lifecycleManager).resolveEndpoint("container-a", 3306, "rds-network");
        verify(lifecycleManager, never()).probeContainer(any());
    }

    @Test
    void resolveBackendEndpointUsesTheGlobalDockerNetworkFallback() {
        EmulatorConfig config = config(tempDir.resolve("global-network-root"));
        when(config.docker().network()).thenReturn(Optional.of("global-network"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-a", Map.of(3306,
                new ContainerLifecycleManager.EndpointInfo("old-address", 3306))));
        ContainerLifecycleManager.EndpointInfo currentEndpoint =
                new ContainerLifecycleManager.EndpointInfo("current-address", 3306);
        when(lifecycleManager.resolveEndpoint("container-a", 3306, "global-network"))
                .thenReturn(currentEndpoint);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";
        manager.start(runtimeId, "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ContainerLifecycleManager.EndpointInfo resolved =
                manager.resolveBackendEndpoint(runtimeId, DatabaseEngine.MYSQL);

        assertSame(currentEndpoint, resolved);
        verify(lifecycleManager).resolveEndpoint("container-a", 3306, "global-network");
    }

    @Test
    void resolveBackendEndpointFailsWhenRuntimeIsInactive() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.resolveBackendEndpoint(
                        "arn:aws:rds:us-east-1:000000000000:db:missing",
                        DatabaseEngine.POSTGRES));

        assertTrue(failure.getMessage().contains("has no active container"));
    }

    @Test
    void postgresStartupInitializesDatabaseFunctionsAfterIamReadiness() {
        String containerId = "postgres-startup";
        DockerClient docker = databaseDockerClient(containerId);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = postgresStartupManager(docker, lifecycle, containerId);

        RdsContainerHandle handle = manager.start("pg-merge", "vol-pg-merge", DatabaseEngine.POSTGRES,
                "postgres:16-alpine", "admin", "password", "appdb");

        try {
            ArgumentCaptor<String[]> commands = ArgumentCaptor.forClass(String[].class);
            verify(docker.execCreateCmd(containerId), times(4)).withCmd(commands.capture());
            List<String[]> calls = commands.getAllValues();
            assertTrue(List.of(calls.get(0)).contains("psql"));
            assertEquals(List.of(ExecInput.command("psql", "-h", "127.0.0.1", "-X", "-q", "-1", "-v",
                    "ON_ERROR_STOP=1", "-U", "admin", "-d", "postgres", "-f", "-")), List.of(calls.get(1)));
            assertTrue(execEnvironments(docker.execCreateCmd(containerId)).contains(
                    PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS + "\n"
                            + ExecInput.environment(RdsContainerManager.postgresIamRoleInitSql())));
            assertEquals(List.of("sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", "admin"),
                    List.of(calls.get(2)));
            assertEquals(List.of("sh", "-c", RdsContainerManager.postgresUntrustedExtensionControlsScript(),
                    "sh", "admin"), List.of(calls.get(3)));
            assertEquals("admin", manager.postgresSuperuser(containerId, "admin"));
        } finally {
            manager.stop(handle);
        }
    }

    /** A database's owner may give each session in it settings, a search path of its own among them. */
    @Test
    void everyPostgresClientOfFlociStartsWithItsOwnSettings() {
        String containerId = "postgres-settings";
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        DockerClient docker = recordingDockerClient(execs, "");
        stubContainerState(docker, containerId, true);
        RdsContainerManager manager = postgresStartupManager(docker, mock(ContainerLifecycleManager.class), containerId);
        RdsContainerHandle handle = manager.start("pg-settings", "vol-pg-settings", DatabaseEngine.POSTGRES,
                "postgres:16-alpine", "admin", "password", "appdb");
        try {
            manager.rotateMasterPassword("pg-settings", containerId, DatabaseEngine.POSTGRES, "admin", "old", "new");
            manager.changeMasterLogin("pg-settings", containerId, "admin", true);
            manager.createPostgresSnapshot(containerId, "admin");
            manager.restorePostgresSnapshot(containerId, "admin", "");
            manager.queryPostgres(containerId, "admin", "appdb", "SELECT 1");
            manager.renamePostgresDatabase(containerId, "admin", "appdb", "renamed");
        } finally {
            manager.stop(handle);
        }

        List<String> withoutSettings = new ArrayList<>();
        List<String> withTriggers = new ArrayList<>();
        int clients = 0;
        String command = "";
        String environment = "";
        for (Invocation call : Mockito.mockingDetails(execs).getInvocations()) {
            switch (call.getMethod().getName()) {
                case "withCmd" -> command = String.join(" ", (String[]) call.getRawArguments()[0]);
                case "withEnv" -> environment = String.join(" ", call.<List<String>>getArgument(0));
                case "exec" -> {
                    if (command.contains("psql") || command.contains("pg_dumpall") || command.contains("restore.sh")) {
                        clients++;
                        if (!(environment + " " + command).contains(PostgresSuperuserSession.ENVIRONMENT)) {
                            withoutSettings.add(command);
                        }
                        if (!(environment + " " + command).contains(
                                PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS)) {
                            withTriggers.add(command);
                        }
                    }
                    environment = "";
                }
                default -> { }
            }
        }
        assertEquals(List.of(), withoutSettings);
        assertEquals(10, clients, "the start runs four, each of the calls one");
        assertEquals(2, withTriggers.size(), "PostgreSQL takes that setting from a superuser alone, and the lookup of"
                + " the superuser and the change of the password sign in as the master: " + withTriggers);
    }

    /**
     * A failed dump must not keep an instance from its snapshot, nor a delete from its final one. One that timed out
     * still runs in the container.
     */
    @ParameterizedTest
    @CsvSource({"0, 0, UTF8", "1, 0, UTF8 SQL_ASCII", "1, 1, UTF8 SQL_ASCII", "-1, 0, UTF8"})
    void aSnapshotThatFailsInUtf8IsTakenInTheEncodingOfEachDatabase(long utf8Exit, long ownExit, String encodings) {
        RdsContainerManager manager = Mockito.spy(postgresStartupManager(mock(DockerClient.class),
                mock(ContainerLifecycleManager.class), "postgres-dump"));
        List<String> asked = new ArrayList<>();
        doAnswer(exec -> {
            String environment = String.join(" ", exec.<List<String>>getArgument(2));
            assertTrue(environment.startsWith(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS
                    + " PGCLIENTENCODING="), environment);
            String encoding = environment.substring(environment.lastIndexOf('=') + 1);
            asked.add(encoding);
            exec.<OutputStream>getArgument(4).write(("dump in " + encoding).getBytes(StandardCharsets.UTF_8));
            exec.<OutputStream>getArgument(5).write("no equivalent in encoding".getBytes(StandardCharsets.UTF_8));
            long exitCode = "UTF8".equals(encoding) ? utf8Exit : ownExit;
            return new ContainerExec.Result(exitCode, "", "", exitCode < 0);
        }).when(manager).execInContainer(eq("postgres-dump"), any(), anyList(), anyInt(), any(), any());

        if (utf8Exit < 0 || utf8Exit != 0 && ownExit != 0) {
            assertThrows(RuntimeException.class, () -> manager.createPostgresSnapshot("postgres-dump", "admin"));
        } else {
            assertEquals("dump in " + (utf8Exit == 0 ? "UTF8" : "SQL_ASCII"),
                    manager.createPostgresSnapshot("postgres-dump", "admin"));
        }
        assertEquals(encodings, String.join(" ", asked));
    }

    /** psql takes a -d with an equals sign for a connection string, whose options replace Floci's own. */
    @Test
    void aQueryNamesItsDatabaseInTheEnvironment() {
        String containerId = "postgres-query";
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        DockerClient docker = recordingDockerClient(execs, "");
        stubContainerState(docker, containerId, true);
        RdsContainerManager manager = postgresStartupManager(docker, mock(ContainerLifecycleManager.class), containerId);

        manager.queryPostgres(containerId, "admin", "options=-csearch_path=x", "SELECT 1");

        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(execs, atLeastOnce()).withCmd(command.capture());
        List<String> query = List.of(command.getValue());
        assertTrue(query.contains("PGDATABASE=options=-csearch_path=x"), query.toString());
        assertFalse(query.contains("-d"), query.toString());
        assertEquals("SELECT 1", query.getLast());
    }

    @Test
    void postgresIamFailureAbortsStartupBeforeDatabaseFunctions() {
        String containerId = "postgres-failed-startup";
        DockerClient docker = databaseDockerClient(containerId);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = postgresStartupManager(docker, lifecycle, containerId);
        IllegalStateException refused = new IllegalStateException("IAM initialization refused");

        try (MockedStatic<PostgresIamReadiness> readiness = mockStatic(PostgresIamReadiness.class,
                Mockito.withSettings().mockMaker(MockMakers.INLINE))) {
            readiness.when(() -> PostgresIamReadiness.await(eq(docker), anyString(), eq(containerId), any(String[].class),
                    ArgumentMatchers.<String>anyList()))
                    .thenThrow(refused);
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> manager.start("pg-failed-merge", "vol-pg-failed-merge", DatabaseEngine.POSTGRES,
                            "postgres:16-alpine", "admin", "password", "appdb"));
            assertSame(refused, failure);
            verify(docker.execCreateCmd(containerId), times(1)).withCmd(any(String[].class));
            assertNull(manager.getActiveHandle("pg-failed-merge"));
        }
    }

    private RdsContainerManager postgresStartupManager(DockerClient docker, ContainerLifecycleManager lifecycle,
                                                       String containerId) {
        stubStarts(lifecycle, new ContainerLifecycleManager.ContainerInfo(containerId,
                Map.of(5432, new ContainerLifecycleManager.EndpointInfo("postgres", 5432))));
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(docker.copyArchiveToContainerCmd(containerId))
                .thenReturn(mock(CopyArchiveToContainerCmd.class, RETURNS_SELF));
        return daemonlessCapableManager(lifecycle);
    }

    private RdsContainerManager daemonlessCapableManager(ContainerLifecycleManager lifecycleManager) {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                mock(ContainerDetector.class),
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
    }

    @Test
    void failedStartReleasesClaimsForSameRuntimeRetry() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("Docker unavailable"))
                .thenReturn("container-b");
        when(lifecycleManager.startCreated(
                ArgumentMatchers.eq("container-b"), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";
        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        RdsContainerHandle retried = manager.start(
                runtimeId, "legacy", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertEquals("container-b", retried.getContainerId());
        // Each start checks both names; the failed create's cleanup checks the current one again.
        verify(lifecycleManager, times(2)).removeIfFlociCreatedExistsStrict(eq("floci-rds-legacy"), eq(true), any());
        verify(lifecycleManager, times(3))
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-legacy"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(eq("floci-aws-rds-legacy"), any(), anyInt(), anyBoolean());
    }

    @Test
    void postCreateFailureCleansContainerBeforeReleasingOwnership() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3307))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        when(logStreamer.attachPolledForAccount(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("log attach failed"))
                .thenReturn(null);
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String volume = "floci-rds-legacy-volume";

        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        RdsContainerHandle retried = manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        assertEquals("container-b", retried.getContainerId());
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-a"),
                ArgumentMatchers.isNull(), anyInt(), eq(true));
    }

    @Test
    void failedPostCreateCleanupRetainsContainerIdentityForRuntimeRetry() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        when(logStreamer.attachPolledForAccount(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("log attach failed"));
        doThrow(new IllegalStateException("Docker cleanup failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", "legacy", "floci-rds-legacy-volume",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("container-a", manager.getActiveHandle(runtimeId).getContainerId());
        manager.stopByRuntimeId(runtimeId);
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));
    }

    @Test
    void failedStartCleanupRetainsCreatedContainerIdentityAndOwnership() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("created-container");
        when(lifecycleManager.startCreated(
                ArgumentMatchers.eq("created-container"), any()))
                .thenThrow(new IllegalStateException("Docker start failed"));
        doThrow(new IllegalStateException("Docker cleanup failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", "legacy", "floci-rds-legacy-volume",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("created-container", manager.getActiveHandle(runtimeId).getContainerId());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", "floci-rds-legacy-volume", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).create(any());

        manager.stopByRuntimeId(runtimeId);
        assertNull(manager.getActiveHandle(runtimeId));
    }

    @Test
    void failedStaleRemovalRetainsContainerNameAndOwnership() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("stale removal failed"))
                .doNothing()
                .when(lifecycleManager).removeIfFlociCreatedExistsStrict(
                        eq("floci-rds-legacy-volume"), eq(true), any());
        // The current name is clear before the create, its cleanup then fails, and the retry clears it.
        doNothing()
                .doThrow(new IllegalStateException("cleanup retry failed"))
                .doNothing()
                .when(lifecycleManager).removeIfFlociCreatedExistsStrict(
                        eq("floci-aws-rds-legacy-volume"), eq(true), any());
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", "legacy", "floci-rds-legacy-volume",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("floci-aws-rds-legacy-volume",
                manager.getActiveHandle(runtimeId).getContainerId());
        verify(lifecycleManager, never()).create(any());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", "floci-rds-legacy-volume", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));

        manager.stopByRuntimeId(runtimeId);
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, times(3)).removeIfFlociCreatedExistsStrict(
                eq("floci-aws-rds-legacy-volume"), eq(true), any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any(), anyInt(), anyBoolean());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void stopForDeleteRemovesPersistedCurrentAndLegacyContainerNames() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.stopForDelete("arn:aws:rds:us-east-1:111111111111:db:legacy",
                "floci-rds-legacy-volume");

        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-legacy-volume"), eq(true), any());
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-rds-legacy-volume"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void failedFixedNameDeleteRetainsOwnershipForRetry() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("fixed-name removal failed"))
                .doNothing()
                .when(lifecycleManager).removeIfFlociCreatedExistsStrict(
                        eq("floci-aws-rds-legacy-volume"), eq(true), any());
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () ->
                manager.stopForDelete(runtimeId, "floci-rds-legacy-volume"));
        assertEquals("floci-aws-rds-legacy-volume",
                manager.getActiveHandle(runtimeId).getContainerId());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy", "legacy",
                "floci-rds-legacy-volume", DatabaseEngine.MYSQL, "mysql:8.0",
                "root", "password", "db"));
        verify(lifecycleManager, never()).create(any());

        manager.stopForDelete(runtimeId, "floci-rds-legacy-volume");
        assertNull(manager.getActiveHandle(runtimeId));
        // The retained name is retried through the label check, then the delete checks both names again.
        verify(lifecycleManager, times(3)).removeIfFlociCreatedExistsStrict(
                eq("floci-aws-rds-legacy-volume"), eq(true), any());
        verify(lifecycleManager, times(2)).removeIfFlociCreatedExistsStrict(
                eq("floci-rds-legacy-volume"), eq(true), any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any(), anyInt(), anyBoolean());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
    }

    /** A label-checked removal that refuses the name while {@code foreign} holds it, as Docker would report it. */
    private static void holdNameWhile(ContainerLifecycleManager lifecycleManager, String name, AtomicBoolean foreign) {
        Map<String, String> foreignLabels = Map.of("com.example.app", "user-database");
        doAnswer(invocation -> {
            Predicate<Map<String, String>> createdByFloci = invocation.getArgument(2);
            if (foreign.get() && !createdByFloci.test(foreignLabels)) {
                throw new IllegalStateException(
                        "Stale container " + name + ": name held by a container Floci did not create");
            }
            return null;
        }).when(lifecycleManager).removeIfFlociCreatedExistsStrict(eq(name), eq(true), any());
    }

    @Test
    void aStartWhoseNameIsHeldByAContainerFlociDidNotCreateFailsCreatesNothingAndKeepsTheName() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        AtomicBoolean foreign = new AtomicBoolean(true);
        holdNameWhile(lifecycleManager, "floci-aws-rds-db1", foreign);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertTrue(failure.getMessage().contains("Floci did not create"), failure.getMessage());
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), anyBoolean());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
        // The runtime keeps the name and its storage until the name is clear, so no other runtime takes the volume.
        assertEquals("floci-aws-rds-db1", manager.getActiveHandle(runtimeId).getContainerId());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:000000000000:db:other", "other", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, never()).create(any());

        // Once its holder removes the foreign container, the runtime's next start clears the name and starts.
        foreign.set(false);
        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("container-id", handle.getContainerId());
        assertEquals(handle, manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
    }

    @Test
    void theStaleNameCheckAcceptsTheLabelsThisFlociWritesAndNoOtherOwner() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        Map<String, Predicate<Map<String, String>>> checks = new LinkedHashMap<>();
        doAnswer(invocation -> {
            String name = invocation.getArgument(0);
            Predicate<Map<String, String>> createdByFloci = invocation.getArgument(2);
            checks.put(name, createdByFloci);
            return null;
        }).when(lifecycleManager).removeIfFlociCreatedExistsStrict(anyString(), eq(true), any());
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-east-1:000000000000:db:db1", "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        Map<String, String> written = spec.getValue().labels();
        Map<String, String> otherOwner = new LinkedHashMap<>(written);
        otherOwner.put("io.floci.owner", "other-namespace/4566");
        Map<String, String> beforeOwnerLabels = new LinkedHashMap<>(written);
        beforeOwnerLabels.remove("io.floci.owner");
        Predicate<Map<String, String>> current = checks.get("floci-aws-rds-db1");
        Predicate<Map<String, String>> legacy = checks.get("floci-rds-db1");
        assertTrue(current.test(written));
        assertFalse(current.test(otherOwner));
        assertFalse(current.test(beforeOwnerLabels));
        assertFalse(current.test(Map.of()));
        assertTrue(legacy.test(beforeOwnerLabels));
        assertFalse(legacy.test(otherOwner));
    }

    @Test
    void aStartWhoseCreateResponseWasLostCleansUpOnlyThroughTheLabelCheckedName() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("connection reset after Docker create"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertThrows(IllegalStateException.class, () -> manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));

        // Once before the create, once for the container the lost response may have named.
        verify(lifecycleManager, times(2))
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-db1"), eq(true), any());
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-rds-db1"), eq(true), any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        assertNull(manager.getActiveHandle(runtimeId));
    }

    @Test
    void aHandleRebuiltWithTheFixedNameIsRemovedOnlyThroughTheLabelCheckAndOneWithAnIdByItsId() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        // A record persisted from a retained name, rebuilt after a restart.
        manager.stop(new RdsContainerHandle("floci-aws-rds-db1", "arn:aws:rds:us-east-1:000000000000:db:db1",
                "db1", null, 0));
        manager.stop(new RdsContainerHandle("abc123", "arn:aws:rds:us-east-1:000000000000:db:db2",
                "db2", "db2", 3306));

        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-db1"), eq(true), any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(eq("floci-aws-rds-db1"), any(), anyInt(), anyBoolean());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-aws-rds-db1");
        verify(lifecycleManager).stopAndRemoveStrict("abc123", null, 5, true);
    }

    @Test
    void stopForDeleteKeepsANameHeldByAContainerFlociDidNotCreateAndItsClaim() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        AtomicBoolean foreign = new AtomicBoolean(true);
        holdNameWhile(lifecycleManager, "floci-rds-legacy-volume", foreign);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () ->
                manager.stopForDelete(runtimeId, "floci-rds-legacy-volume"));

        assertEquals("floci-aws-rds-legacy-volume", manager.getActiveHandle(runtimeId).getContainerId());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy", "legacy",
                "floci-rds-legacy-volume", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());

        foreign.set(false);
        manager.stopForDelete(runtimeId, "floci-rds-legacy-volume");

        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
    }

    @Test
    void exportContainersCarryTheOwnerAndOneRunLabelForTheWholeProcess() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("create refused"));
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));

        assertThrows(IllegalStateException.class, () -> manager.startForExport(
                "arn:aws:rds:us-east-1:000000000000:export-task:first", "first", "export-first",
                "postgres:16", "admin", "password"));
        assertThrows(IllegalStateException.class, () -> manager.startForExport(
                "arn:aws:rds:us-east-1:000000000000:export-task:second", "second", "export-second",
                "postgres:16", "admin", "password"));

        ArgumentCaptor<ContainerSpec> specs = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(2)).create(specs.capture());
        String run = specs.getAllValues().getFirst().labels().get("io.floci.rds.export.run");
        assertNotNull(run);
        assertEquals(run, UUID.fromString(run).toString());
        for (ContainerSpec spec : specs.getAllValues()) {
            assertEquals(run, spec.labels().get("io.floci.rds.export.run"));
            assertEquals(ContainerStorageHelper.ownerIdentity(config), spec.labels().get("io.floci.owner"));
        }
        // Once before the create, once for the container the failed create may have left.
        verify(lifecycleManager, times(2))
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-export-first"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
        // Each export mounts a data volume of its own only when this Floci created it.
        verify(lifecycleManager).ensureOwnedVolume(eq("floci-aws-rds-export-first"), any());
        verify(lifecycleManager).ensureOwnedVolume(eq("floci-aws-rds-export-second"), any());
        verify(lifecycleManager, never()).ensureVolume(anyString());
    }

    @Test
    void discardExportRemovesOnlyAContainerFlociCreatedUnderTheNameThenItsVolume() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        manager.discardExport("export-0123456789abcdef");

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeIfFlociCreatedExistsStrict(
                eq("floci-aws-rds-export-0123456789abcdef"), eq(true), any());
        order.verify(lifecycleManager).removeOwnedVolumeStrict("floci-aws-rds-export-0123456789abcdef");
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).removeIfFlociCreatedExistsStrict(eq("floci-rds-export-0123456789abcdef"),
                anyBoolean(), any());
    }

    @Test
    void discardExportKeepsAContainerFlociDidNotCreateAndTheVolume() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        holdNameWhile(lifecycleManager, "floci-aws-rds-export-0123456789abcdef", new AtomicBoolean(true));
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        assertThrows(IllegalStateException.class, () -> manager.discardExport("export-0123456789abcdef"));

        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(anyString());
    }

    @Test
    void inProgressRuntimeClaimRejectsConcurrentDuplicateStart() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch allowCreate = new CountDownLatch(1);
        when(lifecycleManager.create(any())).thenAnswer(invocation -> {
            createEntered.countDown();
            if (!allowCreate.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test timed out waiting to create");
            }
            return "container-a";
        });
        when(lifecycleManager.startCreated(
                ArgumentMatchers.eq("container-a"), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:db1";

        CompletableFuture<RdsContainerHandle> first = CompletableFuture.supplyAsync(() ->
                manager.start(runtimeId, "db1", "storage-a", "floci-rds-volume-a",
                        DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        assertTrue(createEntered.await(5, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "db1", "storage-b", "floci-rds-volume-b",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        allowCreate.countDown();

        RdsContainerHandle handle = first.get(5, TimeUnit.SECONDS);
        verify(lifecycleManager, times(1)).create(any());
        manager.stop(handle);
    }

    @Test
    void stopAllContinuesAfterIndividualCleanupFailure() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db2", 3307))));
        doAnswer(invocation -> {
            if ("container-a".equals(invocation.getArgument(0))) {
                throw new IllegalStateException("Docker cleanup failed");
            }
            return null;
        }).when(lifecycleManager).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeA = "arn:aws:rds:us-east-1:111111111111:db:a";
        String runtimeB = "arn:aws:rds:us-east-1:111111111111:db:b";
        manager.start(runtimeA, "a", "storage-a", "floci-rds-volume-a",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.start(runtimeB, "b", "storage-b", "floci-rds-volume-b",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertDoesNotThrow(manager::stopAll);

        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-a"), any(), anyInt(), eq(true));
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-b"), any(), anyInt(), eq(true));
        assertEquals("container-a", manager.getActiveHandle(runtimeA).getContainerId());
        assertNull(manager.getActiveHandle(runtimeB));
    }

    @Test
    void purgingAnAccountStopsOnlyItsContainers() {
        EmulatorConfig config = config(tempDir.resolve("purge-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo("container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db2", 3307))));
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String closed = "arn:aws:rds:us-east-1:111111111111:db:a";
        String open = "arn:aws:rds:us-east-1:222222222222:db:b";
        manager.start(closed, "a", null, DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.start(open, "b", null, DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        manager.purgeAccount("111111111111");

        verify(lifecycleManager).stopAndRemoveStrict(eq("container-a"), any(), anyInt(), eq(true));
        verify(lifecycleManager, never()).stopAndRemoveStrict(eq("container-b"), any(), anyInt(), eq(true));
        assertNull(manager.getActiveHandle(closed));
        assertEquals("container-b", manager.getActiveHandle(open).getContainerId());
    }

    @Test
    void failedStopRetainsOwnershipAndActiveHandle() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String volume = "floci-rds-legacy-volume";
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";
        RdsContainerHandle handle = manager.start(
                runtimeId, "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        doThrow(new IllegalStateException("Docker stop failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));

        assertThrows(IllegalStateException.class, () -> manager.stop(handle));
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).create(any());

        manager.stopByRuntimeId(runtimeId);
        RdsContainerHandle retried = manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        assertEquals("container-a", retried.getContainerId());
        verify(lifecycleManager, times(2)).create(any());
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(any(), any(), anyInt(), eq(true));
    }

    @Test
    void persistedStorageIdentityRejectsPathTraversal() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        assertThrows(IllegalArgumentException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:db:db1", "db1", "../escape",
                "floci-rds-safe", DatabaseEngine.MYSQL, "mysql:8.0",
                "root", "password", "db"));
        verify(lifecycleManager, never()).removeIfExistsStrict(any());
        verify(lifecycleManager, never()).removeIfFlociCreatedExistsStrict(any(), anyBoolean(), any());
    }

    @Test
    void childContainerNameUsesVolumeIdWhenAvailable() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "volume-a", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-rds-volume-a"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-rds-volume-a");
        verify(lifecycleManager).create(spec.capture());
        assertEquals("floci-aws-rds-volume-a", spec.getValue().name());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredLimitsAreCarriedAndUnsetOnesKeepTheDaemonDefault(boolean bounded) {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        when(config.services().rds().containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(config.services().rds().containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop once the spec is built"));
        RdsContainerManager manager = specManager(config, lifecycleManager, mock(ContainerDetector.class));

        assertThrows(IllegalStateException.class, () -> manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        if (bounded) {
            assertEquals(384L * 1024 * 1024, spec.getValue().memoryBytes());
            assertEquals(256L * 1_000_000_000L / 1024L, spec.getValue().nanoCpus());
        } else {
            assertNull(spec.getValue().memoryBytes());
            assertNull(spec.getValue().nanoCpus());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aNonPositiveLimitFailsBeforeAnythingIsRemovedOrCreated(int limit) {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        when(config.services().rds().containerMemoryMb()).thenReturn(Optional.empty());
        when(config.services().rds().containerCpuUnits()).thenReturn(Optional.of(limit));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = specManager(config, lifecycleManager, mock(ContainerDetector.class));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> manager.start(
                null, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("floci.services.rds.container-cpu-units must be positive", failure.getMessage());
        verify(lifecycleManager, never()).removeIfFlociCreatedExistsStrict(any(), anyBoolean(), any());
        verify(lifecycleManager, never()).ensureOwnedVolume(any(), any());
        verify(lifecycleManager, never()).create(any());
        // Nothing of the runtime is kept: once the key is fixed, the same runtime starts.
        when(config.services().rds().containerCpuUnits()).thenReturn(Optional.empty());
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        assertEquals("container-id", manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db").getContainerId());
    }

    /** Only Floci's own proxy and exporter dial the database, so its port never leaves the host's loopback address. */
    @Test
    void theEnginePortIsPublishedOnLoopbackOnly() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop once the spec is built"));
        RdsContainerManager manager = specManager(config, lifecycleManager, mock(ContainerDetector.class));

        assertThrows(IllegalStateException.class, () -> manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.POSTGRES, "postgres:16-alpine", "admin", "password", "db"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(List.of(5432), spec.getValue().loopbackPortBindings());
        assertEquals(Map.of(5432, 0), spec.getValue().portBindings());
    }

    @Test
    void inDockerTheEnginePortIsOnlyExposedToTheNetwork() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop once the spec is built"));
        RdsContainerManager manager = specManager(config, lifecycleManager, containerDetector);

        assertThrows(IllegalStateException.class, () -> manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertTrue(spec.getValue().portBindings().isEmpty());
        assertTrue(spec.getValue().loopbackPortBindings().isEmpty());
        assertEquals(List.of(3306), spec.getValue().exposedPorts());
    }

    @Test
    void aDataVolumeFlociDidNotCreateIsNeverMountedAndTheStartFails() {
        // A relative host-persistent-path selects named-volume storage.
        EmulatorConfig config = config(Path.of("data"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("Volume floci-rds-db1 is held by a volume Floci did not create"))
                .when(lifecycleManager).ensureOwnedVolume(eq("floci-rds-db1"), any());
        RdsContainerManager manager = specManager(config, lifecycleManager, mock(ContainerDetector.class));

        assertThrows(IllegalStateException.class, () -> manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).ensureVolume(anyString());
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(anyString());
        // The refusal keeps nothing of the runtime: once the volume is sorted out, the same runtime starts.
        doNothing().when(lifecycleManager).ensureOwnedVolume(eq("floci-rds-db1"), any());
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        assertEquals("container-id", manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db").getContainerId());
    }

    private static RdsContainerManager specManager(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                                                   ContainerDetector containerDetector) {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));
    }

    @Test
    void aLegacyVolumeIsMountedAsIsWhileItsContainerTakesTheCurrentName() {
        // The central asymmetry of the prefix migration. The volume holds the data, so it keeps
        // whatever name it was persisted under; the container is disposable, so it is always
        // normalised. Mounting the current name here would start an empty database.
        EmulatorConfig config = config(Path.of("data"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals("floci-aws-rds-db1", spec.getValue().name(),
                "the container is renamed to the current prefix");
        verify(lifecycleManager).ensureOwnedVolume(eq("floci-rds-db1"), any());
        verify(lifecycleManager, Mockito.never()).ensureOwnedVolume(eq("floci-aws-rds-db1"), any());
        verify(lifecycleManager, never()).ensureVolume(anyString());
        // A pre-migration container under the old name holds the volume's engine lock, so it is
        // cleared too before the new one starts, each only when Floci created it.
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-rds-db1"), eq(true), any());
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-rds-db1"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void childContainerNameFallsBackToInstanceIdWithoutVolumeId() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        RdsContainerHandle handle = manager.start(
                null, "db1", null, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-rds-db1"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-rds-db1");
        verify(lifecycleManager).create(spec.capture());
        assertEquals("floci-aws-rds-db1", spec.getValue().name());
        assertEquals("db1", handle.getRuntimeId());
        manager.stop(handle);
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-id"),
                ArgumentMatchers.isNull(), anyInt(), eq(true));
    }

    @Test
    void restoreScriptConnectsToPostgresDatabase() {
        String script = RdsContainerManager.postgresRestoreScript();

        assertTrue(script.contains("-d postgres"), "Script must connect to postgres, not template1");
        assertTrue(script.contains("-f /tmp/dump.sql"), "Script must replay the dump file");
    }

    @Test
    void restoreScriptDropsNonSystemDatabasesAndRoles() {
        String script = RdsContainerManager.postgresRestoreScript();

        assertTrue(script.contains("WITH (FORCE)"),
                "Restore must terminate sessions such as pg_cron connected to the target database");
        assertTrue(script.contains("datname NOT IN ('postgres', 'template0', 'template1')"),
                "Script must preserve the postgres database and the system templates");
        assertTrue(script.contains("IS_TEMPLATE false"),
                "Script must drop template databases an image created, which the dump creates again");
        assertTrue(script.contains("rolname <> current_user"),
                "Script must not drop the current user");
        assertTrue(script.contains("rolname NOT LIKE 'pg_%'"),
                "Script must not drop system roles");
    }

    /** PostgreSQL 11 and 12 have no {@code FORCE}, so there the database is closed and its sessions end first. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            120022 | ALTER DATABASE "app" ALLOW_CONNECTIONS false,SELECT pg_terminate_backend(,DROP DATABASE IF EXISTS "app"
            130000 | DROP DATABASE IF EXISTS "app" WITH (FORCE)
            """)
    void restoreScriptDropsADatabaseInUse(String version, String statements) throws Exception {
        Files.writeString(tempDir.resolve("dump.sql"), "SELECT 1;\n");
        writeStubPsql("""
                case "$*" in
                  *"SHOW server_version_num"*) echo %s ;;
                  *"SELECT datname FROM pg_database"*) echo app ;;
                esac
                while [ $# -gt 0 ]; do
                  [ "$1" = -o ] && : > "$2"
                  [ "$1" = -c ] && printf '%%s\\0' "$2" >> "$CAPTURE/statements"
                  shift
                done
                """.formatted(version));

        runStubbedScript(RdsContainerManager.postgresRestoreScript());

        List<String> run = List.of(Files.readString(tempDir.resolve("statements")).split("\0"));
        int first = run.indexOf("ALTER DATABASE \"app\" IS_TEMPLATE false") + 1;
        String[] expected = statements.split(",");
        for (int i = 0; i < expected.length; i++) {
            assertTrue(run.get(first + i).startsWith(expected[i]), run.get(first + i));
        }
    }

    @Test
    void restoreScriptInterpolatesUser() {
        String script = RdsContainerManager.postgresRestoreScript();

        assertTrue(script.contains("USER=\"$1\""),
                "Script must assign the first argument to the USER variable");
    }

    @Test
    void autoPausedContainerResumesForItsNextClientAndIsThawedBeforeItStops() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("auto-pause-root"));
        when(config.services().rds().auroraAutoPauseEnabled()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "cluster-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class);
        PauseContainerCmd pause = mock(PauseContainerCmd.class);
        UnpauseContainerCmd unpause = mock(UnpauseContainerCmd.class);
        when(dockerClient.pauseContainerCmd("cluster-container")).thenReturn(pause);
        when(dockerClient.unpauseContainerCmd("cluster-container")).thenReturn(unpause);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:cluster:paused";
        RdsContainerHandle handle = manager.start(runtimeId, "paused", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.configureAutoPause(runtimeId, 300, alwaysMayPause());

        try (RdsBackendGate.Lease client = manager.enterRuntime(runtimeId)) {
            assertFalse(manager.pauseIfIdle(runtimeId), "a client is connected");
        }
        assertTrue(manager.pauseIfIdle(runtimeId));
        verify(pause).exec();

        assertThrows(RdsBackendGate.ResumingException.class,
                () -> manager.enterRuntime(runtimeId, false));
        manager.enterRuntime(runtimeId).close();
        verify(unpause).exec();

        assertTrue(manager.pauseIfIdle(runtimeId));
        manager.stop(handle);
        InOrder order = inOrder(unpause, lifecycleManager);
        order.verify(unpause, times(2)).exec();
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("cluster-container"), any(), anyInt(), eq(true));
        assertSame(RdsBackendGate.Lease.NONE, manager.enterRuntime(runtimeId));
    }

    @Test
    void resetThawsAPausedContainerAndEndsItsAutoPause() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("auto-pause-root"));
        when(config.services().rds().auroraAutoPauseEnabled()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "cluster-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class);
        UnpauseContainerCmd unpause = mock(UnpauseContainerCmd.class);
        when(dockerClient.pauseContainerCmd("cluster-container")).thenReturn(mock(PauseContainerCmd.class));
        when(dockerClient.unpauseContainerCmd("cluster-container")).thenReturn(unpause);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:cluster:paused";
        manager.start(runtimeId, "paused", null, DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.configureAutoPause(runtimeId, 300, alwaysMayPause());
        assertTrue(manager.pauseIfIdle(runtimeId));

        manager.clear();

        verify(unpause).exec();
        assertSame(RdsBackendGate.Lease.NONE, manager.enterRuntime(runtimeId));
        assertFalse(manager.pauseIfIdle(runtimeId));
    }

    @Test
    void containerStartedOnAnAddressTakesItOverFromOneDockerRemoved() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("auto-pause-root"));
        when(config.services().rds().auroraAutoPauseEnabled()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ContainerLifecycleManager.EndpointInfo address = new ContainerLifecycleManager.EndpointInfo("db1", 3306);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("removed-container", Map.of(3306, address)),
                new ContainerLifecycleManager.ContainerInfo("new-container", Map.of(3306, address)));
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.pauseContainerCmd(any())).thenReturn(mock(PauseContainerCmd.class));
        when(dockerClient.unpauseContainerCmd(any())).thenReturn(mock(UnpauseContainerCmd.class));
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String removedRuntime = "arn:aws:rds:us-east-1:000000000000:cluster:removed";
        manager.start(removedRuntime, "removed", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.configureAutoPause(removedRuntime, 300, alwaysMayPause());
        assertTrue(manager.pauseIfIdle(removedRuntime));

        String newRuntime = "arn:aws:rds:us-east-1:000000000000:cluster:new";
        manager.start(newRuntime, "new", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.enterRuntime(newRuntime).close();

        verify(dockerClient, never()).unpauseContainerCmd("new-container");
        assertSame(RdsBackendGate.Lease.NONE, manager.enterRuntime(removedRuntime));
        assertFalse(manager.pauseIfIdle(removedRuntime), "the removed container's auto-pause is gone");
    }

    @Test
    void rejectsMissingRuntimeIdentityAtTheGate() {
        RdsContainerManager manager = autoPauseManager(
                config(tempDir.resolve("missing-runtime-root")), mock(ContainerLifecycleManager.class));

        for (String runtimeId : new String[] {null, "", " "}) {
            assertThrows(IllegalArgumentException.class, () -> manager.enterRuntime(runtimeId));
        }
    }

    private RdsContainerManager autoPauseManager(EmulatorConfig config, ContainerLifecycleManager lifecycleManager) {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
    }

    private static AutoPauseListener alwaysMayPause() {
        return new AutoPauseListener() {
            @Override
            public boolean mayPause() {
                return true;
            }

            @Override
            public void onAutoPause(Event event, Instant at) {
            }
        };
    }

    private static EmulatorConfig config(Path hostRoot) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.RdsServiceConfig rds = mock(EmulatorConfig.RdsServiceConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(services);
        when(services.rds()).thenReturn(rds);
        when(docker.network()).thenReturn(Optional.empty());
        when(rds.dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker()).thenReturn(docker);
        when(docker.resourceNamespace()).thenReturn(Optional.empty());
        when(docker.logMaxSize()).thenReturn("10m");
        when(docker.logMaxFile()).thenReturn("3");
        when(config.storage()).thenReturn(storage);
        when(storage.hostPersistentPath()).thenReturn(hostRoot.toString());
        when(storage.mode()).thenReturn("persistent");
        return config;
    }

    /**
     * A Docker client on which {@code runningContainerId} runs and every exec succeeds, so a
     * server started with a parameter group is seen listening at once.
     */
    private static DockerClient databaseDockerClient(String runningContainerId) {
        DockerClient dockerClient = mock(DockerClient.class);
        stubContainerState(dockerClient, runningContainerId, true);
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("probe");
        when(createCmd.exec()).thenReturn(created);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(createCmd);
        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execStartCmd(anyString())).thenReturn(startCmd);
        stubExitCodes(dockerClient, 0L);
        return dockerClient;
    }

    private static void stubExitCodes(DockerClient dockerClient, Long first, Long... later) {
        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspected = mock(InspectExecResponse.class);
        when(inspected.getExitCodeLong()).thenReturn(first, later);
        when(inspectExec.exec()).thenReturn(inspected);
        when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);
    }

    /** A manager whose backend, {@code container-id}, listens on {@code port} and runs on {@code dockerClient}. */
    private RdsContainerManager managerOn(DockerClient dockerClient, int port) {
        return managerOn(dockerClient, port, mock(ContainerLifecycleManager.class));
    }

    private RdsContainerManager managerOn(DockerClient dockerClient, int port,
                                          ContainerLifecycleManager lifecycleManager) {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(port, new ContainerLifecycleManager.EndpointInfo("db1", port))));
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        lenient().when(lifecycleManager.isDockerReachable()).thenReturn(true);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));
    }

    /**
     * A Docker client on which every exec prints {@code stdout} and succeeds and every copy into a container is
     * read in full, which leaves each exec it creates on {@code execs}.
     */
    private static DockerClient recordingDockerClient(ExecCreateCmd execs, String stdout) {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("exec");
        when(execs.exec()).thenReturn(created);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(execs);
        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            if (!stdout.isEmpty()) {
                callback.onNext(new Frame(StreamType.STDOUT, stdout.getBytes(StandardCharsets.UTF_8)));
            }
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execStartCmd(anyString())).thenReturn(startCmd);
        stubExitCodes(dockerClient, 0L);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        List<InputStream> archives = new ArrayList<>();
        when(copyCmd.withTarInputStream(any())).thenAnswer(invocation -> {
            archives.add(invocation.getArgument(0));
            return copyCmd;
        });
        when(copyCmd.exec()).thenAnswer(invocation -> {
            archives.getLast().transferTo(OutputStream.nullOutputStream());
            return null;
        });
        when(dockerClient.copyArchiveToContainerCmd(any())).thenReturn(copyCmd);
        return dockerClient;
    }

    /** No exec created on {@code execs} names any of {@code secrets} on its command line. */
    private static void assertNoCommandLineNames(ExecCreateCmd execs, String... secrets) {
        List<String> commandLines = execCommandLines(execs);
        assertFalse(commandLines.isEmpty(), "no exec was created");
        for (String secret : secrets) {
            assertNotNull(secret);
            for (String commandLine : commandLines) {
                assertFalse(commandLine.contains(secret), commandLine);
            }
        }
    }

    /** As {@link #assertNoCommandLineNames}, each of {@code secrets} reaching an exec through its environment. */
    private static void assertOnlyInTheEnvironment(ExecCreateCmd execs, String... secrets) {
        assertNoCommandLineNames(execs, secrets);
        List<String> environments = execEnvironments(execs);
        for (String secret : secrets) {
            assertTrue(environments.stream().anyMatch(environment -> environment.contains(secret)),
                    secret + " reached no exec");
        }
    }

    private static List<String> execCommandLines(ExecCreateCmd execs) {
        return Mockito.mockingDetails(execs).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("withCmd"))
                .map(invocation -> String.join(" ", (String[]) invocation.getRawArguments()[0]))
                .toList();
    }

    private static List<String> execEnvironments(ExecCreateCmd execs) {
        return Mockito.mockingDetails(execs).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("withEnv"))
                .map(invocation -> String.join("\n", invocation.<List<String>>getArgument(0)))
                .toList();
    }

    /** The client {@code command} pipes its input into, once it is checked to run through {@link ExecInput}. */
    private static List<String> client(RdsContainerManager.ExecCommand command) {
        List<String> cmd = List.of(command.cmd());
        assertEquals(List.of(ExecInput.command()), cmd.subList(0, 4));
        return cmd.subList(4, cmd.size());
    }

    /** {@code containerId} has stopped after writing {@code log}. */
    private static void stubStoppedServer(DockerClient dockerClient, String containerId, String log) {
        stubContainerState(dockerClient, containerId, false);
        LogContainerCmd logCmd = mock(LogContainerCmd.class, RETURNS_SELF);
        when(dockerClient.logContainerCmd(containerId)).thenReturn(logCmd);
        when(logCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onNext(new Frame(StreamType.STDERR, log.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
    }

    private static void stubContainerState(DockerClient dockerClient, String containerId, boolean running) {
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(state.getRunning()).thenReturn(running);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        when(response.getState()).thenReturn(state);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(inspectCmd.exec()).thenReturn(response);
        when(dockerClient.inspectContainerCmd(containerId)).thenReturn(inspectCmd);
    }

    private static void stubStarts(
            ContainerLifecycleManager lifecycleManager,
            ContainerLifecycleManager.ContainerInfo... infos) {
        int[] next = {0};
        when(lifecycleManager.create(any())).thenAnswer(invocation ->
                infos[Math.min(next[0]++, infos.length - 1)].containerId());
        when(lifecycleManager.startCreated(any(), any())).thenAnswer(invocation -> {
            String containerId = invocation.getArgument(0);
            for (ContainerLifecycleManager.ContainerInfo info : infos) {
                if (info.containerId().equals(containerId)) {
                    return info;
                }
            }
            return infos[infos.length - 1];
        });
    }
}
