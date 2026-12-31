package io.floci.aws.services.redshiftserverless;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The database belongs to the namespace: it outlives the workgroup, whose container it is in, and goes with it. */
class RedshiftServerlessNamespaceDataTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final String NAMESPACE = "data-ns";
    private static final String WORKGROUP = "data-wg";
    private static final String TABLE = "CREATE TABLE people (id int);";

    private final Containers containers = new Containers();
    private final AccountAwareStorageBackend<Namespace> namespaces = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final AccountAwareStorageBackend<Workgroup> workgroups = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final AccountAwareStorageBackend<RedshiftServerlessSnapshot> snapshots =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
    private boolean inMemory;
    private RedshiftServerlessService service;

    @TempDir
    private Path persistent;

    /** Docker's containers of the workgroups, each with the text that is its database. */
    private static final class Containers implements Answer<Object> {
        private final Map<String, String> databases = new HashMap<>();
        /** Those that this run of Floci has started or taken over. */
        private final Set<String> held = new HashSet<>();
        /** The superusers of the containers that got a dump. */
        private final List<String> restoredAs = new ArrayList<>();
        private RuntimeException dumpFailure;
        private RuntimeException restoreFailure;

        private static String id(String workgroup) {
            return ACCOUNT + "/" + RedshiftServerlessRuntime.backendId(REGION, workgroup);
        }

        @Override
        public Object answer(InvocationOnMock call) throws Throwable {
            String id = call.getArguments().length < 2 ? null : call.getArgument(0) + "/" + call.getArgument(1);
            switch (call.getMethod().getName()) {
                case "start" -> {
                    databases.put(id, "");
                    held.add(id);
                    return new RedshiftContainerHandle("container", id, "127.0.0.1", 5432);
                }
                case "adoptOrStart" -> {
                    databases.putIfAbsent(id, "");
                    held.add(id);
                    return new RedshiftContainerHandle("container", id, "127.0.0.1", 5432);
                }
                case "getContainer" -> {
                    return held.contains(id)
                            ? Optional.of(new RedshiftContainerHandle("container", id, "127.0.0.1", 5432))
                            : Optional.empty();
                }
                case "hasContainer" -> {
                    return databases.containsKey(id);
                }
                case "takeSnapshot" -> {
                    if (dumpFailure != null) {
                        throw dumpFailure;
                    }
                    Path file = call.getArgument(4);
                    Files.deleteIfExists(file);
                    Files.createFile(file, PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
                    Files.writeString(file, databases.get(id));
                }
                case "restoreSnapshot" -> {
                    if (restoreFailure != null) {
                        throw restoreFailure;
                    }
                    databases.put(id, databases.get(id) + Files.readString(call.getArgument(4)));
                    restoredAs.add(call.getArgument(2));
                }
                case "stop", "rollbackStartup" -> {
                    databases.remove(id);
                    held.remove(id);
                }
                default -> {
                    return Answers.RETURNS_DEFAULTS.answer(call);
                }
            }
            return null;
        }
    }

    @BeforeEach
    void setUp() {
        service = start();
    }

    /** One run of Floci on the same records and files. */
    private RedshiftServerlessService start() {
        containers.held.clear();
        return start(mock(RedshiftContainerManager.class, containers));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private RedshiftServerlessService start(RedshiftContainerManager manager) {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(any(), eq("redshiftserverless-namespaces.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) namespaces);
        when(storage.create(any(), eq("redshiftserverless-workgroups.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) workgroups);
        when(storage.create(any(), eq("redshiftserverless-snapshots.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) snapshots);
        RedshiftServerlessEndpoints endpoints = mock(RedshiftServerlessEndpoints.class);
        when(endpoints.allocate()).thenReturn(new Endpoint("localhost", 7100));
        when(endpoints.restore(any())).thenAnswer(call -> call.getArgument(0));
        when(config.storage().persistentPath()).thenReturn(persistent.toString());
        RedshiftServerlessService started = new RedshiftServerlessService(storage,
                new RegionResolver(REGION, ACCOUNT), endpoints,
                new RedshiftServerlessRuntime(manager, mock(RedshiftProxyManager.class),
                        new RedshiftCredentialBroker()), config, null, inMemory);
        started.registerWorkgroupVpcs();
        return started;
    }

    @Test
    void aNewWorkgroupOfTheNamespaceHasWhatTheDeletedOneHad() throws IOException {
        namespaceWithATable();

        service.deleteWorkgroup(WORKGROUP, REGION);
        assertEquals(Map.of(), containers.databases);
        createWorkgroup("other-wg");

        assertEquals(TABLE, containers.databases.get(Containers.id("other-wg")));
        assertEquals(List.of(), files());
    }

    /** AWS wants the workgroup deleted first, so this is how a namespace gets a final snapshot. */
    @Test
    void theFinalSnapshotOfANamespaceHasTheDataOfItsLastWorkgroup() throws IOException {
        namespaceWithATable();

        service.deleteWorkgroup(WORKGROUP, REGION);
        service.deleteNamespace(NAMESPACE, REGION, null, "last-words", null);

        Path dump = Path.of(service.getSnapshot("last-words", REGION).getSqlDump());
        assertEquals(TABLE, Files.readString(dump));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dump)));
        assertEquals(List.of(dump), files());
        service.deleteSnapshot("last-words", REGION);
        assertEquals(List.of(), files());
    }

    @Test
    void aSnapshotOfANamespaceWithoutAWorkgroupLeavesTheNamespaceItsData() throws IOException {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);

        RedshiftServerlessSnapshot snapshot = service.createSnapshot("between", NAMESPACE, null, null, REGION);
        createWorkgroup(WORKGROUP);

        assertEquals(TABLE, Files.readString(Path.of(snapshot.getSqlDump())));
        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
    }

    @Test
    void theDataIsPrivateToItsOwnerAndGoesWithTheNamespace() throws IOException {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);
        assertEquals(1, files().size());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(files().getFirst())));

        service.deleteNamespace(NAMESPACE, REGION);
        assertEquals(List.of(), files());

        createNamespace("admin");
        createWorkgroup(WORKGROUP);
        assertEquals("", containers.databases.get(Containers.id(WORKGROUP)));
    }

    /** The new container has its superuser from the namespace, and the dump tells who the former one was. */
    @Test
    void theDataComesBackUnderAnAdminUserWhoWasRenamedMeanwhile() {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);

        service.updateNamespace(NAMESPACE, "chief", null, null, null, null, REGION);
        createWorkgroup(WORKGROUP);

        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
        assertEquals(List.of("chief"), containers.restoredAs);
    }

    @Test
    void aWorkgroupWhoseDataCannotBeSavedStaysAndTheReasonIsTold() {
        namespaceWithATable();
        containers.dumpFailure = new AwsException("InternalFailure", "the container is not running", 500);

        AwsRefusals.assertRefused("InternalServerException", 500, "Failed to save the data of namespace data-ns, so"
                        + " workgroup data-wg was not deleted: the container is not running",
                () -> service.deleteWorkgroup(WORKGROUP, REGION));

        assertEquals(WORKGROUP, service.getWorkgroup(WORKGROUP, REGION).getWorkgroupName());
        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
        containers.dumpFailure = null;
        service.deleteWorkgroup(WORKGROUP, REGION);
        assertTrue(service.findWorkgroup(WORKGROUP, REGION).isEmpty());
    }

    @Test
    void aContainerThatFlociCouldNotStartAgainKeepsItsWorkgroup() {
        namespaceWithATable();
        containers.held.clear();

        AwsRefusals.assertRefused("InternalServerException", 500, "Failed to save the data of namespace data-ns, so"
                        + " workgroup data-wg was not deleted: its container is not running. Restart Floci to start"
                        + " it, or remove the container to give up its data.",
                () -> service.deleteWorkgroup(WORKGROUP, REGION));

        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
        assertTrue(service.findWorkgroup(WORKGROUP, REGION).isPresent());
    }

    @Test
    void aWorkgroupWhoseContainerIsGoneCanBeDeleted() throws IOException {
        namespaceWithATable();
        containers.databases.clear();

        service.deleteWorkgroup(WORKGROUP, REGION);

        assertTrue(service.findWorkgroup(WORKGROUP, REGION).isEmpty());
        assertEquals(List.of(), files());
    }

    @Test
    void aDeleteThatStoppedHalfwayGoesOnWithTheDataItHasSaved() {
        namespaceWithATable();
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(workgroups).delete(any());
        assertThrows(IllegalStateException.class, () -> service.deleteWorkgroup(WORKGROUP, REGION));
        assertEquals(Map.of(), containers.databases);

        service.deleteWorkgroup(WORKGROUP, REGION);
        createWorkgroup(WORKGROUP);

        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
    }

    /** Else the next delete would save the empty database over the data. */
    @Test
    void aFlociThatStoppedDuringTheDeleteDoesNotStartTheWorkgroupEmpty() {
        namespaceWithATable();
        doThrow(new IllegalStateException("stopped here")).doCallRealMethod().when(workgroups).delete(any());
        assertThrows(IllegalStateException.class, () -> service.deleteWorkgroup(WORKGROUP, REGION));

        service = start();
        service.onStart(null);

        assertEquals(Map.of(), containers.databases);
        assertNull(service.getWorkgroup(WORKGROUP, REGION).getRuntimeHost());
        service.deleteWorkgroup(WORKGROUP, REGION);
        createWorkgroup(WORKGROUP);
        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
    }

    @Test
    void aContainerThatSurvivedAnInterruptedDeleteHasTheNewerData() throws IOException {
        namespaceWithATable();
        doThrow(new IllegalStateException("stopped here")).doCallRealMethod().when(workgroups).delete(any());
        assertThrows(IllegalStateException.class, () -> service.deleteWorkgroup(WORKGROUP, REGION));
        containers.databases.put(Containers.id(WORKGROUP), TABLE + " INSERT INTO people VALUES (1);");

        service = start();
        service.onStart(null);

        assertEquals("127.0.0.1", service.getWorkgroup(WORKGROUP, REGION).getRuntimeHost());
        assertEquals(TABLE + " INSERT INTO people VALUES (1);", containers.databases.get(Containers.id(WORKGROUP)));
        assertEquals(List.of(), files());
    }

    @Test
    void aCreateThatFailsLeavesTheNamespaceItsData() {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);

        containers.restoreFailure = new AwsException("InternalFailure", "no space left", 500);
        AwsRefusals.assertRefused("InternalServerException", 500,
                "Failed to put back the data of the namespace: no space left", () -> createWorkgroup(WORKGROUP));
        containers.restoreFailure = null;
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(workgroups).put(any(), any());
        assertThrows(IllegalStateException.class, () -> createWorkgroup(WORKGROUP));
        assertEquals(Map.of(), containers.databases);

        createWorkgroup(WORKGROUP);
        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
    }

    /** A stop of Floci during RestoreFromSnapshot left them in a file, and the container is gone since. */
    @Test
    void theContentsThatAnInterruptedRestoreTookAwayAreTheNamespacesData() throws IOException {
        namespaceWithATable();
        Path restores = Files.createDirectories(persistent.resolve("redshift-serverless-dumps").resolve(ACCOUNT)
                .resolve(REGION).resolve("restores")
                .resolve(service.getWorkgroup(WORKGROUP, REGION).getWorkgroupId()));
        Files.writeString(restores.resolve("former.sql"), TABLE);
        Files.writeString(restores.resolve("running"), "former.sql");
        containers.databases.clear();
        containers.held.clear();

        service.deleteWorkgroup(WORKGROUP, REGION);
        createWorkgroup(WORKGROUP);

        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
        assertEquals(List.of(), files());
    }

    /** Hybrid storage writes later, and a stop of Floci before that brings back a namespace without a workgroup. */
    @Test
    void theDataStaysUntilTheRecordsAreOnDisk() throws IOException {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);
        List<Path> kept = files();
        doThrow(new UncheckedIOException(new IOException("disk full"))).when(workgroups).flushOrThrow();
        doThrow(new UncheckedIOException(new IOException("disk full"))).when(namespaces).flushOrThrow();

        createWorkgroup(WORKGROUP);
        assertEquals(kept, files());
        service.deleteWorkgroup(WORKGROUP, REGION);
        service.deleteNamespace(NAMESPACE, REGION);
        assertEquals(kept, files());
    }

    @Test
    void aFinalSnapshotOfADeleteThatFailsTakesItsDumpAlong() throws IOException {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);
        List<Path> kept = files();
        doThrow(new IllegalStateException("disk full")).doCallRealMethod().when(namespaces).delete(any());

        assertThrows(IllegalStateException.class,
                () -> service.deleteNamespace(NAMESPACE, REGION, null, "last-words", null));

        assertTrue(service.findSnapshot("last-words", REGION).isEmpty());
        assertEquals(kept, files());
        createWorkgroup(WORKGROUP);
        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
    }

    @Test
    void thePurgeOfTheAccountTakesTheData() throws IOException {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);

        service.purgeAccount(ACCOUNT);

        assertEquals(List.of(), files());
    }

    @Test
    void theDataOfAMemoryRunGoesWhenItStopsAndNobodyElses() throws IOException {
        namespaceWithATable();
        service.deleteWorkgroup(WORKGROUP, REGION);
        List<Path> kept = files();
        service.onStop(new ShutdownEvent());
        assertEquals(kept, files());

        inMemory = true;
        service = start();
        createWorkgroup(WORKGROUP);
        service.deleteWorkgroup(WORKGROUP, REGION);
        Path own = saved(kept);
        assertEquals(TABLE, Files.readString(own));
        service.onStop(new ShutdownEvent());
        assertFalse(Files.exists(own));

        // One that was killed leaves its data to the next.
        Files.writeString(Files.createDirectories(own.getParent()).resolve("killed.sql"), TABLE);
        service.onStart(new StartupEvent());
        assertFalse(Files.exists(own.getParent()));
        assertTrue(files().containsAll(kept));
    }

    /** Its records can be another run's, read from the seed files, whose data that run needs again. */
    @Test
    void aMemoryRunReadsTheDataAnotherRunKeptAndLeavesIt() throws IOException {
        namespaceWithATable();
        service.createSnapshot("nightly", NAMESPACE, null, Map.of(), REGION);
        service.createSnapshot("weekly", NAMESPACE, 7, Map.of(), REGION);
        service.deleteWorkgroup(WORKGROUP, REGION);
        List<Path> kept = files();
        assertEquals(3, kept.size());
        Path nightly = Path.of(service.getSnapshot("nightly", REGION).getSqlDump());
        inMemory = true;
        RedshiftContainerManager manager = mock(RedshiftContainerManager.class, containers);
        service = start(manager);

        service.createSnapshot("of-the-data", NAMESPACE, null, Map.of(), REGION);
        assertEquals(TABLE, Files.readString(Path.of(service.getSnapshot("of-the-data", REGION).getSqlDump())));
        createWorkgroup(WORKGROUP);
        assertEquals(TABLE, containers.databases.get(Containers.id(WORKGROUP)));
        service.restoreFromSnapshot(NAMESPACE, WORKGROUP, "nightly", null, REGION);
        verify(manager).readContents(eq(ACCOUNT), any(), any(), any(), eq(nightly), any());
        service.deleteSnapshot("nightly", REGION);
        service.expireSnapshots(Instant.now().plus(8, ChronoUnit.DAYS), entry -> { });
        assertTrue(service.findSnapshot("weekly", REGION).isEmpty());
        service.deleteWorkgroup(WORKGROUP, REGION);
        service.deleteNamespace(NAMESPACE, REGION);
        assertTrue(files().containsAll(kept));

        service.purgeAccount(ACCOUNT);
        service.clear();
        assertTrue(files().containsAll(kept));
        assertTrue(files().stream().filter(file -> !kept.contains(file)).noneMatch(this::isSql));
    }

    @Test
    void aNewWorkgroupTakesNoDatabaseThatAnotherStateDirectoryKeeps() {
        String name = "floci-aws-redshift-" + ACCOUNT + "-" + RedshiftServerlessRuntime.backendId(REGION, WORKGROUP);
        DockerClient docker = SharedDaemon.holding(name, Map.of(ContainerStorageHelper.SERVICE_LABEL, "redshift",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.STATE_LABEL, "0".repeat(32)));
        service = start(new RedshiftContainerManager(mock(ContainerBuilder.class), SharedDaemon.lifecycleOn(docker),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                mock(RedshiftDbIdentityProvisioner.class), config));
        createNamespace("admin");

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> createWorkgroup(WORKGROUP));

        assertTrue(refused.getMessage().contains("uses it again"), refused.getMessage());
        verify(docker, never()).removeContainerCmd(any());
        assertTrue(service.findWorkgroup(WORKGROUP, REGION).isEmpty());
    }

    private void namespaceWithATable() {
        createNamespace("admin");
        createWorkgroup(WORKGROUP);
        containers.databases.put(Containers.id(WORKGROUP), TABLE);
    }

    private void createNamespace(String adminUsername) {
        service.createNamespace(NAMESPACE, adminUsername, null, null, null, null, null, Map.of(), REGION);
    }

    private void createWorkgroup(String name) {
        service.createWorkgroup(name, NAMESPACE, new WorkgroupSettings(null, null, null, null, null, null, null, null,
                null, null, null, null), null, REGION);
    }

    /** The one file with data that is not among {@code kept}. */
    private Path saved(List<Path> kept) throws IOException {
        List<Path> own = files().stream().filter(file -> !kept.contains(file) && isSql(file)).toList();
        assertEquals(1, own.size(), own::toString);
        return own.getFirst();
    }

    private boolean isSql(Path file) {
        return file.toString().endsWith(".sql");
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> all = Files.walk(persistent)) {
            return all.filter(Files::isRegularFile).sorted().toList();
        }
    }
}
