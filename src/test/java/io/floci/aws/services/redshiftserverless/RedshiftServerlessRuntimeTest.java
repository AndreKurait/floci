package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.TempCredential;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftServerlessRuntimeTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String BACKEND_ID = "serverless_us-east-1_my-wg";
    private static final String RELAY_KEY = ACCOUNT + ":" + BACKEND_ID;
    private static final String WORKGROUP_ARN = "arn:aws:redshift-serverless:" + REGION + ":" + ACCOUNT
            + ":workgroup/11111111-2222-3333-4444-555555555555";
    private static final Endpoint ENDPOINT = new Endpoint("localhost", 7100);
    private static final String COPY_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/copy";
    private static final String UNLOAD_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/unload";
    private static final RedshiftServerlessRuntime.NamespaceRoles ROLES =
            new RedshiftServerlessRuntime.NamespaceRoles(List.of(COPY_ROLE, UNLOAD_ROLE), COPY_ROLE);
    private static final Path DUMP = Path.of("/tmp/dump.sql");
    private static final RedshiftContainerManager.Contents BROUGHT =
            new RedshiftContainerManager.Contents(new byte[] {1});
    private static final RedshiftContainerManager.Contents FORMER =
            new RedshiftContainerManager.Contents(new byte[] {2});

    private final RedshiftContainerManager containers = mock(RedshiftContainerManager.class);
    private final RedshiftProxyManager proxies = mock(RedshiftProxyManager.class);
    private final RedshiftCredentialBroker broker = new RedshiftCredentialBroker();
    private final RedshiftServerlessRuntime runtime = new RedshiftServerlessRuntime(containers, proxies, broker);

    /** Where the contents are that a restore takes away. */
    private final AtomicReference<Path> safety = new AtomicReference<>();

    @TempDir
    private Path restores;

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> {
            safety.set(invocation.getArgument(4, Path.class));
            return null;
        }).when(containers).takeSnapshot(any(), any(), any(), any(), any(), eq(true));
        when(containers.readContents(ACCOUNT, BACKEND_ID, "root", "analytics", DUMP, "dumper")).thenReturn(BROUGHT);
        when(containers.readContents(eq(ACCOUNT), eq(BACKEND_ID), eq("root"), eq("analytics"), any(), eq("root")))
                .thenReturn(FORMER);
    }

    private static RedshiftContainerHandle handle() {
        return new RedshiftContainerHandle("container-id", BACKEND_ID, "172.17.0.5", 5432);
    }

    private PasswordValidator startAndCaptureValidator(RedshiftServerlessRuntime.AdminCredentials admin) {
        when(containers.start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());
        runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123", "analytics", ENDPOINT, false,
                () -> Optional.ofNullable(admin), WORKGROUP_ARN, ROLES);
        ArgumentCaptor<PasswordValidator> validator = ArgumentCaptor.forClass(PasswordValidator.class);
        verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), eq("172.17.0.5"), eq(5432), eq("localhost"),
                eq("root"), eq("Secret123"), eq("analytics"), validator.capture(), any(),
                any(), eq(WORKGROUP_ARN));
        return validator.getValue();
    }

    @Test
    void startRunsTheContainerThenFrontsItWithTheProxyOnTheAllocatedEndpoint() {
        when(containers.start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());

        RedshiftServerlessRuntime.Backend backend = runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123",
                "analytics", ENDPOINT, false, Optional::empty, WORKGROUP_ARN, ROLES);

        assertEquals(new RedshiftServerlessRuntime.Backend("172.17.0.5", 5432), backend);
        InOrder order = inOrder(containers, proxies);
        order.verify(containers).start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless");
        order.verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), eq("172.17.0.5"), eq(5432), eq("localhost"),
                eq("root"), eq("Secret123"), eq("analytics"), any(PasswordValidator.class),
                eq(List.of(COPY_ROLE, UNLOAD_ROLE)), eq(COPY_ROLE), eq(WORKGROUP_ARN));
        verify(containers, never()).adoptOrStart(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aNewContainerGetsItsSavedDatabaseBeforeAnybodyCanConnect() {
        when(containers.start(any(), any(), any(), any(), any(), any())).thenReturn(handle());

        runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123", "analytics", ENDPOINT, false, Optional::empty,
                WORKGROUP_ARN, ROLES, DUMP);

        InOrder order = inOrder(containers, proxies);
        order.verify(containers).start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless");
        order.verify(containers).restoreSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", DUMP);
        order.verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), any(), anyInt(), any(), any(), any(), any(),
                any(PasswordValidator.class), any(), any(), any());
    }

    @Test
    void takeSnapshotDumpsTheWorkgroupBackend() {
        Path dump = Path.of("/tmp/dump.sql");

        runtime.takeSnapshot(ACCOUNT, REGION, "my-wg", "root", "analytics", dump);

        verify(containers).takeSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", dump, true);
    }

    @Test
    void restoreSnapshotEmptiesTheSchemasOnceTheDumpIsReadAndTheOldContentsAreSafe() {
        restore(() -> { });

        InOrder order = inOrder(containers);
        order.verify(containers).takeSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", safety.get(), true);
        order.verify(containers).readContents(ACCOUNT, BACKEND_ID, "root", "analytics", DUMP, "dumper");
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics", List.of());
        order.verify(containers).replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT);
        order.verifyNoMoreInteractions();
        assertFalse(Files.exists(safety.get()));
    }

    @Test
    void aDumpThatCannotBeReadLeavesTheContentsAlone() {
        AwsException failure = new AwsException("InternalFailure", "bad dump", 500);
        when(containers.readContents(ACCOUNT, BACKEND_ID, "root", "analytics", DUMP, "dumper")).thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class, () -> restore(() -> { })));

        verify(containers, never()).resetUserSchemas(any(), any(), any(), any(), any());
        verify(containers, never()).replaceData(any(), any(), any(), any(), any());
        assertFalse(Files.exists(safety.get()));
    }

    static List<Throwable> failures() {
        return List.of(new AwsException("InternalFailure", "bad dump", 500), new StackOverflowError());
    }

    @ParameterizedTest
    @MethodSource("failures")
    void aFailedReplayPutsTheEarlierContentsBack(Throwable failure) {
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT)).thenThrow(failure);

        assertSame(failure, assertThrows(Throwable.class, () -> restore(() -> { })));

        assertPutBack(List.of());
        assertFalse(Files.exists(safety.get()));
    }

    /** The users that came have passwords and rights from elsewhere, so they must not outlive a restore that failed. */
    @Test
    void credentialFailureKeepsSafetyDumpUntilDataIsRestored() {
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT))
                .thenReturn(List.of(16400L, 16401L));
        AwsException failure = new AwsException("InvalidRequestException", "Secret has replicas", 400);

        assertSame(failure, assertThrows(AwsException.class, () -> restore(() -> {
            assertTrue(Files.exists(safety.get()));
            throw failure;
        })));

        assertPutBack(List.of(16400L, 16401L));
        assertFalse(Files.exists(safety.get()));
    }

    /** It is all that is left of the workgroup's data then. */
    @ParameterizedTest
    @MethodSource("failures")
    void theSafetyDumpStaysAndIsNamedWhereItCouldNotBePutBack(Throwable second) throws Exception {
        AwsException failure = new AwsException("InternalFailure", "bad dump", 500);
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT)).thenThrow(failure);
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", FORMER)).thenThrow(second);

        try {
            List<String> log = LogCapture.formattedFromThisThread(RedshiftServerlessRuntime.class, () ->
                    assertSame(failure, assertThrows(AwsException.class, () -> restore(() -> { }))));

            assertEquals(List.of(second), List.of(failure.getSuppressed()));
            assertTrue(Files.exists(safety.get()));
            assertTrue(log.getLast().contains(safety.get().toString()), log.toString());
        } finally {
            Files.deleteIfExists(safety.get());
        }
    }

    /** The dump of the earlier contents is the backend's own, whoever the snapshot's was. */
    private void assertPutBack(List<Long> broughtRoles) {
        InOrder order = inOrder(containers);
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics", List.of());
        order.verify(containers).replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT);
        order.verify(containers).readContents(ACCOUNT, BACKEND_ID, "root", "analytics", safety.get(), "root");
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics", broughtRoles);
        order.verify(containers).replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", FORMER);
        order.verifyNoMoreInteractions();
    }

    @Test
    void aRestoreIsNotedFromBeforeTheContentsGoUntilTheSnapshotIsComplete() {
        Path note = noteRestores();
        doAnswer(invocation -> {
            assertTrue(Files.exists(note));
            return null;
        }).when(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics", List.of());
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT)).thenAnswer(invocation -> {
            assertTrue(Files.exists(note));
            assertEquals(note.getParent(), safety.get().getParent());
            return List.of();
        });

        restore(() -> assertFalse(Files.exists(note)));

        verify(containers).replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT);
        assertFalse(Files.exists(safety.get()));
    }

    @Test
    void aFailureAfterTheReplayIsNotedAgainWhileTheContentsComeBack() {
        Path note = noteRestores();
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", FORMER)).thenAnswer(invocation -> {
            assertTrue(Files.exists(note));
            return List.of();
        });

        assertThrows(IllegalStateException.class, () -> restore(() -> {
            throw new IllegalStateException("no credentials");
        }));

        assertPutBack(List.of());
        assertFalse(Files.exists(note));
        assertFalse(Files.exists(safety.get()));
    }

    @Test
    void theNoteNamesTheContentsOfThisRestoreAndNotOfAnEarlierOne() throws Exception {
        Path note = noteRestores();
        Files.createDirectories(note.getParent());
        Files.writeString(note, "earlier.sql");
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT)).thenAnswer(invocation -> {
            assertEquals(safety.get().getFileName().toString(), Files.readString(note));
            return List.of();
        });

        restore(() -> { });

        verify(containers).replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT);
    }

    @Test
    void theContentsComeBackWhereThatCannotBeNoted() {
        Path note = noteRestores();
        IllegalStateException failure = new IllegalStateException("no credentials");

        assertSame(failure, assertThrows(IllegalStateException.class, () -> restore(() -> {
            assertDoesNotThrow(() -> Files.delete(safety.get()));
            assertDoesNotThrow(() -> Files.delete(note.getParent()));
            throw failure;
        })));

        assertPutBack(List.of());
        assertEquals(List.of(), List.of(failure.getSuppressed()));
    }

    /** Somebody may repair the database by hand then. */
    @Test
    void aStartLeavesAloneWhatCouldNotBePutBack() {
        Path note = noteRestores();
        when(containers.replaceData(eq(ACCOUNT), eq(BACKEND_ID), eq("root"), eq("analytics"), any()))
                .thenThrow(new AwsException("InternalFailure", "bad dump", 500),
                        new AwsException("InternalFailure", "no space left", 500));

        assertThrows(AwsException.class, () -> restore(() -> { }));

        assertFalse(Files.exists(note));
        assertTrue(Files.exists(safety.get()));
    }

    @Test
    void aStartPutsTheContentsBackThatAStopTookAwayBeforeAnybodyConnects() throws Exception {
        Path note = stopWhileRestoring();

        adopt();

        InOrder order = inOrder(containers, proxies);
        order.verify(containers).adoptOrStart(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless");
        order.verify(containers).readContents(ACCOUNT, BACKEND_ID, "root", "analytics", safety.get(), "root");
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics", List.of());
        order.verify(containers).replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", FORMER);
        order.verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), any(), anyInt(), any(), any(), any(), any(),
                any(PasswordValidator.class), any(), any(), any());
        assertFalse(Files.exists(note));
        assertFalse(Files.exists(safety.get()));
    }

    @Test
    void aStartThatCannotPutThemBackLetsNobodyInAndKeepsThemForTheNext() throws Exception {
        Path note = stopWhileRestoring();
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", FORMER))
                .thenThrow(new AwsException("InternalFailure", "no space left", 500));

        assertThrows(AwsException.class, this::adopt);

        verify(proxies, never()).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(),
                any(PasswordValidator.class), any(), any(), any());
        verify(containers).rollbackStartup(ACCOUNT, BACKEND_ID);
        assertTrue(Files.exists(note));
        assertTrue(Files.exists(safety.get()));
    }

    @Test
    void aStartTakesNothingAwayWhereTheFormerContentsCannotBeRead() throws Exception {
        Path note = stopWhileRestoring();
        AwsException failure = new AwsException("InternalFailure", "no such file", 500);
        when(containers.readContents(ACCOUNT, BACKEND_ID, "root", "analytics", safety.get(), "root"))
                .thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class, this::adopt));

        verify(containers, never()).resetUserSchemas(any(), any(), any(), any(), any());
        assertTrue(Files.exists(note));
        assertTrue(Files.exists(safety.get()));
    }

    @Test
    void aNoteThatNamesAFileElsewhereIsNotFollowed() throws Exception {
        Path note = stopWhileRestoring();
        Files.writeString(note, "../elsewhere.sql");

        assertThrows(RuntimeException.class, this::adopt);

        verify(containers, never()).resetUserSchemas(any(), any(), any(), any(), any());
        verify(proxies, never()).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(),
                any(PasswordValidator.class), any(), any(), any());
    }

    @Test
    void theContentsOfADeletedWorkgroupGoWithIt() throws Exception {
        Path note = stopWhileRestoring();

        runtime.forgetInterruptedRestore(ACCOUNT, REGION, "my-wg");

        assertFalse(Files.exists(note));
        assertFalse(Files.exists(safety.get()));
    }

    private Path noteRestores() {
        Path note = restores.resolve("workgroup-id").resolve("running");
        runtime.restoreNotes((accountId, region, workgroupName) ->
                ACCOUNT.equals(accountId) && REGION.equals(region) && "my-wg".equals(workgroupName) ? note : null);
        return note;
    }

    /** Leaves the files as they are while the replay runs, and no call of it on record. */
    private Path stopWhileRestoring() throws IOException {
        Path note = noteRestores();
        AtomicReference<String> written = new AtomicReference<>();
        when(containers.replaceData(ACCOUNT, BACKEND_ID, "root", "analytics", BROUGHT)).thenAnswer(invocation -> {
            written.set(Files.readString(note));
            return List.of();
        });
        restore(() -> { });
        Files.writeString(note, written.get());
        Files.createFile(safety.get());
        clearInvocations(containers);
        when(containers.adoptOrStart(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless"))
                .thenReturn(handle());
        return note;
    }

    private void adopt() {
        runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123", "analytics", ENDPOINT, true, Optional::empty,
                WORKGROUP_ARN, ROLES);
    }

    private void restore(Runnable afterRestore) {
        runtime.restoreSnapshot(ACCOUNT, REGION, "my-wg", "root", "analytics", DUMP, "dumper", afterRestore);
    }

    @Test
    void failedAdoptedProxyUsesRecoveryRollback() {
        when(containers.adoptOrStart(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());
        doThrow(new RuntimeException("port in use")).when(proxies).startProxy(any(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(PasswordValidator.class), any(), any(), any());

        assertThrows(RuntimeException.class, () -> runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123",
                "analytics", ENDPOINT, true, Optional::empty, WORKGROUP_ARN, ROLES));

        verify(proxies).stopProxy(RELAY_KEY);
        verify(containers).rollbackStartup(ACCOUNT, BACKEND_ID);
        verify(containers, never()).stop(ACCOUNT, BACKEND_ID);
    }

    @Test
    void adoptReattachesToASurvivingContainer() {
        when(containers.adoptOrStart(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());

        runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123", "analytics", ENDPOINT, true, Optional::empty,
                WORKGROUP_ARN, ROLES);

        verify(containers, never()).start(any(), any(), any(), any(), any(), any());
        verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), any(), anyInt(), any(), any(), any(), any(),
                any(PasswordValidator.class), eq(List.of(COPY_ROLE, UNLOAD_ROLE)), eq(COPY_ROLE), any());
    }

    @Test
    void updateIamRolesReplacesTheRolesOfTheWorkgroupsProxy() {
        runtime.updateIamRoles(ACCOUNT, REGION, "my-wg",
                new RedshiftServerlessRuntime.NamespaceRoles(List.of(UNLOAD_ROLE), null));

        verify(proxies).updateIamRoles(RELAY_KEY, List.of(UNLOAD_ROLE), null);
    }

    @Test
    void aProxyThatFailsToStartRollsBackTheContainerAndCredentials() {
        when(containers.start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());
        doThrow(new RuntimeException("port in use")).when(proxies).startProxy(any(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(PasswordValidator.class), any(), any(), any());
        broker.issue(ACCOUNT, BACKEND_ID, "IAM:alice", List.of(), 900);

        assertThrows(RuntimeException.class, () -> runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123",
                "analytics", ENDPOINT, false, Optional::empty, WORKGROUP_ARN, ROLES));

        verify(proxies).stopProxy(RELAY_KEY);
        verify(containers).rollbackStartup(ACCOUNT, BACKEND_ID);
        assertTrue(broker.resolve(ACCOUNT, BACKEND_ID, "IAM:alice").isEmpty());
    }

    @Test
    void stopClosesTheProxyBeforeRemovingTheContainerAndRevokesCredentials() {
        broker.issue(ACCOUNT, BACKEND_ID, "IAM:alice", List.of(), 900);

        runtime.stop(ACCOUNT, REGION, "my-wg");

        InOrder order = inOrder(proxies, containers);
        order.verify(proxies).stopProxy(RELAY_KEY);
        order.verify(containers).stop(ACCOUNT, BACKEND_ID);
        assertTrue(broker.resolve(ACCOUNT, BACKEND_ID, "IAM:alice").isEmpty());
    }

    @Test
    void aResetClosesTheProxyBeforeItStopsOrGivesUpTheContainer() {
        broker.issue(ACCOUNT, BACKEND_ID, "IAM:alice", List.of(), 900);

        runtime.stopForReset(ACCOUNT, REGION, "my-wg");

        InOrder order = inOrder(proxies, containers);
        order.verify(proxies).stopProxy(RELAY_KEY);
        order.verify(containers).stopForReset(ACCOUNT, BACKEND_ID);
        assertTrue(broker.resolve(ACCOUNT, BACKEND_ID, "IAM:alice").isEmpty());
    }

    // Catches: a purge that stops the account's provisioned clusters, or gives up on the rest after one failure.
    @Test
    void stopAllStopsTheAccountsWorkgroupBackendsAndNotItsClusters() {
        when(containers.clusterIdentifiers(ACCOUNT))
                .thenReturn(new LinkedHashSet<>(List.of("serverless_us-east-1_stuck", "warehouse", BACKEND_ID)));
        RuntimeException daemonDown = new RuntimeException("daemon down");
        doThrow(daemonDown).when(containers).stop(ACCOUNT, "serverless_us-east-1_stuck");

        assertSame(daemonDown, assertThrows(RuntimeException.class, () -> runtime.stopAll(ACCOUNT)));

        verify(proxies).stopProxy(RELAY_KEY);
        verify(containers).stop(ACCOUNT, BACKEND_ID);
        verify(containers, never()).stop(ACCOUNT, "warehouse");
    }

    // Catches: a reset that leaves the backend of a failed create in an account other than the first.
    @Test
    void stopAllStopsTheWorkgroupBackendsOfEveryAccount() {
        when(containers.accountIds()).thenReturn(new LinkedHashSet<>(List.of(ACCOUNT, "222222222222")));
        when(containers.clusterIdentifiers(any())).thenReturn(Set.of(BACKEND_ID, "warehouse"));

        runtime.stopAll();

        verify(containers).stop(ACCOUNT, BACKEND_ID);
        verify(containers).stop("222222222222", BACKEND_ID);
        verify(containers, never()).stop(any(), eq("warehouse"));
    }

    @Test
    void aProxyThatCannotBeClosedStopsTheStopBeforeTheContainerIsTouched() {
        doThrow(new RuntimeException("listener still bound")).when(proxies).stopProxy(RELAY_KEY);

        assertThrows(RuntimeException.class, () -> runtime.stop(ACCOUNT, REGION, "my-wg"));

        verify(containers, never()).stop(any(), any());
    }

    @Test
    void changeMasterPasswordUpdatesTheRoleAndTheProxyBackendLeg() {
        runtime.changeMasterPassword(ACCOUNT, REGION, "my-wg", "root", "analytics", "Secret123", "Changed123");

        verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Changed123", "analytics");
        verify(proxies).updateMasterPassword(RELAY_KEY, "Changed123");
    }

    @Test
    void aProxyUpdateThatFailsPutsTheRolePasswordBack() {
        doThrow(new RuntimeException("proxy gone")).when(proxies).updateMasterPassword(RELAY_KEY, "Changed123");

        assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", "Secret123", "Changed123"));

        verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics");
    }

    @Test
    void aFailedRollbackKeepsTheOriginalProxyFailureAsTheThrownError() {
        RuntimeException proxyFailure = new RuntimeException("proxy gone");
        doThrow(proxyFailure).when(proxies).updateMasterPassword(RELAY_KEY, "Changed123");
        doThrow(new RuntimeException("psql failed")).when(containers)
                .alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics");

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", "Secret123", "Changed123"));

        assertEquals(proxyFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
    }

    @Test
    void aRoleChangeThatFailsLeavesTheProxyAlone() {
        doThrow(new RuntimeException("psql failed")).when(containers)
                .alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics");

        assertThrows(RuntimeException.class,
                () -> runtime.changeMasterPassword(ACCOUNT, REGION, "my-wg", "root", "analytics", null, "Secret123"));

        verify(proxies, never()).updateMasterPassword(any(), any());
    }

    @Test
    void withNoOldPasswordAFailedProxyUpdateLeavesTheRoleAsItIs() {
        RuntimeException proxyFailure = new RuntimeException("proxy gone");
        doThrow(proxyFailure).when(proxies).updateMasterPassword(RELAY_KEY, "Secret123");

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", null, "Secret123"));

        assertEquals(proxyFailure, thrown);
        verify(containers, times(1)).alterUserPassword(any(), any(), any(), any(), any());
    }

    @Test
    void theAdminPairIsTheMasterAndAWrongAdminPasswordIsRejected() {
        PasswordValidator validator = startAndCaptureValidator(
                new RedshiftServerlessRuntime.AdminCredentials("root", "Secret123"));

        assertEquals(PasswordValidator.AuthResult.MASTER, validator.validate("root", "Secret123"));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("root", "wrong"));
    }

    @Test
    void aLiveGetCredentialsPasswordIsMasterEquivalentAndAStaleOneForThatUserIsRejected() {
        PasswordValidator validator = startAndCaptureValidator(
                new RedshiftServerlessRuntime.AdminCredentials("root", "Secret123"));

        TempCredential credential = runtime.issueCredential(ACCOUNT, REGION, "my-wg", "IAM:alice", 900);

        assertEquals(PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                validator.validate("IAM:alice", credential.password()));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("IAM:alice", "stale"));
        assertEquals(PasswordValidator.AuthResult.PASSTHROUGH, validator.validate("someone-else", "pw"));
    }

    @Test
    void aNamespaceThatIsGoneVouchesForNothing() {
        PasswordValidator validator = startAndCaptureValidator(null);
        TempCredential credential = runtime.issueCredential(ACCOUNT, REGION, "my-wg", "IAM:alice", 900);

        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("root", "Secret123"));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("IAM:alice", credential.password()));
    }

    @Test
    void theBackendIdCannotCollideWithAClusterIdentifier() {
        assertEquals(BACKEND_ID, RedshiftServerlessRuntime.backendId(REGION, "my-wg"));
        assertTrue(BACKEND_ID.contains("_"), "cluster identifiers cannot contain an underscore");
    }

    @Test
    void generatePasswordRetriesUntilAllRequiredCharacterClassesArePresent() {
        Iterator<String> candidates = List.of(
                "abcdefghijklmnopqrstuvwxyz123456",
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ123456",
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef",
                "AdminPassword123WithAllClassesOk"
        ).iterator();

        String password = runtime.generatePassword(candidates::next);

        assertEquals("AdminPassword123WithAllClassesOk", password);
    }

    @Test
    void generatedPasswordsAreLongAlphanumericAndDifferEachTime() {
        String first = runtime.generatePassword();
        String second = runtime.generatePassword();

        assertEquals(32, first.length());
        assertTrue(first.matches("[A-Za-z0-9]+"), first);
        assertTrue(first.matches(".*[A-Z].*") && first.matches(".*[a-z].*") && first.matches(".*[0-9].*"), first);
        assertNotEquals(first, second);
    }

    @Test
    void aRollbackThatTheProxyRejectsPutsTheRoleBackToTheRotatedPasswordInOrder() {
        doThrow(new RuntimeException("proxy failed")).when(proxies).updateMasterPassword(RELAY_KEY, "Old123");

        assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", "New456", "Old123"));

        InOrder order = inOrder(containers, proxies);
        order.verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Old123", "analytics");
        order.verify(proxies).updateMasterPassword(RELAY_KEY, "Old123");
        order.verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "New456", "analytics");
    }
}
