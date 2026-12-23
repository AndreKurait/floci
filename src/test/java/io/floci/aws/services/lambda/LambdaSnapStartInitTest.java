package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.LambdaInitException;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.core.storage.InMemoryStorage;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Publishing a version of a SnapStart function starts its first execution environment at once, as
 * Lambda runs the init to take the snapshot: the version is Pending until that init is done, Active
 * after it, and Failed when the function's own init failed or timed out.
 */
class LambdaSnapStartInitTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Map<String, Object> PUBLISHED_VERSIONS = Map.of("ApplyOn", "PublishedVersions");
    private static final long WAIT_SECONDS = 10;

    private LambdaFunctionStore store;
    private WarmPool warmPool;
    private LambdaService service;

    @BeforeEach
    void setUp() {
        buildService(false);
    }

    private void buildService(boolean ephemeral) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        LambdaAliasStore aliasStore = new LambdaAliasStore(storageFactory);
        warmPool = mock(WarmPool.class);
        service = new LambdaService(store, null, new LambdaConcurrencyLimiter(), warmPool,
                new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), config(ephemeral),
                new RegionResolver(REGION, ACCOUNT), null, aliasStore, new LambdaTargetResolver(store, aliasStore),
                null, null, null, null, null, storageFactory, null, null, null, null, JacksonConfig.jsonMapper());
    }

    private static EmulatorConfig config(boolean ephemeral) {
        EmulatorConfig cfg = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig svc = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambdaCfg = mock(EmulatorConfig.LambdaServiceConfig.class);
        EmulatorConfig.LambdaServiceConfig.ReactiveS3Sync sync =
                mock(EmulatorConfig.LambdaServiceConfig.ReactiveS3Sync.class);
        when(cfg.services()).thenReturn(svc);
        when(svc.iam()).thenReturn(mock(EmulatorConfig.IamServiceConfig.class));
        when(svc.lambda()).thenReturn(lambdaCfg);
        when(lambdaCfg.reactiveS3Sync()).thenReturn(sync);
        when(lambdaCfg.defaultTimeoutSeconds()).thenReturn(3);
        when(lambdaCfg.defaultMemoryMb()).thenReturn(128);
        when(lambdaCfg.zipMaxEntries()).thenReturn(ZipExtractor.DEFAULT_MAX_ENTRIES);
        when(lambdaCfg.executor()).thenReturn("docker");
        when(lambdaCfg.ephemeral()).thenReturn(ephemeral);
        return cfg;
    }

    private static Map<String, Object> request(String name, boolean snapStart) {
        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", name,
                "Runtime", "java21",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "example.Handler::handleRequest"));
        if (snapStart) {
            request.put("SnapStart", PUBLISHED_VERSIONS);
        }
        return request;
    }

    private LambdaFunction stored(String name, String version) {
        return store.getForAccount(ACCOUNT, REGION, name, version).orElseThrow();
    }

    private void awaitSettled(String name, String version) {
        Awaitility.await().atMost(Duration.ofSeconds(WAIT_SECONDS))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> !"Pending".equals(stored(name, version).getState()));
    }

    private LambdaFunction publishAndSettle(String name, Exception initFailure) throws Exception {
        when(warmPool.initializeEnvironment(any(), anyLong())).thenThrow(initFailure);
        service.createFunction(REGION, request(name, true));
        service.publishVersion(REGION, name, null);
        awaitSettled(name, "1");
        return stored(name, "1");
    }

    @Test
    void publishedVersionIsPendingWhileItsEnvironmentInitializesAndActiveAfterwards() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(warmPool.initializeEnvironment(any(), anyLong())).thenAnswer(call -> {
            started.countDown();
            assertTrue(finish.await(WAIT_SECONDS, TimeUnit.SECONDS));
            return true;
        });
        service.createFunction(REGION, request("snap-pending", true));

        LambdaFunction published = service.publishVersion(REGION, "snap-pending", null);

        try {
            assertTrue(started.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals("1", published.getVersion());
            assertEquals("Pending", stored("snap-pending", "1").getState());
            assertEquals("Creating", stored("snap-pending", "1").getStateReasonCode());
            assertEquals("Active", stored("snap-pending", "$LATEST").getState());
        } finally {
            finish.countDown();
        }
        awaitSettled("snap-pending", "1");
        LambdaFunction settled = stored("snap-pending", "1");
        assertEquals("Active", settled.getState());
        assertNull(settled.getStateReasonCode());
        assertNull(settled.getStateReason());
        ArgumentCaptor<LambdaFunction> environment = ArgumentCaptor.forClass(LambdaFunction.class);
        ArgumentCaptor<Long> timeoutMs = ArgumentCaptor.forClass(Long.class);
        verify(warmPool).initializeEnvironment(environment.capture(), timeoutMs.capture());
        assertEquals("1", environment.getValue().getVersion());
        assertEquals("snap-pending", environment.getValue().getFunctionName());
        assertEquals(130_000L, timeoutMs.getValue());
    }

    /** With provisioned-concurrency-in-background nobody waits for the environment, however its init ends. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void versionIsActiveAtOnceWhenItsEnvironmentStartsInTheBackground(boolean initializes) throws Exception {
        when(warmPool.startsInBackground()).thenReturn(true);
        if (!initializes) {
            when(warmPool.initializeInBackground(any(), anyLong()))
                    .thenThrow(new ExecutionException(new IllegalStateException("Lambda runtime initialization failed")));
        }
        service.createFunction(REGION, request("snap-background", true));

        LambdaFunction published = service.publishVersion(REGION, "snap-background", null);

        assertEquals("Active", published.getState());
        ArgumentCaptor<Runnable> start = ArgumentCaptor.forClass(Runnable.class);
        ArgumentCaptor<BooleanSupplier> outdated = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(warmPool).inBackground(start.capture(), outdated.capture());
        verify(warmPool, never()).initializeInBackground(any(), anyLong());
        assertFalse(outdated.getValue().getAsBoolean());

        start.getValue().run();

        verify(warmPool).initializeInBackground(argThat(fn -> "1".equals(fn.getVersion())), eq(130_000L));
        verify(warmPool, never()).initializeEnvironment(any(), anyLong());
        assertEquals("Active", stored("snap-background", "1").getState());
        assertNull(stored("snap-background", "1").getStateReasonCode());
        service.deleteFunction(REGION, "snap-background");
        assertTrue(outdated.getValue().getAsBoolean());
    }

    @Test
    void initOfAFunctionWithALongTimeoutWaitsAsLongAsTheFunctionTimeout() throws Exception {
        when(warmPool.initializeEnvironment(any(), anyLong())).thenReturn(true);
        Map<String, Object> request = request("snap-long-timeout", true);
        request.put("Timeout", 300);
        service.createFunction(REGION, request);

        service.publishVersion(REGION, "snap-long-timeout", null);

        awaitSettled("snap-long-timeout", "1");
        ArgumentCaptor<Long> timeoutMs = ArgumentCaptor.forClass(Long.class);
        verify(warmPool).initializeEnvironment(any(), timeoutMs.capture());
        assertEquals(300_000L, timeoutMs.getValue());
    }

    @Test
    void versionIsFailedWithTheRuntimesReasonWhenTheFunctionsInitFails() throws Exception {
        LambdaFunction version = publishAndSettle("snap-init-fails",
                new ExecutionException(new IllegalStateException("Lambda runtime initialization failed")));

        assertEquals("Failed", version.getState());
        assertEquals("FunctionError", version.getStateReasonCode());
        assertEquals("The function's init failed: Lambda runtime initialization failed", version.getStateReason());
        assertEquals("Active", stored("snap-init-fails", "$LATEST").getState());
        verify(warmPool, never()).drainEnvironment(any());
    }

    @Test
    void versionIsFailedWithAnInitTimeoutWhenTheInitDoesNotFinishInTime() throws Exception {
        LambdaFunction version = publishAndSettle("snap-init-times-out", new TimeoutException());

        assertEquals("Failed", version.getState());
        assertEquals("FunctionError.InitTimeout", version.getStateReasonCode());
        assertEquals("The function's init did not finish within 130 seconds.", version.getStateReason());
    }

    @Test
    void versionIsFailedWithAnInvalidEntryPointWhenTheRuntimeCannotFindTheHandler() throws Exception {
        LambdaFunction version = publishAndSettle("snap-bad-entry-point",
                new LambdaInitException("Runtime.InvalidEntrypoint", "The entry point cannot be found"));

        assertEquals("Failed", version.getState());
        assertEquals("FunctionError.InvalidEntryPoint", version.getStateReasonCode());
        assertEquals("The entry point cannot be found", version.getStateReason());
    }

    @Test
    void versionIsFailedWithAFunctionErrorWhenTheLauncherReportsAnotherInitFailure() throws Exception {
        LambdaFunction version = publishAndSettle("snap-launcher-init-fails",
                new IllegalStateException("start failed", new LambdaInitException("Runtime.ExitError", "exit 1")));

        assertEquals("Failed", version.getState());
        assertEquals("FunctionError", version.getStateReasonCode());
        assertEquals("exit 1", version.getStateReason());
    }

    @Test
    void versionStaysActiveWhenTheDockerBudgetForLambdaIsFull() throws Exception {
        LambdaFunction version = publishAndSettle("snap-budget-full",
                new DockerCapacityExceededException("lambda", 2));

        assertEquals("Active", version.getState());
        assertNull(version.getStateReasonCode());
        assertNull(version.getStateReason());
    }

    @Test
    void versionStaysActiveWhenTheEnvironmentKeyIsRefusedAndNoEnvironmentStarted() throws Exception {
        LambdaFunction version = publishAndSettle("snap-key-refused", new EnvironmentKeyRefusedException(
                new AwsException("KMSDisabledException", "the key is disabled", 502)));

        assertEquals("Active", version.getState());
        assertNull(version.getStateReasonCode());
        assertNull(version.getStateReason());
    }

    @Test
    void versionStaysActiveWhenNoEnvironmentCouldBeStarted() throws Exception {
        LambdaFunction version = publishAndSettle("snap-no-docker", new IllegalStateException("Docker is down"));

        assertEquals("Active", version.getState());
        assertNull(version.getStateReasonCode());
    }

    @Test
    void functionWithoutSnapStartStartsNoEnvironmentAndStaysActive() throws Exception {
        service.createFunction(REGION, request("plain-function", false));

        LambdaFunction published = service.publishVersion(REGION, "plain-function", null);

        assertEquals("Active", published.getState());
        assertEquals("Active", stored("plain-function", "1").getState());
        verify(warmPool, never()).initializeEnvironment(any(), anyLong());
    }

    @Test
    void functionWithSnapStartTurnedOffStartsNoEnvironment() throws Exception {
        Map<String, Object> request = request("snap-off", false);
        request.put("SnapStart", Map.of("ApplyOn", "None"));
        service.createFunction(REGION, request);

        service.publishVersion(REGION, "snap-off", null);

        assertEquals("Active", stored("snap-off", "1").getState());
        verify(warmPool, never()).initializeEnvironment(any(), anyLong());
    }

    @Test
    void creatingAndUpdatingASnapStartFunctionStartsNoEnvironmentForLatest() throws Exception {
        service.createFunction(REGION, request("snap-latest", true));
        service.updateFunctionConfiguration(REGION, "snap-latest", Map.of("Description", "changed"));

        assertEquals("Active", stored("snap-latest", "$LATEST").getState());
        verify(warmPool, never()).initializeEnvironment(any(), anyLong());
    }

    @Test
    void ephemeralExecutorStartsNoEnvironmentAndTheVersionIsActive() throws Exception {
        buildService(true);
        service.createFunction(REGION, request("snap-ephemeral", true));

        LambdaFunction published = service.publishVersion(REGION, "snap-ephemeral", null);

        assertEquals("Active", published.getState());
        assertEquals("Active", stored("snap-ephemeral", "1").getState());
        verify(warmPool, never()).initializeEnvironment(any(), anyLong());
    }

    @Test
    void hotReloadFunctionStartsNoEnvironmentAndTheVersionIsActive() throws Exception {
        service.createFunction(REGION, request("snap-hot-reload", true));
        LambdaFunction latest = stored("snap-hot-reload", "$LATEST");
        latest.setHotReloadHostPath("/tmp/snap-hot-reload");
        store.save(REGION, latest);

        LambdaFunction published = service.publishVersion(REGION, "snap-hot-reload", null);

        assertEquals("Active", published.getState());
        verify(warmPool, never()).initializeEnvironment(any(), anyLong());
    }

    @Test
    void environmentOfAVersionDeletedDuringItsInitIsStopped() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(warmPool.initializeEnvironment(any(), anyLong())).thenAnswer(call -> {
            started.countDown();
            assertTrue(finish.await(WAIT_SECONDS, TimeUnit.SECONDS));
            return true;
        });
        service.createFunction(REGION, request("snap-deleted", true));
        service.publishVersion(REGION, "snap-deleted", null);
        assertTrue(started.await(WAIT_SECONDS, TimeUnit.SECONDS));
        store.deleteVersion(REGION, "snap-deleted", "1");

        finish.countDown();

        ArgumentCaptor<LambdaFunction> drained = ArgumentCaptor.forClass(LambdaFunction.class);
        verify(warmPool, timeout(WAIT_SECONDS * 1000)).drainEnvironment(drained.capture());
        assertEquals("1", drained.getValue().getVersion());
        assertTrue(store.getForAccount(ACCOUNT, REGION, "snap-deleted", "1").isEmpty());
    }

    @Test
    void settlePendingVersionsMakesAVersionLeftPendingByARestartActive() {
        service.createFunction(REGION, request("snap-restarted", false));
        service.publishVersion(REGION, "snap-restarted", null);
        LambdaFunction pending = stored("snap-restarted", "1");
        pending.setState("Pending");
        pending.setStateReasonCode("Creating");
        pending.setStateReason("The function is being created.");
        store.saveForAccount(ACCOUNT, REGION, pending);

        service.settlePendingVersions();

        LambdaFunction settled = stored("snap-restarted", "1");
        assertEquals("Active", settled.getState());
        assertNull(settled.getStateReasonCode());
        assertNull(settled.getStateReason());
        assertEquals("Active", stored("snap-restarted", "$LATEST").getState());
    }

    @Test
    void settlePendingVersionsLeavesAFailedVersionFailed() {
        service.createFunction(REGION, request("snap-failed", false));
        service.publishVersion(REGION, "snap-failed", null);
        LambdaFunction failed = stored("snap-failed", "1");
        failed.setState("Failed");
        failed.setStateReasonCode("FunctionError");
        failed.setStateReason("The function's init failed: boom");
        store.saveForAccount(ACCOUNT, REGION, failed);

        service.settlePendingVersions();

        assertEquals("Failed", stored("snap-failed", "1").getState());
        assertEquals("FunctionError", stored("snap-failed", "1").getStateReasonCode());
    }
}
