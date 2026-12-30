package io.floci.aws.services.redshift.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.testing.DockerArchiveUploadFixture;
import io.floci.core.docker.ContainerDetector;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftArchiveRetryTest {
    private static final String ACCOUNT = "111111111111";
    private static final String CONTAINER = "redshift-id";

    @TempDir
    Path temporary;

    private DockerClient docker;
    private RedshiftContainerManager manager;

    @BeforeEach
    void setUp() {
        docker = mock(DockerClient.class);
        ContainerBuilder builder = mock(ContainerBuilder.class);
        when(builder.newContainer(anyString())).thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(lifecycle.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo(CONTAINER, Map.of(5432, new EndpointInfo("localhost", 5432))));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().redshift().imageVersion()).thenReturn("postgres:16-alpine");
        when(config.services().redshift().dockerNetwork()).thenReturn(Optional.empty());
        when(config.defaultRegion()).thenReturn("us-east-1");
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        when(docker.copyArchiveToContainerCmd(CONTAINER)).thenReturn(mock(CopyArchiveToContainerCmd.class, RETURNS_SELF));
        manager = new RedshiftContainerManager(builder, lifecycle, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), mock(RedshiftDbIdentityProvisioner.class), config, 0);
        manager.start(ACCOUNT, "cluster", "admin", "Secret123");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 73, 8192})
    void startupRetriesConsumedCatalogUploadBeforeRunningSql(int consumedBytes) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, CONTAINER);
        uploads.failures = 1;
        uploads.consumedBytes = consumedBytes;
        uploads.failure = transientFailure();

        manager.start(ACCOUNT, "retrying-cluster", "admin", "Secret123");

        assertEquals(2, uploads.commands.size());
        assertEquals(1, uploads.completed.size());
        assertNotSame(uploads.streams.get(0), uploads.streams.get(1));
        verify(uploads.commands.get(1)).withRemotePath("/tmp");
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(uploads.completed.getFirst()));
             InputStream source = getClass().getResourceAsStream("/redshift/bootstrap-catalog.sql")) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertEquals("bootstrap-catalog.sql", entry.getName());
            assertEquals(0644, entry.getMode());
            assertArrayEquals(source.readAllBytes(), tar.readAllBytes());
            assertNull(tar.getNextEntry());
        }
        assertEquals(List.of(
                List.of("psql", "-h", "127.0.0.1", "-v", "ON_ERROR_STOP=1", "-U", "admin", "-d", "dev", "-c", "SELECT 1"),
                catalogCommand("template1"), catalogCommand("dev")), commands);
        InOrder order = inOrder(uploads.commands.get(1), docker);
        order.verify(uploads.commands.get(1)).exec();
        order.verify(docker, times(2)).execCreateCmd(CONTAINER);
    }

    @Test
    void exhaustedCatalogUploadStaysOptionalAndDoesNotRunSql() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, CONTAINER);
        uploads.failures = 6;
        uploads.consumedBytes = 73;
        uploads.failure = transientFailure();

        assertDoesNotThrow(() -> manager.bootstrapCatalog(CONTAINER, "admin", "dev"));

        assertEquals(6, uploads.commands.size());
        assertTrue(uploads.completed.isEmpty());
        assertTrue(commands.isEmpty());
    }

    @Test
    void catalogDaemonRejectionIsNotRetried() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, CONTAINER);
        uploads.failures = 6;
        uploads.failure = new NotFoundException("container missing");

        assertDoesNotThrow(() -> manager.bootstrapCatalog(CONTAINER, "admin", "dev"));

        assertEquals(1, uploads.commands.size());
        assertTrue(commands.isEmpty());
    }

    /** A cluster's snapshot goes into a new cluster, a workgroup's into a backend that is in use. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void snapshotUploadRetriesAFreshStreamBeforeOneRestore(boolean inUse) throws Exception {
        Path dump = Files.writeString(temporary.resolve("snapshot.sql"), "SELECT 42;\n");
        List<List<String>> environments = new ArrayList<>();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, List.of(0L), "", "",
                environments);
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, CONTAINER);
        uploads.failures = 1;
        uploads.consumedBytes = 73;
        uploads.failure = transientFailure();

        Runnable restore = restore(dump, inUse);
        assertEquals(inUse ? 1 : 0, commands.size(), "whom a backend in use has is asked before anything is lost");
        restore.run();

        assertEquals(2, uploads.commands.size());
        assertNotSame(uploads.streams.get(0), uploads.streams.get(1));
        verify(uploads.commands.get(1)).withRemotePath("/tmp");
        String script;
        try (TarArchiveInputStream tar = new TarArchiveInputStream(
                new ByteArrayInputStream(uploads.completed.getFirst()))) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertEquals("restore.sql", entry.getName());
            assertEquals(0600, entry.getMode());
            script = new String(tar.readAllBytes(), StandardCharsets.UTF_8);
            assertNull(tar.getNextEntry());
        }
        assertTrue(script.contains("SELECT 42;"), script);
        // The dump of an earlier version may give everybody what holds password hashes.
        assertTrue(script.contains(RedshiftContainerManager.CATALOG_PRIVILEGES_SQL), script);
        assertEquals(List.of(List.of("sh", "-c", "timeout -s KILL 600 psql -X -q -U \"$1\" -d \"$2\" "
                + "-v ON_ERROR_STOP=1 -f \"$3\"; status=$?; rm -f \"$3\"; exit $status",
                "sh", "admin", "analytics", "/tmp/restore.sql")), commands.subList(inUse ? 1 : 0, commands.size()));
        assertEquals(List.of("PGOPTIONS=" + PostgresSuperuserSession.OPTIONS_BUT_SEARCH_PATH),
                environments.getLast());
        InOrder order = inOrder(uploads.commands.get(1), docker);
        order.verify(uploads.commands.get(1)).exec();
        order.verify(docker).execCreateCmd(CONTAINER);
    }

    private Runnable restore(Path dump, boolean inUse) {
        if (!inUse) {
            return () -> manager.restoreSnapshot(ACCOUNT, "cluster", "admin", "analytics", dump);
        }
        RedshiftContainerManager.Contents contents = manager.readContents(ACCOUNT, "cluster", "admin", "analytics",
                dump, "admin");
        return () -> manager.replaceData(ACCOUNT, "cluster", "admin", "analytics", contents);
    }

    /** What belongs to a superuser runs with all rights. */
    @Test
    void aUserOfTheDumpWithTheNameOfASuperuserOfTheBackendGetsAnotherName() throws Exception {
        Path dump = Files.writeString(temporary.resolve("snapshot.sql"), """
                ALTER TABLE public.a OWNER TO "caf\u00e9";
                ALTER TABLE public.b OWNER TO bob;
                """);
        String root = HexFormat.of().formatHex("caf\u00e9".getBytes(StandardCharsets.UTF_8));
        String bob = HexFormat.of().formatHex("bob".getBytes(StandardCharsets.UTF_8));
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, root + "|t\n" + bob + "|f\n", "");

        String script = new String(manager.readContents(ACCOUNT, "cluster", "admin", "analytics", dump, "admin")
                .script(), StandardCharsets.UTF_8);

        assertTrue(script.contains("ALTER TABLE public.a OWNER TO \"caf\u00e9_of_dump\";"), script);
        assertTrue(script.contains("ALTER TABLE public.b OWNER TO bob;"), script);
    }

    @Test
    void aBackendWhoseUsersCannotBeReadGetsNothing() throws Exception {
        Path dump = Files.writeString(temporary.resolve("snapshot.sql"), "SELECT 42;\n");
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 1, "", "no connection");

        AwsException error = assertThrows(AwsException.class,
                () -> manager.readContents(ACCOUNT, "cluster", "admin", "analytics", dump, "admin"));

        assertEquals("InternalFailure", error.getErrorCode());
        assertTrue(error.getMessage().endsWith("no connection"), error.getMessage());
    }

    /** Their way back takes these roles away again, so a warning in between must not be taken for one. */
    @Test
    void theRolesThatCameAreKnownByTheirOids() throws Exception {
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "16400\n16401\n", "WARNING:  17000\n");

        assertEquals(List.of(16400L, 16401L), manager.replaceData(ACCOUNT, "cluster", "admin", "analytics",
                new RedshiftContainerManager.Contents(new byte[] {1})));
    }

    @Test
    void exhaustedSnapshotUploadKeepsInternalFailureAndDoesNotRunSql() throws Exception {
        snapshotUploadFailure(transientFailure(), 6);
    }

    @Test
    void snapshotDaemonRejectionIsNotRetried() throws Exception {
        snapshotUploadFailure(new NotFoundException("container missing"), 1);
    }

    @Test
    void localHostArchiveFailureIsNotRetried() throws Exception {
        Path script = Files.writeString(temporary.resolve("table.sql"), "SELECT 42;");
        uploadFailure(new DockerClientException("Unable to perform tar on host resource table.sql",
                new IOException("source unreadable")), 1,
                () -> manager.runTableRestoreScript(ACCOUNT, "cluster", "admin", "dev", script));
    }

    @Test
    void aTableRestoreRunsNoTrigger() throws Exception {
        Path script = Files.writeString(temporary.resolve("table.sql"), "SELECT 42;");
        List<List<String>> environments = new ArrayList<>();
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, List.of(0L), "", "", environments);

        manager.runTableRestoreScript(ACCOUNT, "cluster", "admin", "dev", script);

        assertEquals(List.of(List.of(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS)), environments);
    }

    @Test
    void failedSnapshotSqlIsNotRetried() throws Exception {
        Path dump = Files.writeString(temporary.resolve("snapshot.sql"), "invalid SQL;");
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 1, "", "invalid SQL");
        CopyArchiveToContainerCmd upload = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(docker.copyArchiveToContainerCmd(CONTAINER)).thenReturn(upload);

        AwsException error = assertThrows(AwsException.class,
                () -> manager.restoreSnapshot(ACCOUNT, "cluster", "admin", "dev", dump));

        assertEquals("InternalFailure", error.getErrorCode());
        verify(upload).exec();
        assertEquals(1, commands.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void transientSnapshotSqlFailureDoesNotRepeatUploadOrSql(boolean inUse) throws Exception {
        Path dump = Files.writeString(temporary.resolve("snapshot.sql"), "SELECT 42;");
        Runnable restore = restore(dump, inUse);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        CopyArchiveToContainerCmd upload = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(docker.copyArchiveToContainerCmd(CONTAINER)).thenReturn(upload);
        when(docker.execStartCmd(anyString())).thenThrow(transientFailure());

        AwsException error = assertThrows(AwsException.class, restore::run);

        assertEquals("InternalFailure", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        verify(upload).exec();
        assertEquals(1, commands.size());
    }

    @Test
    void transientCatalogSqlFailureStaysOptionalWithoutRepeatingUploadOrSql() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, CONTAINER);
        when(docker.execStartCmd(anyString())).thenThrow(transientFailure());

        assertDoesNotThrow(() -> manager.bootstrapCatalog(CONTAINER, "admin", "dev"));

        assertEquals(1, uploads.commands.size());
        assertEquals(1, uploads.completed.size());
        assertEquals(List.of(catalogCommand("template1")), commands);
    }

    @Test
    void absentSnapshotDoesNotUploadOrRunSql() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, CONTAINER);

        manager.restoreSnapshot(ACCOUNT, "cluster", "admin", "dev", null);
        manager.restoreSnapshot(ACCOUNT, "cluster", "admin", "dev", temporary.resolve("missing.sql"));

        assertTrue(uploads.commands.isEmpty());
        assertTrue(commands.isEmpty());
    }

    private void snapshotUploadFailure(RuntimeException failure, int expectedAttempts) throws Exception {
        Path dump = Files.writeString(temporary.resolve("snapshot.sql"), "SELECT 42;");
        uploadFailure(failure, expectedAttempts,
                () -> manager.restoreSnapshot(ACCOUNT, "cluster", "admin", "dev", dump));
    }

    private void uploadFailure(RuntimeException failure, int expectedAttempts, Executable restore) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        CopyArchiveToContainerCmd upload = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(docker.copyArchiveToContainerCmd(CONTAINER)).thenReturn(upload);
        doThrow(failure).when(upload).exec();

        AwsException error = assertThrows(AwsException.class, restore);

        assertEquals("InternalFailure", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        verify(upload, times(expectedAttempts)).exec();
        assertTrue(commands.isEmpty());
    }

    private static RuntimeException transientFailure() {
        return new RuntimeException(new IOException("Connection reset"));
    }

    private static List<String> catalogCommand(String database) {
        return List.of("psql", "-h", "127.0.0.1", "-v", "ON_ERROR_STOP=1", "-U", "admin",
                "-d", database, "-f", "/tmp/bootstrap-catalog.sql");
    }
}
