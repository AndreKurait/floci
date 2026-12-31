package io.floci.aws.services.lambda;

import com.github.dockerjava.api.exception.InternalServerErrorException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.common.docker.LaunchActivity;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.applicationautoscaling.LambdaCapacityAdjuster;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyCheckedLauncher;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.launcher.RetainedLaunchException;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiPortsExhaustedException;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.TimelineDeadlineWaits;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ProvisionedConcurrencyPoolTest {
    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "1234567890", "0001"})
    void publishedVersionAcceptsAsciiDigits(String value) {
        assertTrue(ProvisionedConcurrencyPool.isPublishedVersion(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "$LATEST", "live", "+1", "-1", "1.0", " 1", "1 ", "1\n", "١", "１"})
    void publishedVersionRejectsNonDigitQualifiers(String value) {
        assertFalse(ProvisionedConcurrencyPool.isPublishedVersion(value));
    }

    @Test
    void publishedVersionRejectsMissingQualifier() {
        assertFalse(ProvisionedConcurrencyPool.isPublishedVersion(null));
    }

    @TempDir
    Path storagePath;

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final Duration ONE_NANOSECOND = Duration.ofNanos(1);
    private final TestTime time = TestTime.create();
    private final TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);
    private final AccountAwareStorageBackend<LambdaFunction> functionStorage =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<LambdaAlias> aliasStorage =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<ProvisionedConcurrencyPool.Configuration> storage =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final LambdaFunctionStore functions = new LambdaFunctionStore(functionStorage);
    private final LambdaAliasStore aliases = new LambdaAliasStore(aliasStorage);
    private final Launcher launcher = new Launcher();
    private final Semaphore onDemandStarts = new Semaphore(0);
    private final CountDownLatch ended = new CountDownLatch(1);
    private ProvisionedConcurrencyPool pool;
    private LambdaFunction version;

    @BeforeEach
    void setUp() {
        version = function(ACCOUNT, REGION, "1");
        function(ACCOUNT, REGION, "$LATEST");
        alias(ACCOUNT, REGION, "live", "1", Map.of());
        pool = newPool();
    }

    @AfterEach
    void tearDown() {
        ended.countDown();
        launcher.launchGate.complete(null);
        pool.shutdown();
    }

    private ProvisionedConcurrencyPool newPool() {
        return new ProvisionedConcurrencyPool(launcher, functions, aliases, storage, Clock.systemUTC(), 4, 8, false, 15);
    }

    /**
     * Replaces the pool with one whose drain deadlines and bounded waits are on {@link #time}, so
     * only an advance of the timeline can end a drain that is still waiting.
     */
    private void useTimelinePool(int drainSeconds) {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage, Clock.systemUTC(), 4, 8,
                false, drainSeconds, new LambdaConcurrencyLimiter(),
                Executors.newSingleThreadScheduledExecutor(), waits);
    }

    private static EmulatorConfig drainConfig(int drainSeconds) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.warmPoolMaxPerFunction()).thenReturn(Optional.of(4));
        when(lambda.warmPoolMaxTotal()).thenReturn(8);
        when(lambda.containerDrainTimeoutSeconds()).thenReturn(drainSeconds);
        return config;
    }

    private LambdaFunction function(String account, String region, String number) {
        LambdaFunction fn = LambdaFunctionTestFixtures.function(account, region, "example", number);
        fn.setTimeout(3);
        functions.saveForAccount(account, region, fn);
        return fn;
    }

    private void alias(String account, String region, String name, String number, Map<String, Double> weights) {
        LambdaAlias alias = LambdaFunctionTestFixtures.alias(account, region, "example", name, number);
        alias.setRoutingConfig(weights);
        aliasStorage.putForAccount(account, "alias::" + region + "::example::" + name, alias);
    }

    private ProvisionedConcurrencyPool.Status put(int count) {
        return pool.put(REGION, "example", "live", count, ACCOUNT);
    }

    @Test
    void accountQuotaRejectsBeforePersistenceOrLaunchAndDeleteReleasesTheCommitment() throws Exception {
        pool.shutdown();
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter(5, 2);
        pool = new ProvisionedConcurrencyPool(
                launcher, functions, aliases, storage, Clock.systemUTC(), 100, 0, false, 15, limiter);
        AwsException greater = assertThrows(AwsException.class, () -> put(6));
        assertEquals("Specified ConcurrentExecutions for function is greater than account's "
                + "unreserved concurrency [5].", greater.getMessage());
        AwsException minimum = assertThrows(AwsException.class, () -> put(4));
        assertEquals("Specified ConcurrentExecutions for function decreases account's "
                + "UnreservedConcurrentExecution below its minimum value of [2].", minimum.getMessage());
        assertEquals("InvalidParameterValueException", minimum.getErrorCode());
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(0, launcher.starts.get());
        put(1);
        launched().initialized.complete(null);
        ready();
        assertEquals(4, limiter.unreservedCapacity(ACCOUNT, REGION));
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertEquals(5, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertTrue(storage.scanAllAccounts().isEmpty());
    }

    @Test
    void failedPersistenceAndLocalCapacityRestoreTheAccountBudget() {
        pool.shutdown();
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        AccountAwareStorageBackend<ProvisionedConcurrencyPool.Configuration> failing = spy(storage);
        doThrow(new IllegalStateException("controlled persistence failure"))
                .when(failing).putForAccount(anyString(), anyString(), any());
        pool = new ProvisionedConcurrencyPool(
                launcher, functions, aliases, failing, Clock.systemUTC(), 4, 8, false, 15, limiter);
        assertThrows(IllegalStateException.class, () -> put(1));
        assertEquals(1000, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertThrows(AwsException.class, () -> put(5));
        assertEquals(1000, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(0, launcher.starts.get());
    }

    @Test
    void resetAfterStoppingReleasesPersistedProvisionedCommitments() throws Exception {
        pool.shutdown();
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        pool = new ProvisionedConcurrencyPool(
                launcher, functions, aliases, storage, Clock.systemUTC(), 4, 8, false, 15, limiter);
        put(1);
        launched().initialized.complete(null);
        ready();
        function("222222222222", REGION, "$LATEST");
        function("222222222222", REGION, "1");
        alias("222222222222", REGION, "live", "1", Map.of());
        pool.put(REGION, "example", "live", 1, "222222222222");
        launched().initialized.complete(null);
        pool.stopManagedContainers();
        assertEquals(999, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertEquals(999, limiter.unreservedCapacity("222222222222", REGION));

        pool.clear();

        assertEquals(1000, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertEquals(1000, limiter.unreservedCapacity("222222222222", REGION));
        assertTrue(storage.scanAllAccounts().isEmpty());
    }

    @Test
    void resetReleasesAPutThatFinishesBeforeAdmissionCloses() throws Exception {
        pool.shutdown();
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        pool = spy(new ProvisionedConcurrencyPool(
                launcher, functions, aliases, storage, Clock.systemUTC(), 4, 8, false, 15, limiter));
        CountDownLatch stopping = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(call -> {
            stopping.countDown();
            assertTrue(proceed.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(pool).stopManagedContainers();
        CompletableFuture<Void> reset = CompletableFuture.runAsync(pool::clear);
        try {
            assertTrue(stopping.await(5, TimeUnit.SECONDS));
            put(1);
            launched().initialized.complete(null);
            ready();
        } finally {
            proceed.countDown();
            reset.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1000, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertTrue(storage.scanAllAccounts().isEmpty());
    }

    @Test
    void failedResetKeepsPersistedCommitmentsUntilClearSucceeds() throws Exception {
        pool.shutdown();
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        AccountAwareStorageBackend<ProvisionedConcurrencyPool.Configuration> failing = spy(storage);
        doThrow(new IllegalStateException("controlled clear failure")).doCallRealMethod().when(failing).clear();
        pool = new ProvisionedConcurrencyPool(
                launcher, functions, aliases, failing, Clock.systemUTC(), 4, 8, false, 15, limiter);
        put(1);
        launched().initialized.complete(null);
        ready();

        assertThrows(IllegalStateException.class, pool::clear);

        assertEquals(999, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertEquals(1, failing.scanAllAccounts().size());
        pool.clear();
        assertEquals(1000, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertTrue(failing.scanAllAccounts().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"1, None", "live, None", "1, PublishedVersions", "live, PublishedVersions"})
    void snapStartEligibilityUsesThePublishedSnapshot(String qualifier, String latestApplyOn) {
        version.setSnapStartApplyOn("PublishedVersions");
        functions.getForAccount(ACCOUNT, REGION, "example").orElseThrow().setSnapStartApplyOn(latestApplyOn);

        AwsException error = assertThrows(AwsException.class,
                () -> pool.put(REGION, "example", qualifier, 1, ACCOUNT));

        assertSnapStartConflict(error);
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals("ProvisionedConcurrencyConfigNotFoundException",
                assertThrows(AwsException.class, () -> pool.get(REGION, "example", qualifier, ACCOUNT)).getErrorCode());
        assertDoesNotThrow(() -> pool.delete(REGION, "example", qualifier, ACCOUNT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "live"})
    void latestSnapStartDoesNotDisqualifyAnOlderVersion(String qualifier) {
        functions.getForAccount(ACCOUNT, REGION, "example").orElseThrow().setSnapStartApplyOn("PublishedVersions");

        assertEquals(1, pool.put(REGION, "example", qualifier, 1, ACCOUNT).requested());
        assertEquals(1, pool.put(REGION, "example", qualifier, 1, ACCOUNT).requested());
    }

    @Test
    void provisionedAliasCannotRetargetToASnapStartVersion() {
        function(ACCOUNT, REGION, "2").setSnapStartApplyOn("PublishedVersions");
        put(1);

        assertSnapStartConflict(assertThrows(AwsException.class,
                () -> pool.validateAliasUpdate(version, "live", "2")));
        assertEquals("1", storage.scanAllAccounts().getFirst().version());
        assertEquals(1, get().requested());
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", null));
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "unconfigured", "2"));
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "2"));
    }

    @Test
    void aliasSnapStartValidationUsesTheFunctionOwnerAndRegion() {
        function(ACCOUNT, REGION, "2");
        String owner = "222222222222";
        String region = "eu-west-1";
        LambdaFunction foreign = function(owner, region, "$LATEST");
        function(owner, region, "1");
        function(owner, region, "2").setSnapStartApplyOn("PublishedVersions");
        alias(owner, region, "live", "1", Map.of());
        pool.put(region, "example", "live", 1, owner);

        assertSnapStartConflict(assertThrows(AwsException.class,
                () -> pool.validateAliasUpdate(foreign, "live", "2")));
        put(1);
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "2"));
    }

    private static void assertSnapStartConflict(AwsException error) {
        assertEquals("ResourceConflictException", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals("The operation cannot be performed at this time. "
                + "Provisioned Concurrency is not supported for SnapStart enabled functions", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"example", "absent"})
    void unpublishedVersionErrorsDependOnTheOperation(String name) {
        AwsException put = assertThrows(AwsException.class,
                () -> pool.put(REGION, name, "$LATEST", 1, ACCOUNT));
        assertEquals("InvalidParameterValueException", put.getErrorCode());
        assertEquals("Provisioned Concurrency Configs cannot be applied to unpublished function versions.",
                put.getMessage());
        for (Runnable operation : List.<Runnable>of(
                () -> pool.get(REGION, name, "$LATEST", ACCOUNT),
                () -> pool.delete(REGION, name, "$LATEST", ACCOUNT))) {
            AwsException error = assertThrows(AwsException.class, operation::run);
            assertEquals("InvalidParameterValueException", error.getErrorCode());
            assertEquals("The function resource provided must be an alias or a published version.",
                    error.getMessage());
        }
        assertEquals(0, launcher.starts.get());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void invalidCountUsesAwsValidationBeforeAllocating(int count) {
        AwsException error = assertThrows(AwsException.class, () -> put(count));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value '" + count
                + "' at 'provisionedConcurrentExecutions' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1", error.getMessage());
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(0, launcher.starts.get());
    }

    @Test
    void missingConfigurationUsesAwsMessageAndDeleteIsIdempotent() {
        AwsException error = assertThrows(AwsException.class, this::get);
        assertEquals("ProvisionedConcurrencyConfigNotFoundException", error.getErrorCode());
        assertEquals("No Provisioned Concurrency Config found for this function", error.getMessage());
        assertDoesNotThrow(() -> pool.delete(REGION, "example", "live", ACCOUNT));
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(0, launcher.starts.get());
    }

    @ParameterizedTest
    @CsvSource({
            "example, missing, Cannot find alias arn: arn:aws:lambda:us-east-1:111111111111:function:example:missing",
            "example, 99, Function not found: arn:aws:lambda:us-east-1:111111111111:function:example:99",
            "absent, missing, Cannot find alias arn: arn:aws:lambda:us-east-1:111111111111:function:absent:missing",
            "absent, 99, Function not found: arn:aws:lambda:us-east-1:111111111111:function:absent:99"
    })
    void missingTargetsUseTheQualifiedAwsMessageForEveryOperation(String name, String qualifier, String message) {
        for (String reference : List.of(name, ACCOUNT + ":function:" + name,
                "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + name,
                "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + name + ":" + qualifier)) {
            for (Runnable operation : List.<Runnable>of(
                    () -> pool.get(REGION, reference, qualifier, ACCOUNT),
                    () -> pool.put(REGION, reference, qualifier, 1, ACCOUNT),
                    () -> pool.delete(REGION, reference, qualifier, ACCOUNT))) {
                AwsException error = assertThrows(AwsException.class, operation::run);
                assertEquals("ResourceNotFoundException", error.getErrorCode());
                assertEquals(404, error.getHttpStatus());
                assertEquals(message, error.getMessage());
            }
        }
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(0, launcher.starts.get());
    }

    @Test
    void missingTargetMessageUsesTheNamedAccountAndRegionalPartition() {
        AwsException error = assertThrows(AwsException.class,
                () -> pool.get("cn-north-1", "222222222222:function:absent", "live", ACCOUNT));
        assertEquals("Cannot find alias arn: arn:aws-cn:lambda:cn-north-1:222222222222:function:absent:live",
                error.getMessage());
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(0, launcher.starts.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "peer"})
    void provisionedAliasRefusesAnotherQualifierOfTheSameVersion(String qualifier) throws Exception {
        alias(ACCOUNT, REGION, "peer", "1", Map.of());
        put(1);
        launched();
        AwsException error = assertThrows(AwsException.class,
                () -> pool.put(REGION, "example", qualifier, 1, ACCOUNT));
        assertEquals("ResourceConflictException", error.getErrorCode());
        assertEquals(qualifier.equals("1") ? "Version is pointed by a Provisioned Concurrency alias"
                : "Alias can't be used for Provisioned Concurrency configuration on an already Provisioned version",
                error.getMessage());
        assertEquals(1, storage.scanAllAccounts().size());
        assertEquals(1, launcher.starts.get());
    }

    @Test
    void provisionedVersionRefusesAliasButAllowsADifferentVersion() throws Exception {
        pool.put(REGION, "example", "1", 1, ACCOUNT);
        launched();
        AwsException error = assertThrows(AwsException.class, () -> put(1));
        assertEquals("ResourceConflictException", error.getErrorCode());
        assertEquals("Alias can't be used for Provisioned Concurrency configuration on an already Provisioned version",
                error.getMessage());
        function(ACCOUNT, REGION, "2");
        pool.put(REGION, "example", "2", 1, ACCOUNT);
        launched();
        assertEquals(2, storage.scanAllAccounts().size());
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void lastModifiedUsesLambdasUtcOffsetForm() {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage,
                Clock.fixed(Instant.parse("2026-10-20T20:11:30.987Z"), ZoneOffset.UTC), 4, 8, false, 15);
        assertEquals("2026-10-20T20:11:30+0000", put(1).lastModified());
    }

    private ProvisionedConcurrencyPool.Status get() {
        return pool.get(REGION, "example", "live", ACCOUNT);
    }

    private Environment launched() throws Exception {
        Environment environment = launcher.launched.poll(5, TimeUnit.SECONDS);
        assertNotNull(environment);
        return environment;
    }

    private void ready() {
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "READY".equals(get().status()));
    }

    /** A pool that starts at most {@code maxEnvironments} for each function, with room for four per function. */
    private void limitEnvironments(int maxEnvironments, LambdaConcurrencyLimiter limiter) {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage, Clock.systemUTC(), 4, 0, false, 15,
                limiter, Executors.newSingleThreadScheduledExecutor(), DeadlineWaits.SYSTEM, maxEnvironments, null);
    }

    /** A pool whose environments start in the background, once a launch of another service, which is going on, is over. */
    private CountDownLatch startInBackground(int maxEnvironments) throws InterruptedException {
        LaunchActivity activity = new LaunchActivity();
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage, Clock.systemUTC(), 4, 0, false, 15,
                new LambdaConcurrencyLimiter(), Executors.newSingleThreadScheduledExecutor(), DeadlineWaits.SYSTEM,
                maxEnvironments, new BackgroundLaunches(activity, System::nanoTime, 8));
        CountDownLatch launching = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> activity.track(() -> {
            launching.countDown();
            return assertDoesNotThrow(() -> over.await(30, TimeUnit.SECONDS));
        }));
        assertTrue(launching.await(5, TimeUnit.SECONDS));
        return over;
    }

    @Test
    void inTheBackgroundAConfigurationIsReadyAtOnceAndItsEnvironmentsStartAfterOtherLaunches() throws Exception {
        CountDownLatch otherLaunch = startInBackground(Integer.MAX_VALUE);

        assertCapacity("READY", 20, 20, put(20));
        assertCapacity("READY", 20, 20, get());
        assertNull(pool.acquire(version, "live"), "a call starts an environment of its own meanwhile");
        assertNull(launcher.launched.poll(300, TimeUnit.MILLISECONDS), "the other launch goes first");

        otherLaunch.countDown();
        List<Environment> started = List.of(launched(), launched(), launched(), launched());
        assertCapacity("READY", 20, 20, get());
        started.forEach(environment -> environment.initialized.complete(null));
        await().atMost(Duration.ofSeconds(5)).until(() -> pool.acquire(version, "live") != null);
        assertCapacity("READY", 20, 19, get());
        assertEquals(4, launcher.starts.get(), "as many as a function has room for");
    }

    @Test
    void oneThatFailsInTheBackgroundIsNotStartedAgain() throws Exception {
        CountDownLatch otherLaunch = startInBackground(1);
        put(20);
        otherLaunch.countDown();
        launched().initialized.completeExceptionally(new IllegalStateException("broken"));
        await().atMost(Duration.ofSeconds(5)).until(() -> !pool.hasEnvironments(version));

        assertCapacity("READY", 20, 20, get());
        assertNull(launcher.launched.poll(300, TimeUnit.MILLISECONDS));
        assertNull(pool.acquire(version, "live"));

        pool.delete(REGION, "example", "live", ACCOUNT);
        put(20);
        launched().initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).until(() -> pool.acquire(version, "live") != null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeletionOrAStopEndsTheWaitInTheBackground(boolean stop) throws Exception {
        CountDownLatch otherLaunch = startInBackground(2);
        put(20);
        assertTrue(pool.hasEnvironments(version));

        if (stop) {
            pool.stopManagedContainers();
        } else {
            pool.delete(REGION, "example", "live", ACCOUNT);
        }

        await().atMost(Duration.ofSeconds(5)).until(() -> !pool.hasEnvironments(version));
        otherLaunch.countDown();
        assertNull(launcher.launched.poll(300, TimeUnit.MILLISECONDS));
        assertEquals(0, launcher.starts.get());
    }

    private static void assertCapacity(String status, int allocated, int available,
                                       ProvisionedConcurrencyPool.Status actual) {
        assertEquals(List.of(status, 20, allocated, available),
                List.of(actual.status(), actual.requested(), actual.allocated(), actual.available()));
    }

    @Test
    void aLimitStartsFewerEnvironmentsAndKeepsThePublishedNumber() throws Exception {
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        limitEnvironments(2, limiter);

        put(20);
        Environment first = launched();
        Environment second = launched();
        first.initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).until(() -> get().available() == 1);
        assertCapacity("IN_PROGRESS", 1, 1, get());
        second.initialized.complete(null);
        ready();

        assertCapacity("READY", 20, 20, get());
        assertEquals(980, limiter.unreservedCapacity(ACCOUNT, REGION));
        ContainerHandle busy = pool.acquire(version, "live");
        assertNotNull(busy);
        assertCapacity("READY", 20, 19, get());
        assertNotNull(pool.acquire(version, "live"));
        assertNull(pool.acquire(version, "live"), "the third call starts an environment of its own");
        assertCapacity("READY", 20, 18, get());
        assertTrue(pool.release(busy, false));
        assertCapacity("READY", 20, 19, get());
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void aLimitIsReadyOnlyOnceEveryEnvironmentItStartsCanBeTaken() throws Exception {
        limitEnvironments(2, new LambdaConcurrencyLimiter());
        readyOnlyOnceBothCanBeTaken(20);
    }

    @Test
    void withoutALimitTooItIsReadyOnlyOnceEveryEnvironmentCanBeTaken() throws Exception {
        readyOnlyOnceBothCanBeTaken(2);
    }

    /** Asks for {@code requested} environments, of which two start. */
    private void readyOnlyOnceBothCanBeTaken(int requested) throws Exception {
        put(requested);
        Environment first = launched();
        Environment second = launched();
        first.initializationGate = new CompletableFuture<>();
        second.initializationGate = new CompletableFuture<>();
        try {
            first.initialized.complete(null);
            second.initialized.complete(null);
            first.initializationGate.complete(null);
            polled(Duration.ofSeconds(5)).until(() -> get().available() > 0);
            assertEquals("IN_PROGRESS", get().status(),
                    "The parked initializer has not admitted the second environment, which no call can take yet");
            assertNotNull(pool.acquire(version, "live"));
            assertNull(pool.acquire(version, "live"));
            second.initializationGate.complete(null);
            ready();
            assertEquals(requested, get().allocated());
            assertEquals(requested - 1, get().available());
            assertNotNull(pool.acquire(version, "live"));
            assertNull(pool.acquire(version, "live"));
        } finally {
            first.initializationGate.complete(null);
            second.initializationGate.complete(null);
        }
    }

    @Test
    void withALimitOfNoneNothingStartsAndEachConfigurationIsReady() {
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        limitEnvironments(0, limiter);

        put(20);

        assertCapacity("READY", 20, 20, get());
        assertCapacity("READY", 20, 20, pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst().status());
        assertNull(pool.acquire(version, "live"));
        assertEquals(980, limiter.unreservedCapacity(ACCOUNT, REGION));
        assertEquals(0, launcher.starts.get());
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertEquals(1000, limiter.unreservedCapacity(ACCOUNT, REGION));
    }

    /** The alias that comes second has none until the other gives the environment up, and is READY all the time. */
    @Test
    void theAliasesOfAFunctionShareItsLimit() throws Exception {
        limitEnvironments(1, new LambdaConcurrencyLimiter());
        LambdaFunction next = function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "next", "2", Map.of());
        put(20);
        launched().initialized.complete(null);
        ready();

        pool.put(REGION, "example", "next", 20, ACCOUNT);
        assertCapacity("READY", 20, 20, pool.get(REGION, "example", "next", ACCOUNT));
        assertNull(pool.acquire(next, "next"));
        assertEquals(1, launcher.starts.get());

        pool.delete(REGION, "example", "live", ACCOUNT);
        Environment freed = launched();
        assertCapacity("READY", 20, 20, pool.get(REGION, "example", "next", ACCOUNT));
        freed.initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).until(() -> pool.acquire(next, "next") != null);
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void anEnvironmentWithinTheLimitThatFailsToInitializeFailsTheConfiguration() throws Exception {
        limitEnvironments(1, new LambdaConcurrencyLimiter());
        put(20);

        launched().initialized.completeExceptionally(new IllegalStateException("broken"));

        await().atMost(Duration.ofSeconds(5)).until(() -> "FAILED".equals(get().status()));
        assertCapacity("FAILED", 0, 0, get());
    }

    @ParameterizedTest
    @CsvSource({",2147483647", "0,0", "3,3", "-1,2147483647"})
    void onlyALimitOfZeroOrMoreHolds(Integer configured, int expected) {
        EmulatorConfig config = drainConfig(15);
        when(config.services().lambda().maxProvisionedEnvironments())
                .thenReturn(configured == null ? OptionalInt.empty() : OptionalInt.of(configured));

        assertEquals(expected, ProvisionedConcurrencyPool.resolveMaxEnvironments(config));
    }

    @Test
    void listingReportsCurrentCapacityAndRemovesDeletedConfigurations() throws Exception {
        put(1);
        Environment environment = launched();
        assertEquals(get(), pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst().status());
        environment.initialized.complete(null);
        ready();
        ContainerHandle leased = pool.acquire(version, "live");
        assertNotNull(leased);
        ProvisionedConcurrencyPool.ListedConfiguration entry =
                pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst();
        assertEquals(AwsArnUtils.Arn.of("lambda", REGION, ACCOUNT, "function:example:live").toString(),
                entry.functionArn());
        assertEquals(get(), entry.status());
        assertEquals(1, entry.status().allocated());
        assertEquals(0, entry.status().available());
        assertTrue(pool.release(leased, false));
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertTrue(pool.list(REGION, "example", ACCOUNT, null, null).items().isEmpty());
    }

    @Test
    void aDockerHiccupLaunchingOneEnvironmentIsRetriedAndTheAllocationBecomesReady() throws Exception {
        launcher.transientLaunchFailures.set(2);
        put(1);
        launched().initialized.complete(null);
        ready();
        assertEquals("", get().reason() == null ? "" : get().reason());
        assertEquals(1, launcher.starts.get(), "the two hiccups never produced an environment");
    }

    @Test
    void aDockerHiccupWhoseFailedContainerWasKeptIsNotRetried() throws Exception {
        // One hiccup, which a retry would cure, but the launcher could not remove the failed container: a second
        // attempt would start a duplicate environment beside it, so the allocation fails after a single launch.
        launcher.transientLaunchFailures.set(1);
        launcher.failedLaunchesKeepTheirContainer = true;
        put(1);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(1, launcher.launchCalls.get(), "a retry would launch beside the container that was kept");
        assertEquals(0, launcher.starts.get());
    }

    @Test
    void aLaunchFailureNoRetryCuresStillFailsTheAllocation() throws Exception {
        launcher.transientLaunchFailures.set(0);
        launcher.launchGate = CompletableFuture.failedFuture(new IllegalStateException("image missing"));
        put(1);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(1, launcher.starts.get());
    }

    // Catches: an allocation that fails for want of a port or of Docker budget while an idle on-demand environment is
    // over the warm pool's limit; or one that costs another function an environment within it.
    @ParameterizedTest
    @CsvSource({"5,true", "5,false", "4,true"})
    void aFullLimitTakesAnIdleEnvironmentFromOverTheWarmPoolsLimitAlone(int idle, boolean noPort) throws Exception {
        LambdaRuntimeLauncher onDemand = mock(LambdaRuntimeLauncher.class);
        when(onDemand.launch(any())).thenAnswer(launch -> {
            String name = launch.<LambdaFunction>getArgument(0).getFunctionName();
            return new ContainerHandle(name, name, null, ContainerState.COLD);
        });
        List<String> stopped = new CopyOnWriteArrayList<>();
        doAnswer(stop -> stopped.add(stop.<ContainerHandle>getArgument(0).getFunctionName())).when(onDemand).stop(any());
        EmulatorConfig config = drainConfig(15);
        when(config.services().lambda().warmPoolMaxTotal()).thenReturn(4);
        when(config.services().lambda().preInitializedFunctions()).thenReturn(Optional.empty());
        MovingClock clock = new MovingClock();
        WarmPool warmPool = new WarmPool(onDemand, config, clock, pool);
        warmPool.starts = new LaunchActivity();
        CountDownLatch otherLaunch = new CountDownLatch(1);
        CountDownLatch launching = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> warmPool.starts.track(() -> {
            launching.countDown();
            return assertDoesNotThrow(() -> otherLaunch.await(20, TimeUnit.SECONDS));
        }));
        assertTrue(launching.await(5, TimeUnit.SECONDS));
        for (int i = 1; i <= idle; i++) {
            warmPool.release(warmPool.acquire(LambdaFunctionTestFixtures.function(ACCOUNT, REGION, "idle-" + i, "1")));
            clock.advance(Duration.ofMillis(1));
        }
        launcher.fullLimit = () -> !stopped.isEmpty() ? null : noPort
                ? new RuntimeApiPortsExhaustedException("no free ports") : new DockerCapacityExceededException("lambda", idle);

        put(1);

        if (idle > 4) {
            launched().initialized.complete(null);
            ready();
            assertEquals(List.of("idle-1"), stopped);
        } else {
            await().atMost(Duration.ofSeconds(5)).until(() -> "FAILED".equals(get().status()));
            assertEquals(List.of(), stopped);
            assertEquals(1, launcher.launchCalls.get());
        }
        otherLaunch.countDown();
        warmPool.shutdown();
    }

    @Test
    void aRuntimeThatExitsAtOnceIsReplacedOnceAndTheAllocationBecomesReady() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.completeExceptionally(new IllegalStateException("Lambda runtime exited: 1"));

        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();

        assertEquals(2, launcher.starts.get());
        assertEquals(1, get().allocated());
        assertTrue(first.stops.get() >= 1, "the environment whose runtime exited is stopped");
        assertEquals(0, replacement.stops.get());
        assertEquals(1, pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst().status().allocated());
    }

    @Test
    void anEnvironmentWhoseRuntimeKeepsExitingAtOnceFailsAfterTwoRelaunches() throws Exception {
        put(1);
        for (int attempt = 0; attempt < 3; attempt++) {
            launched().initialized.completeExceptionally(new IllegalStateException("Lambda runtime exited: 1"));
        }

        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(3, launcher.starts.get(), "the first launch and two relaunches");
        assertTrue(get().reason().contains("Lambda runtime exited: 1"), get().reason());
    }

    @Test
    void aRuntimeThatExitsAfterTheEarlyWindowStillFailsAtOnce() throws Exception {
        pool.shutdown();
        MovingClock moving = new MovingClock();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage, moving, 4, 8, false, 15);
        put(1);
        Environment first = launched();
        // The pool reads the start time before it waits for the initialization; the window runs from there.
        verify(first.runtime, timeout(5000)).awaitInitialization(anyLong());
        moving.advance(Duration.ofMillis(ProvisionedConcurrencyPool.EARLY_EXIT_WINDOW_MS + 1));
        first.initialized.completeExceptionally(new IllegalStateException("Lambda runtime exited: 1"));

        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(1, launcher.starts.get(), "a function that ran first and then crashed is not launched again");
    }

    @Test
    void aFailureThatIsNotARuntimeExitIsNotRelaunched() throws Exception {
        put(1);
        launched().initialized.completeExceptionally(new IllegalStateException("handler init timed out"));

        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(1, launcher.starts.get());
    }

    /** A clock a test moves by hand. */
    private static final class MovingClock extends Clock {
        private final long base = System.currentTimeMillis();
        private final AtomicLong offsetMs = new AtomicLong();

        void advance(Duration by) {
            offsetMs.addAndGet(by.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(base + offsetMs.get());
        }
    }

    @Test
    void listingKeepsFailedInitializationVisible() throws Exception {
        put(1);
        launched().initialized.completeExceptionally(new IllegalStateException("initialization failed"));
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(get(), pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst().status());
    }

    // Catches: provisioned concurrency starting environments, which run the function's init code, for a function whose
    // environment key cannot decrypt its variables.
    @Test
    void anAllocationWhoseEnvironmentKeyIsRefusedStartsNothingAndFailsWithTheRefusal() {
        LambdaEnvironmentKeyAuthorizer keys = mock(LambdaEnvironmentKeyAuthorizer.class);
        when(keys.invocationRefusal(any())).thenReturn(Optional.of(
                new AwsException("KMSDisabledException", "the key is disabled", 502)));
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(new EnvironmentKeyCheckedLauncher(launcher, keys), functions, aliases,
                storage, Clock.systemUTC(), 4, 8, false, 15);

        put(1);

        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertEquals(0, launcher.launchCalls.get(), "the key was refused, so nothing may start");
        assertEquals("Execution environment initialization failed: KMSDisabledException: the key is disabled",
                get().reason());
        assertNull(pool.acquire(version, "live"));
    }

    @Test
    void listingSeparatesAccountsRegionsAndPartitions() throws Exception {
        for (String region : List.of(REGION, "cn-north-1")) {
            for (String account : List.of(ACCOUNT, "222222222222")) {
                function(account, region, "$LATEST");
                function(account, region, "1");
                alias(account, region, "live", "1", Map.of());
                pool.put(region, "example", "live", 1, account);
                launched().initialized.complete(null);
            }
        }
        for (String region : List.of(REGION, "cn-north-1")) {
            for (String account : List.of(ACCOUNT, "222222222222")) {
                List<ProvisionedConcurrencyPool.ListedConfiguration> entries =
                        pool.list(region, "example", account, null, null).items();
                assertEquals(1, entries.size());
                assertEquals(AwsArnUtils.Arn.of("lambda", region, account, "function:example:live").toString(),
                        entries.getFirst().functionArn());
            }
        }
    }

    @Test
    void listingPagesByQualifierAndRefusesForeignMarkers() throws Exception {
        put(1);
        launched().initialized.complete(null);
        function(ACCOUNT, REGION, "2");
        pool.put(REGION, "example", "2", 1, ACCOUNT);
        launched().initialized.complete(null);
        PaginatedResult<ProvisionedConcurrencyPool.ListedConfiguration> first =
                pool.list(REGION, "example", ACCOUNT, "1", null);
        assertEquals(1, first.items().size());
        assertTrue(first.items().getFirst().functionArn().endsWith(":2"));
        assertNotNull(first.nextToken());
        pool.delete(REGION, "example", "2", ACCOUNT);
        PaginatedResult<ProvisionedConcurrencyPool.ListedConfiguration> last =
                pool.list(REGION, "example", ACCOUNT, "1", first.nextToken());
        assertEquals(1, last.items().size());
        assertTrue(last.items().getFirst().functionArn().endsWith(":live"));
        assertNull(last.nextToken());
        assertThrows(AwsException.class, () -> pool.list(REGION, "example", ACCOUNT, "1", "fabricated"));
        function("222222222222", REGION, "$LATEST");
        function(ACCOUNT, "us-west-2", "$LATEST");
        functions.save(REGION, LambdaFunctionTestFixtures.function(ACCOUNT, REGION, "other", "$LATEST"));
        assertThrows(AwsException.class,
                () -> pool.list(REGION, "example", "222222222222", "1", first.nextToken()));
        assertThrows(AwsException.class,
                () -> pool.list("us-west-2", "example", ACCOUNT, "1", first.nextToken()));
        assertThrows(AwsException.class,
                () -> pool.list(REGION, "other", ACCOUNT, "1", first.nextToken()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "51", "-1", "one"})
    void listingRejectsInvalidPageSizes(String maxItems) {
        assertThrows(AwsException.class, () -> pool.list(REGION, "example", ACCOUNT, maxItems, null));
        assertEquals(0, launcher.starts.get());
    }

    @Test
    void initializationThenExactQualifierReuseDoesNotInvokeHandler() throws Exception {
        assertEquals("IN_PROGRESS", put(1).status());
        Environment first = launched();
        assertEquals("IN_PROGRESS", get().status());
        assertEquals(0, get().allocated());
        assertNull(pool.acquire(version, "live"));
        first.initialized.complete(null);
        ready();
        assertEquals(1, get().allocated());
        assertEquals(1, get().available());
        assertNull(pool.acquire(version, null));
        assertNull(pool.acquire(version, "1"));
        assertNull(pool.acquire(version, "other"));
        assertNull(pool.acquire(function("222222222222", REGION, "1"), "live"));
        assertNull(pool.acquire(function(ACCOUNT, "eu-west-1", "1"), "live"));
        assertSame(first.handle, pool.acquire(version, "live"));
        assertEquals(0, get().available());
        assertTrue(pool.release(first.handle, false));
        assertSame(first.handle, pool.acquire(version, "live"));
        assertTrue(pool.release(first.handle, false));
        verify(first.runtime, never()).enqueue(any());
        assertEquals(1, launcher.starts.get());
    }

    @Test
    void repeatedPutPreservesTheCurrentAllocation() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        String modified = get().lastModified();
        assertEquals("READY", put(1).status());
        assertEquals(modified, get().lastModified());
        assertEquals(1, launcher.starts.get());
    }

    @Test
    void replacingCapacityDefersAUsedEnvironmentUntilRelease() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        replacementTarget(false);
        put(2);
        assertEquals(0, first.stops.get());
        assertEquals(ContainerState.BUSY, first.handle.getState());
        assertTrue(pool.release(first.handle, false));
        assertEquals(1, first.stops.get());
    }

    // Catches: a scaling policy under load that stops the environments the function has before it starts more.
    @Test
    void aHigherNumberKeepsTheEnvironmentsThatAreThere() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));

        put(3);
        List<Environment> added = List.of(launched(), launched());
        assertStatus("IN_PROGRESS", 3, 1, 0);
        added.forEach(environment -> environment.initialized.complete(null));
        awaitAvailable(2);

        assertStatus("READY", 3, 3, 2);
        assertTrue(pool.release(first.handle, false));
        assertStatus("READY", 3, 3, 3);
        assertEquals(0, first.stops.get());
        assertEquals(3, launcher.starts.get());
    }

    @Test
    void aLowerNumberStopsIdleEnvironmentsAtOnceAndUsedOnesAfterTheirCalls() throws Exception {
        put(3);
        List<Environment> environments = List.of(launched(), launched(), launched());
        environments.forEach(environment -> environment.initialized.complete(null));
        awaitAvailable(3);
        ContainerHandle used = pool.acquire(version, "live");
        ContainerHandle alsoUsed = pool.acquire(version, "live");

        put(1);
        assertStatus("READY", 1, 1, 0);
        assertEquals(1, stops(environments));
        assertTrue(pool.release(used, false));
        assertEquals(2, stops(environments));
        assertTrue(pool.release(alsoUsed, false));

        assertStatus("READY", 1, 1, 1);
        assertEquals(2, stops(environments));
        assertEquals(3, launcher.starts.get());
    }

    @Test
    void aNumberLoweredWhileEnvironmentsStartKeepsAsManyAsItAsksFor() throws Exception {
        put(3);
        List<Environment> environments = List.of(launched(), launched(), launched());

        put(1);
        environments.getFirst().initialized.complete(null);
        awaitAvailable(1);
        environments.forEach(environment -> environment.initialized.complete(null));
        await().atMost(Duration.ofSeconds(5)).until(() -> stops(environments) == 2);

        assertEquals(0, environments.getFirst().stops.get());
        assertStatus("READY", 1, 1, 1);
        assertEquals(3, launcher.starts.get());
    }

    /** A target of Application Auto Scaling raises the number to its minimum capacity when it is registered. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aScalingTargetRaisesTheNumberAndStartsNoMoreThanTheLimit(int limit) throws Exception {
        limitEnvironments(limit, new LambdaConcurrencyLimiter());
        put(1);
        if (limit > 0) {
            launched().initialized.complete(null);
        }
        awaitAvailable(1);
        ready();

        new LambdaCapacityAdjuster(pool, new RegionResolver(REGION, ACCOUNT))
                .setCapacity("function:example:live", 10, REGION);

        assertStatus("READY", 10, 10, 10);
        assertNull(launcher.launched.poll(300, TimeUnit.MILLISECONDS));
        assertEquals(limit, launcher.starts.get());
    }

    /**
     * Calls that name the alias and find its environment busy start one of their own, and none of these ever starts here. The
     * alias's one serves them all, one after the other. A call that names no alias doesn't get it.
     */
    @Test
    void callsThatFindTheirEnvironmentBusyTakeItOnceItIsFree() throws Exception {
        put(1);
        Environment provisioned = launched();
        provisioned.initialized.complete(null);
        awaitAvailable(1);
        WarmPool onDemand = onDemandPool();
        ContainerHandle busy = onDemand.acquireProvisioned(version, "live");
        assertNull(onDemand.acquireProvisioned(version, "live"));

        CompletableFuture<ContainerHandle> unqualified = waitingCall(onDemand, "1");
        CompletableFuture<ContainerHandle> second = waitingCall(onDemand, "live");
        CompletableFuture<ContainerHandle> third = waitingCall(onDemand, "live");
        onDemand.release(busy);
        assertSame(provisioned.handle, second.get(5, TimeUnit.SECONDS));
        assertEquals(ContainerState.BUSY, provisioned.handle.getState());
        assertStatus("READY", 1, 1, 0);
        assertFalse(third.isDone());

        onDemand.release(provisioned.handle);
        assertSame(provisioned.handle, third.get(5, TimeUnit.SECONDS));
        onDemand.release(provisioned.handle);
        assertStatus("READY", 1, 1, 1);
        assertFalse(unqualified.isDone());
        assertEquals(0, provisioned.stops.get());
    }

    @Test
    void aCallTakesTheProvisionedEnvironmentThatIsReadyBeforeItsOwn() throws Exception {
        put(1);
        Environment provisioned = launched();
        WarmPool onDemand = onDemandPool();
        CompletableFuture<ContainerHandle> call = waitingCall(onDemand, "live");

        provisioned.initialized.complete(null);

        assertSame(provisioned.handle, call.get(5, TimeUnit.SECONDS));
        assertStatus("READY", 1, 1, 0);
        onDemand.release(provisioned.handle);
        assertStatus("READY", 1, 1, 1);
    }

    /** The environments that calls start on demand, none of which starts before the test ends. */
    private WarmPool onDemandPool() {
        EmulatorConfig config = drainConfig(15);
        when(config.services().lambda().preInitializedFunctions()).thenReturn(Optional.empty());
        LambdaRuntimeLauncher never = mock(LambdaRuntimeLauncher.class);
        when(never.launch(any())).thenAnswer(call -> {
            onDemandStarts.release();
            assertTrue(ended.await(30, TimeUnit.SECONDS));
            throw new IllegalStateException("the test has ended");
        });
        return new WarmPool(never, config, Clock.systemUTC(), pool);
    }

    private CompletableFuture<ContainerHandle> waitingCall(WarmPool onDemand, String qualifier) throws InterruptedException {
        CompletableFuture<ContainerHandle> call = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                call.complete(onDemand.acquire(version, qualifier));
            } catch (Throwable failure) {
                call.completeExceptionally(failure);
            }
        });
        assertTrue(onDemandStarts.tryAcquire(5, TimeUnit.SECONDS));
        return call;
    }

    private void assertStatus(String status, int requested, int allocated, int available) {
        ProvisionedConcurrencyPool.Status actual = get();
        assertEquals(List.of(status, requested, allocated, available),
                List.of(actual.status(), actual.requested(), actual.allocated(), actual.available()));
    }

    private static int stops(List<Environment> environments) {
        return environments.stream().mapToInt(environment -> environment.stops.get()).sum();
    }

    // Catches: the idle warm-pool total (128 by default) capping provisioned concurrency again, which
    // AWS bounds only by reserved and regional concurrency.
    @Test
    @SuppressWarnings("unchecked")
    void theWarmPoolTotalDoesNotBoundProvisionedConcurrency() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().lambda().warmPoolMaxTotal()).thenReturn(1);
        when(config.services().lambda().warmPoolMaxPerFunction()).thenReturn(Optional.of(4));
        when(config.services().lambda().containerDrainTimeoutSeconds()).thenReturn(15);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(eq("lambda"), eq("lambda-provisioned-concurrency.json"), any(TypeReference.class)))
                .thenReturn(storage);
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storageFactory, config, Clock.systemUTC());

        assertEquals(2, put(2).requested());
    }

    @ParameterizedTest
    @CsvSource({"1,0,false", "4,1,false", "4,1,true"})
    void retiredLeasesStillCountAgainstContainerCeilings(int perFunction, int total,
                                                       boolean differentAccount) throws Exception {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage,
                Clock.systemUTC(), perFunction, total, false, 15);
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        String account = replacementTarget(differentAccount);
        pool.put(REGION, "example", "live", 1, account);
        assertNull(launcher.launched.poll(100, TimeUnit.MILLISECONDS));
        assertEquals(0, first.stops.get());

        assertTrue(pool.release(first.handle, false));
        pool.reconcile();
        Environment replacement = launched();
        replacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "READY".equals(pool.get(REGION, "example", "live", account).status()));
        assertEquals(1, first.stops.get());
        assertEquals(2, launcher.starts.get());
    }

    @ParameterizedTest
    @CsvSource({"1,0,false", "4,1,false", "4,1,true"})
    void retiredLaunchesStillCountAgainstContainerCeilings(int perFunction, int total,
                                                         boolean differentAccount) throws Exception {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage,
                Clock.systemUTC(), perFunction, total, false, 15);
        launcher.launchGate = new CompletableFuture<>();
        put(1);
        Environment first = launched();
        String account = replacementTarget(differentAccount);
        pool.put(REGION, "example", "live", 1, account);
        assertNull(launcher.launched.poll(100, TimeUnit.MILLISECONDS));

        launcher.launchGate.complete(null);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> first.stops.get() == 1);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    pool.reconcile();
                    return launcher.starts.get() == 2;
                });
        Environment replacement = launched();
        replacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "READY".equals(pool.get(REGION, "example", "live", account).status()));
        assertEquals(2, launcher.starts.get());
    }

    private String replacementTarget(boolean differentAccount) {
        String account = differentAccount ? "222222222222" : ACCOUNT;
        if (differentAccount) {
            function(account, REGION, "$LATEST");
            pool.delete(REGION, "example", "live", ACCOUNT);
        }
        function(account, REGION, "2");
        alias(account, REGION, "live", "2", Map.of());
        return account;
    }

    @Test
    void deletingCapacityDefersAUsedEnvironmentUntilRelease() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertEquals(0, first.stops.get());
        assertTrue(pool.hasEnvironments(version));
        assertThrows(AwsException.class, this::get);
        assertTrue(pool.release(first.handle, false));
        assertEquals(1, first.stops.get());
        assertFalse(pool.hasEnvironments(version));
    }

    @Test
    void synchronousReconciliationFailureReachesTheCaller() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        IllegalStateException failure = new IllegalStateException("readiness lookup failed");
        when(first.runtime.isInitialized()).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, this::get));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provisioningRechecksFunctionAndReservationAfterTheirMutation(boolean deleted) throws Exception {
        LambdaFunction latest = functions.getForAccount(ACCOUNT, REGION, "example").orElseThrow();
        AtomicReference<Thread> requester = new AtomicReference<>();
        CompletableFuture<ProvisionedConcurrencyPool.Status> request;
        try (ExecutorService tasks = Executors.newSingleThreadExecutor()) {
            synchronized (functions.lockForConcurrencyOp(latest.getFunctionArn())) {
                request = CompletableFuture.supplyAsync(() -> {
                    requester.set(Thread.currentThread());
                    return put(2);
                }, tasks);
                awaitBlockedOrDone(requester, request);
                assertFalse(request.isDone());
                if (deleted) {
                    functionStorage.deleteForAccount(ACCOUNT, "lambda::" + REGION + "::example::$LATEST");
                } else {
                    latest.setReservedConcurrentExecutions(1);
                    functions.saveForAccount(ACCOUNT, REGION, latest);
                }
            }
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> request.get(5, TimeUnit.SECONDS));
            AwsException error = assertInstanceOf(AwsException.class, failure.getCause());
            assertEquals(deleted ? "ResourceNotFoundException" : "InvalidParameterValueException",
                    error.getErrorCode());
            assertTrue(storage.scanAllAccounts().isEmpty());
            assertEquals(0, launcher.starts.get());
        }
    }

    @Test
    void deleteDuringInitializationStopsOnceAndNeverRestoresReady() throws Exception {
        put(1);
        Environment first = launched();
        pool.delete(REGION, "example", "live", ACCOUNT);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> first.stops.get() == 1);
        first.initialized.complete(null);
        AwsException missing = assertThrows(AwsException.class, this::get);
        assertEquals("ProvisionedConcurrencyConfigNotFoundException", missing.getErrorCode());
        pool.reconcile();
        assertEquals(1, launcher.starts.get());
        assertEquals(1, first.stops.get());
    }

    @Test
    void deleteBeforeLaunchReturnsStopsTheLateHandle() throws Exception {
        launcher.launchGate = new CompletableFuture<>();
        put(1);
        Environment first = launched();
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertTrue(pool.hasEnvironments(version));
        launcher.launchGate.complete(null);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> first.stops.get() == 1);
        await().atMost(Duration.ofSeconds(5)).until(() -> !pool.hasEnvironments(version));
        assertThrows(AwsException.class, this::get);
    }

    // Catches: a provisioned environment of a closed account that keeps running or is started again, a removal that
    // failed and is not tried again, and another account's environment that goes with them.
    @Test
    void aPurgeStopsTheAccountsEnvironmentsAndFailsWhileOneStays() throws Exception {
        put(1);
        Environment owned = launched();
        owned.initialized.complete(null);
        ready();
        function("222222222222", REGION, "$LATEST");
        function("222222222222", REGION, "1");
        alias("222222222222", REGION, "live", "1", Map.of());
        pool.put(REGION, "example", "live", 1, "222222222222");
        Environment other = launched();
        other.initialized.complete(null);
        assertSame(owned.handle, pool.acquire(version, "live"));
        launcher.stopFailures.set(1);

        assertThrows(IllegalStateException.class, () -> pool.purgeAccount(ACCOUNT));
        assertTrue(owned.alive);
        pool.purgeAccount(ACCOUNT);
        assertFalse(owned.alive);
        assertTrue(pool.release(owned.handle, false));
        pool.reconcile();

        assertEquals(2, owned.stops.get());
        assertEquals(2, launcher.starts.get());
        assertTrue(other.alive);
        assertEquals(2, storage.scanAllAccounts().size(), "the records are deleted later");
    }

    // Catches: a purge that ends while an environment of the account is still starting, and one that lets it stay.
    @Test
    void aPurgeFailsUntilAnEnvironmentThatWasStartingIsStopped() throws Exception {
        launcher.launchGate = new CompletableFuture<>();
        put(1);
        Environment late = launched();

        assertThrows(IllegalStateException.class, () -> pool.purgeAccount(ACCOUNT));
        launcher.launchGate.complete(null);

        await().atMost(Duration.ofSeconds(5)).until(() -> !pool.hasEnvironments(version));
        assertEquals(1, late.stops.get());
        pool.purgeAccount(ACCOUNT);
        assertEquals(1, launcher.starts.get());
    }

    @Test
    void failedStopRemainsOwnedAfterDeleteCommits() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        launcher.stopFailures.set(1);
        assertDoesNotThrow(() -> pool.delete(REGION, "example", "live", ACCOUNT));
        assertEquals("ProvisionedConcurrencyConfigNotFoundException",
                assertThrows(AwsException.class, this::get).getErrorCode());
        assertTrue(first.alive);
        pool.reconcileSafely();
        assertFalse(first.alive);
        assertEquals(2, first.stops.get());
        assertDoesNotThrow(() -> pool.delete(REGION, "example", "live", ACCOUNT));
    }

    @Test
    void replacingCapacityCommitsAndWaitsForCleanupBeforeInitializing() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        launcher.stopFailures.set(2);
        replacementTarget(false);

        assertEquals("IN_PROGRESS", assertDoesNotThrow(() -> put(2)).status());
        assertTrue(first.alive);
        assertEquals(1, launcher.starts.get());
        assertEquals("IN_PROGRESS", get().status());
        assertEquals(0, get().allocated());
        assertEquals(2, get().requested());
        assertEquals("ResourceConflictException",
                assertThrows(ProvisionedAllocationRetiringException.class, () -> put(2)).getErrorCode());

        pool.reconcileSafely();
        assertTrue(first.alive);
        assertEquals(1, launcher.starts.get());

        pool.reconcileSafely();
        assertFalse(first.alive);
        Environment second = launched();
        Environment third = launched();
        second.initialized.complete(null);
        third.initialized.complete(null);
        ready();
        assertEquals(3, first.stops.get());
        assertEquals(3, launcher.starts.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"configuration", "alias", "function"})
    void deletionCommitsWhileAnEarlierStopIsStillRunning(String scope) throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        first.faulted.set(true);
        first.stopGate = new CompletableFuture<>();
        CompletableFuture<ContainerHandle> discard = CompletableFuture.supplyAsync(() -> pool.acquire(version, "live"));
        try {
            assertSame(first, launcher.stopping.poll(2, TimeUnit.SECONDS));
            assertDoesNotThrow(() -> {
                switch (scope) {
                    case "configuration" -> pool.delete(REGION, "example", "live", ACCOUNT);
                    case "alias" -> pool.deleteQualifier(version, "live");
                    case "function" -> pool.deleteFunction(version);
                    default -> throw new AssertionError(scope);
                }
            });
            assertEquals("ProvisionedConcurrencyConfigNotFoundException",
                    assertThrows(AwsException.class, this::get).getErrorCode());
            assertEquals(1, first.stops.get(), "The admitted stopper retains exclusive ownership");
        } finally {
            first.stopGate.complete(null);
            assertNull(discard.get(5, TimeUnit.SECONDS));
        }
        assertFalse(first.alive);
        assertDoesNotThrow(() -> put(1));
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
    }

    @Test
    void releaseAfterAResetStoppedTheLeasedEnvironmentLeavesThePoolUsable() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        // A state reset while the invocation is in flight stops the leased environment and reopens the pool.
        pool.clear();
        assertFalse(first.alive);

        assertTrue(pool.release(first.handle, true), "the invocation returns its lease after the reset");

        assertEquals(1, first.stops.get(), "the environment the reset stopped is not stopped again");
        pool.deleteFunction(version);
        assertEquals(1, put(1).requested());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateReleaseCleansUpAfterFailedOrExpiredShutdown(boolean expiredDeadline) throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        int initialAttempts;
        if (expiredDeadline) {
            pool.stopManagedContainers(System.nanoTime() - 1);
            initialAttempts = 0;
        } else {
            launcher.stopFailures.set(1);
            pool.stopManagedContainers(System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
            initialAttempts = 1;
        }
        assertEquals(initialAttempts, first.stops.get());
        assertTrue(first.alive);
        assertTrue(pool.release(first.handle, false));
        assertFalse(first.alive);
        assertEquals(initialAttempts + 1, first.stops.get());
        assertFalse(pool.release(first.handle, false));
        pool.shutdown();
        assertEquals(initialAttempts + 1, first.stops.get(),
                "Repeated release and shutdown do not create another stop");
    }

    @Test
    void failedReleaseRetainsOwnedCleanupWithoutChangingCompletedInvocationDispatch() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        pool.delete(REGION, "example", "live", ACCOUNT);
        launcher.stopFailures.set(1);

        assertTrue(pool.release(first.handle, false));
        assertThrows(AwsException.class, this::get);

        // Release queues its own retry, which can complete before this thread observes the failed stop.
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> !first.alive);
        assertEquals(2, first.stops.get());

        pool.reconcileSafely();
        assertEquals(2, first.stops.get());
    }

    @Test
    void initializationFailureIsFailedAndExplicitPutCanRetry() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.completeExceptionally(new IllegalStateException("controlled init failure"));
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "FAILED".equals(get().status()));
        assertTrue(get().reason().contains("controlled init failure"));
        assertEquals(0, get().allocated());
        // The worker publishes FAILED before it stops the environment it gave up on, and a put is
        // refused until that stop has finished, so the retry is what the test waits for.
        await().atMost(Duration.ofSeconds(5)).ignoreExceptionsInstanceOf(AwsException.class)
                .until(() -> put(1) != null);
        assertEquals(1, first.stops.get());
        Environment second = launched();
        second.initialized.complete(null);
        ready();
        assertEquals(2, launcher.starts.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"function", "version", "alias"})
    void lookupFailuresPropagateWithoutRetiringReadyCapacity(String lookup) throws Exception {
        pool.shutdown();
        LambdaFunctionStore functionLookup = spy(functions);
        LambdaAliasStore aliasLookup = spy(aliases);
        pool = new ProvisionedConcurrencyPool(launcher, functionLookup, aliasLookup,
                storage, Clock.systemUTC(), 4, 8, false, 15);
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        IllegalStateException failure = new IllegalStateException("controlled lookup outage");
        switch (lookup) {
            case "function" -> doThrow(failure).when(functionLookup).getForAccount(ACCOUNT, REGION, "example");
            case "version" -> doThrow(failure).when(functionLookup).getForAccount(ACCOUNT, REGION, "example", "1");
            case "alias" -> doThrow(failure).when(aliasLookup).getForAccount(ACCOUNT, REGION, "example", "live");
            default -> throw new AssertionError(lookup);
        }
        assertSame(failure, assertThrows(IllegalStateException.class, () -> pool.acquire(version, "live")));
        if ("alias".equals(lookup)) {
            assertDoesNotThrow(pool::reconcile);
            assertDoesNotThrow(pool::reconcileSafely);
        } else {
            assertSame(failure, assertThrows(IllegalStateException.class, pool::reconcile));
            assertSame(failure, assertThrows(IllegalStateException.class, pool::reconcileSafely));
        }
        assertTrue(first.alive);
        assertEquals(0, first.stops.get());
        reset(functionLookup, aliasLookup);
        assertEquals("READY", get().status());
        assertSame(first.handle, pool.acquire(version, "live"));
        assertTrue(pool.release(first.handle, false));
    }

    @Test
    void scheduledReconciliationRetriesAfterLookupOutages() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        pool.shutdown();
        LambdaAliasStore aliasLookup = spy(aliases);
        doThrow(new IllegalStateException("controlled scheduler lookup outage"))
                .when(aliasLookup).getForAccount(ACCOUNT, REGION, "example", "live");
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliasLookup,
                storage, Clock.systemUTC(), 4, 8, false, 15, scheduler);
        pool.start();
        ArgumentCaptor<Runnable> repair = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(repair.capture(), eq(0L), eq(10L), eq(TimeUnit.SECONDS));
        repair.getValue().run();
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> verify(aliasLookup, times(1)).getForAccount(ACCOUNT, REGION, "example", "live"));
        repair.getValue().run();
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> verify(aliasLookup, times(2)).getForAccount(ACCOUNT, REGION, "example", "live"));
        doCallRealMethod().when(aliasLookup).getForAccount(ACCOUNT, REGION, "example", "live");
        repair.getValue().run();
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> !launcher.launched.isEmpty());
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
        assertEquals("READY", get().status());
        assertEquals(1, first.stops.get());
        pool.shutdown();
        verify(scheduler).shutdownNow();
    }

    @Test
    void failedLeaseTriggersReplacementWithoutAReadOrRepairTick() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        assertTrue(pool.release(first.handle, true));
        Environment replacement = launched();
        replacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> replacement.handle.getState() == ContainerState.WARM);
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void retiringBusyAliasReplenishesWhenItsLeaseReleasesCapacity() throws Exception {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, storage,
                Clock.systemUTC(), 1, 1, false, 15);
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "live", "2", Map.of());
        pool.reconcile();
        assertEquals(1, launcher.starts.get());

        assertTrue(pool.release(first.handle, false));
        Environment replacement = launched();
        replacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> replacement.handle.getState() == ContainerState.WARM);
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void aliasChangeSignalInitializesReplacementWithoutAReadOrRepairTick() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "live", "2", Map.of());
        pool.requestReconciliation();
        Environment replacement = launched();
        replacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> replacement.handle.getState() == ContainerState.WARM);
        assertEquals(1, first.stops.get());
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void failedEnvironmentIsReplacedAfterReady() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        first.alive = false;
        pool.reconcile();
        assertEquals("IN_PROGRESS", get().status());
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
        assertEquals(1, first.stops.get());
    }

    @Test
    void idleRuntimeFailureTriggersReplacementWithoutRepairTickOrRead() throws Exception {
        launcher.rejectHealthChecks = true;
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        first.faulted.set(true);
        first.runtimeFailure.complete(null);

        Environment replacement = launched();
        replacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> replacement.handle.getState() == ContainerState.WARM);
        assertEquals(1, first.stops.get());
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void runtimeFaultReplacesCapacityWithoutDockerHealthChecks() throws Exception {
        launcher.rejectHealthChecks = true;
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        assertSame(first.handle, pool.acquire(version, "live"));
        assertTrue(pool.release(first.handle, false));
        assertEquals("READY", put(1).status());
        first.faulted.set(true);

        pool.reconcile();
        assertEquals("IN_PROGRESS", get().status());
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
        assertSame(replacement.handle, pool.acquire(version, "live"));
        assertTrue(pool.release(replacement.handle, false));
        assertEquals(1, first.stops.get());
    }

    @Test
    void faultReplacementWaitsUntilTheOldEnvironmentCanBeRemoved() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        first.faulted.set(true);
        launcher.stopFailures.set(1);

        pool.reconcile();
        assertTrue(first.alive);
        assertEquals(1, launcher.starts.get());
        assertEquals("IN_PROGRESS", get().status());
        assertEquals(1, launcher.starts.get());

        pool.reconcileSafely();
        assertFalse(first.alive);
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
        assertEquals(2, first.stops.get());
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void targetChangeRefusesOldInitializedEnvironment() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "live", "2", Map.of());
        assertNull(pool.acquire(version, "live"));
        assertEquals("IN_PROGRESS", get().status());
        assertEquals(1, first.stops.get());
        pool.reconcile();
        Environment second = launched();
        second.initialized.complete(null);
        ready();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void movedAliasFreesItsOldVersionButRetainsItsReservedBudget(boolean previouslyFailed) throws Exception {
        LambdaFunction latest = functions.getForAccount(ACCOUNT, REGION, "example").orElseThrow();
        latest.setReservedConcurrentExecutions(2);
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        if (previouslyFailed) {
            alias(ACCOUNT, REGION, "live", "1", Map.of("2", 0.1));
            assertEquals("FAILED", get().status());
        }
        function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "live", "2", Map.of());

        pool.put(REGION, "example", "1", 1, ACCOUNT);
        assertEquals("2", storage.scanAllAccounts().stream()
                .filter(value -> "live".equals(value.qualifier())).findFirst().orElseThrow().version());
        assertEquals(1, first.stops.get());
        assertEquals(2, storage.scanAllAccounts().size());
        AwsException budget = assertThrows(AwsException.class,
                () -> pool.put(REGION, "example", "1", 2, ACCOUNT));
        assertEquals("InvalidParameterValueException", budget.getErrorCode());
        AwsException bothInvalid = assertThrows(AwsException.class,
                () -> pool.put(REGION, "example", "2", 1, ACCOUNT));
        assertEquals("InvalidParameterValueException", bothInvalid.getErrorCode());
        latest.setReservedConcurrentExecutions(3);
        AwsException conflict = assertThrows(AwsException.class,
                () -> pool.put(REGION, "example", "2", 1, ACCOUNT));
        assertEquals("Version is pointed by a Provisioned Concurrency alias", conflict.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"weighted", "latest"})
    void changedAliasRemainsReadableAndDeletable(String change) throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        alias(ACCOUNT, REGION, "live", "latest".equals(change) ? "$LATEST" : "1",
                "weighted".equals(change) ? Map.of("2", 0.1) : Map.of());
        assertEquals(1, get().requested());
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertTrue(storage.scanAllAccounts().isEmpty());
        assertEquals(1, first.stops.get());
    }

    @Test
    void aliasCannotMoveToLatestUntilItsProvisionedConfigurationIsDeleted() throws Exception {
        put(1);
        launched();
        AwsException error = assertThrows(AwsException.class,
                () -> pool.validateAliasUpdate(version, "live", "$LATEST"));
        assertEquals("Provisioned Concurrency Configs cannot be applied to unpublished function versions.",
                error.getMessage());
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "2"));
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "$LATEST"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredAliasRejectsUnsupportedTargetBeforeMutation(boolean durable) throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        LambdaFunction target = function(ACCOUNT, REGION, "2");
        if (durable) {
            target.setDurableExecutionTimeout(60);
        } else {
            target.setHotReloadHostPath("/tmp/unsupported-target");
        }
        functions.saveForAccount(ACCOUNT, REGION, target);

        AwsException error = assertThrows(AwsException.class,
                () -> pool.validateAliasUpdate(version, "live", "2"));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals("1", aliases.getForAccount(ACCOUNT, REGION, "example", "live")
                .orElseThrow().getFunctionVersion());
        assertEquals("1", storage.scanAllAccounts().getFirst().version());
        assertEquals(0, first.stops.get());
        assertEquals(1, launcher.starts.get());
        pool.delete(REGION, "example", "live", ACCOUNT);
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "2"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unsupportedRetargetPreservesPriorAllocationUntilTargetIsEligible(boolean durable) throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        LambdaFunction target = function(ACCOUNT, REGION, "2");
        if (durable) {
            target.setDurableExecutionTimeout(60);
        } else {
            target.setHotReloadHostPath("/tmp/unsupported-target");
        }
        functions.saveForAccount(ACCOUNT, REGION, target);
        alias(ACCOUNT, REGION, "live", "2", Map.of());

        assertDoesNotThrow(pool::reconcile);
        assertEquals("1", storage.scanAllAccounts().getFirst().version());
        assertEquals(0, first.stops.get());
        assertEquals(1, launcher.starts.get());
        target.setDurableExecutionTimeout(null);
        target.setHotReloadHostPath(null);
        functions.saveForAccount(ACCOUNT, REGION, target);
        pool.reconcile();
        pool.reconcile();
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
        assertEquals("2", storage.scanAllAccounts().getFirst().version());
        assertEquals(1, first.stops.get());
        assertEquals(2, launcher.starts.get());
    }

    @Test
    void aliasRetargetStorageFailurePreservesThePriorAllocation() throws Exception {
        AccountAwareStorageBackend<ProvisionedConcurrencyPool.Configuration> backend = spy(storage);
        pool.closeExecutors();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, backend,
                Clock.systemUTC(), 4, 8, false, 15);
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "live", "2", Map.of());
        IllegalStateException failure = new IllegalStateException("controlled alias write failure");
        doThrow(failure).when(backend).putForAccount(eq(ACCOUNT), any(), any());
        assertEquals("READY", get().status());
        assertEquals("1", storage.scanAllAccounts().getFirst().version());
        assertEquals(0, first.stops.get());
        doCallRealMethod().when(backend).putForAccount(eq(ACCOUNT), any(), any());
        assertEquals("IN_PROGRESS", get().status());
        assertEquals("2", storage.scanAllAccounts().getFirst().version());
        assertEquals(1, first.stops.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"storage", "hotReload", "durable"})
    void failedAliasRefreshDoesNotBlockOtherAccountsAndRecovers(String failureKind) throws Exception {
        AccountAwareStorageBackend<ProvisionedConcurrencyPool.Configuration> backend = spy(storage);
        pool.closeExecutors();
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, backend,
                Clock.systemUTC(), 4, 8, false, 15);
        put(1);
        Environment original = launched();
        original.initialized.complete(null);
        ready();
        LambdaFunction target = function(ACCOUNT, REGION, "2");
        AtomicBoolean aliasWritesFail = new AtomicBoolean(true);
        if ("hotReload".equals(failureKind)) {
            target.setHotReloadHostPath("/tmp/unsupported-target");
        } else if ("durable".equals(failureKind)) {
            target.setDurableExecutionTimeout(60);
        } else {
            // Stubbed once and switched off below: the background reconciler writes through this spy,
            // and a call of its landing inside a later re-stubbing would take that stubbing for itself.
            doAnswer(call -> {
                if (aliasWritesFail.get()) {
                    throw new IllegalStateException("controlled alias write failure");
                }
                return call.callRealMethod();
            }).when(backend).putForAccount(eq(ACCOUNT), any(), any());
        }
        functions.saveForAccount(ACCOUNT, REGION, target);
        alias(ACCOUNT, REGION, "live", "2", Map.of());
        String other = "222222222222";
        function(other, REGION, "$LATEST");
        function(other, REGION, "1");
        assertDoesNotThrow(() -> pool.put(REGION, "example", "1", 1, other));
        Environment peer = launched();
        peer.initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> assertEquals("READY", pool.get(REGION, "example", "1", other).status()));
        peer.faulted.set(true);
        assertDoesNotThrow(pool::reconcile);
        assertEquals("IN_PROGRESS", pool.get(REGION, "example", "1", other).status());
        Environment peerReplacement = launched();
        peerReplacement.initialized.complete(null);
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> assertEquals("READY", pool.get(REGION, "example", "1", other).status()));
        assertEquals(1, peer.stops.get());
        assertEquals(0, original.stops.get());
        assertEquals("1", storage.scanAllAccounts().stream()
                .filter(value -> ACCOUNT.equals(value.account())).findFirst().orElseThrow().version());
        aliasWritesFail.set(false);
        target.setDurableExecutionTimeout(null);
        target.setHotReloadHostPath(null);
        functions.saveForAccount(ACCOUNT, REGION, target);
        pool.reconcile();
        pool.reconcile();
        Environment replacement = launched();
        replacement.initialized.complete(null);
        ready();
        assertEquals(1, original.stops.get());
        assertEquals(0, peerReplacement.stops.get());
        assertEquals("2", storage.scanAllAccounts().stream()
                .filter(value -> ACCOUNT.equals(value.account())).findFirst().orElseThrow().version());
    }

    @Test
    void restoredDesiredConfigurationMustInitializeNewProcesses() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        pool.shutdown();
        pool = newPool();
        pool.start();
        Environment second = launched();
        assertEquals("IN_PROGRESS", get().status());
        assertEquals(1, first.stops.get());
        second.initialized.complete(null);
        ready();
    }

    @Test
    void shutdownDrainsIdleAndBusyEnvironmentsConcurrentlyWithoutDuplicateStops() throws Exception {
        put(4);
        List<Environment> environments = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Environment environment = launched();
            environments.add(environment);
            environment.initialized.complete(null);
        }
        ready();
        assertNotNull(pool.acquire(version, "live"));
        launcher.stopGate = new CompletableFuture<>();
        CompletableFuture<Void> drained = CompletableFuture.runAsync(pool::stopManagedContainers);
        try {
            for (Environment environment : environments) {
                assertNotNull(launcher.stopping.poll(2, TimeUnit.SECONDS),
                        "Every environment must start stopping before the others finish");
            }
            assertFalse(drained.isDone(), "Teardown must wait for the container stops");
            assertEquals(409, assertThrows(AwsException.class, () -> put(1)).getHttpStatus());
            pool.stopManagedContainers();
            for (Environment environment : environments) {
                assertEquals(1, environment.stops.get());
            }
        } finally {
            launcher.stopGate.complete(null);
            drained.get(10, TimeUnit.SECONDS);
        }
        for (Environment environment : environments) {
            assertFalse(environment.alive);
            assertEquals(1, environment.stops.get());
        }
    }

    /**
     * The services that stop before Lambda take a while, and a reconciliation meanwhile used to replace every
     * environment that ended, only for the drain to remove the replacements again.
     */
    @Test
    void anAnnouncedTeardownLaunchesNoReplacementAndKeepsServingUntilTheDrain() throws Exception {
        put(2);
        Environment first = launched();
        Environment second = launched();
        first.initialized.complete(null);
        second.initialized.complete(null);
        ready();

        pool.beginTeardown();
        first.alive = false;
        first.handle.setState(ContainerState.STOPPED);
        pool.reconcileSafely();

        assertEquals(2, launcher.launchCalls.get());
        assertEquals(409, assertThrows(AwsException.class, () -> put(3)).getHttpStatus());
        assertSame(second.handle, pool.acquire(version, "live"));
        pool.stopManagedContainers();
        assertEquals(1, second.stops.get());
        pool.afterReset();
        put(1);
        launched().initialized.complete(null);
        ready();
    }

    /** A launch between attempts, or still queued, starts no container once a teardown is announced. */
    @Test
    void anAnnouncedTeardownDropsALaunchThatHasNotStarted() throws Exception {
        put(1);
        Environment exitedAtOnce = launched();

        pool.beginTeardown();
        exitedAtOnce.initialized.completeExceptionally(new IllegalStateException("Lambda runtime exited: 1"));
        await().atMost(Duration.ofSeconds(5)).until(() -> exitedAtOnce.stops.get() == 1);
        pool.stopManagedContainers();

        assertEquals(1, launcher.launchCalls.get());
        assertEquals(1, exitedAtOnce.stops.get());
    }

    @Test
    void shutdownWaitsForAndRemovesALaunchThatReturnsAfterAdmissionCloses() throws Exception {
        useTimelinePool(15);
        Duration budget = Duration.ofSeconds(2);
        launcher.launchGate = new CompletableFuture<>();
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        long deadline = waits.nanoTime() + budget.toNanos();
        CompletableFuture<Void> shutdown = CompletableFuture.runAsync(() -> pool.stopManagedContainers(deadline));
        try {
            waits.awaitWaiting(1);
            time.advance(budget.minus(ONE_NANOSECOND));
            assertFalse(shutdown.isDone(), "Shutdown must wait for the pending launch until its deadline");
            assertEquals(409, assertThrows(AwsException.class, () -> put(1)).getHttpStatus());
            assertEquals(0, first.stops.get());
            launcher.launchGate.complete(null);
            shutdown.get(3, TimeUnit.SECONDS);
            assertFalse(first.alive);
            assertEquals(1, first.stops.get());
            pool.stopManagedContainers();
            assertEquals(1, first.stops.get());
        } finally {
            launcher.launchGate.complete(null);
            shutdown.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void pendingLaunchPreservesShutdownDeadlineAndCleansUpWhenItReturns() throws Exception {
        useTimelinePool(15);
        Duration budget = Duration.ofSeconds(1);
        launcher.launchGate = new CompletableFuture<>();
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        long deadline = waits.nanoTime() + budget.toNanos();
        CompletableFuture<Void> shutdown = CompletableFuture.runAsync(() -> pool.stopManagedContainers(deadline));
        try {
            waits.awaitWaiting(1);
            time.advance(budget.minus(ONE_NANOSECOND));
            assertFalse(shutdown.isDone(), "Shutdown must wait for the pending launch until its deadline");
            time.advance(ONE_NANOSECOND);
            shutdown.get(3, TimeUnit.SECONDS);
            pool.stopManagedContainers();
            assertEquals(0, first.stops.get());
            assertEquals(409, assertThrows(AwsException.class, () -> put(1)).getHttpStatus());
        } finally {
            launcher.launchGate.complete(null);
        }
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> !first.alive);
        assertEquals(1, first.stops.get());
        pool.stopManagedContainers();
        assertEquals(1, first.stops.get());
        pool.clear();
        assertEquals(1, first.stops.get());
        assertTrue(storage.scan(ignored -> true).isEmpty());
    }

    @Test
    void suppliedShutdownDeadlineCancelsRemovalAndResetCanRetry() throws Exception {
        useTimelinePool(15);
        Duration budget = Duration.ofSeconds(1);
        put(1);
        Environment environment = launched();
        environment.initialized.complete(null);
        ready();
        launcher.stopGate = new CompletableFuture<>();
        long deadline = waits.nanoTime() + budget.toNanos();
        CompletableFuture<Void> drained = CompletableFuture.runAsync(() -> pool.stopManagedContainers(deadline));
        try {
            assertNotNull(launcher.stopping.poll(2, TimeUnit.SECONDS));
            waits.awaitWaiting(1);
            time.advance(budget.minus(ONE_NANOSECOND));
            assertFalse(drained.isDone(), "The drain must wait for the removal until its deadline");
            assertEquals(1, environment.stops.get());
            time.advance(ONE_NANOSECOND);
            drained.get(3, TimeUnit.SECONDS);
            assertTrue(environment.alive, "Canceled Docker removal must remain owned");
            pool.stopManagedContainers();
            assertEquals(1, environment.stops.get(), "The destruction path must not renew the deadline");
        } finally {
            launcher.stopGate.complete(null);
        }
        pool.clear();
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    pool.reconcileSafely();
                    return !environment.alive;
                });
        int completedAttempts = environment.stops.get();
        pool.stopManagedContainers();
        assertEquals(completedAttempts, environment.stops.get());
    }

    @Test
    void configuredBudgetBoundsResetAndNormalRemovalAndRetainsRetry() throws Exception {
        Duration budget = Duration.ofSeconds(1);
        useTimelinePool(WarmPool.resolveDrainTimeout(drainConfig((int) budget.toSeconds())));
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        first.stopGate = new CompletableFuture<>();
        CompletableFuture<Void> removal = CompletableFuture.runAsync(() ->
                pool.delete(REGION, "example", "live", ACCOUNT));
        try {
            assertSame(first, launcher.stopping.poll(2, TimeUnit.SECONDS));
            waits.awaitWaiting(1);
            time.advance(budget.minus(ONE_NANOSECOND));
            assertFalse(removal.isDone(), "The removal must wait for the stop until the configured budget ends");
            time.advance(ONE_NANOSECOND);
            removal.get(3, TimeUnit.SECONDS);
            assertTrue(first.alive);
        } finally {
            first.stopGate.complete(null);
        }
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    pool.reconcileSafely();
                    return !first.alive;
                });

        put(1);
        Environment second = launched();
        second.initialized.complete(null);
        ready();
        second.stopGate = new CompletableFuture<>();
        CompletableFuture<Void> reset = CompletableFuture.runAsync(pool::clear);
        try {
            assertSame(first, launcher.stopping.poll(2, TimeUnit.SECONDS));
            assertSame(second, launcher.stopping.poll(2, TimeUnit.SECONDS));
            waits.awaitWaiting(1);
            time.advance(budget.minus(ONE_NANOSECOND));
            assertFalse(reset.isDone(), "The reset must wait for the stop until the configured budget ends");
            time.advance(ONE_NANOSECOND);
            reset.get(3, TimeUnit.SECONDS);
            assertTrue(second.alive);
        } finally {
            second.stopGate.complete(null);
        }
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    pool.reconcileSafely();
                    return !second.alive;
                });
        assertTrue(storage.scan(ignored -> true).isEmpty());
    }

    /**
     * Real-time wiring: the injected constructor reads the drain budget from the configuration and
     * waits it out on the system clock, with nothing on a test timeline.
     */
    @Test
    void injectedConstructorWaitsOutTheConfiguredBudgetInRealTime() throws Exception {
        pool.shutdown();
        Duration budget = Duration.ofSeconds(1);
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<ProvisionedConcurrencyPool.Configuration>create(
                eq("lambda"), eq("lambda-provisioned-concurrency.json"), any())).thenReturn(storage);
        pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, factory,
                drainConfig((int) budget.toSeconds()), Clock.systemUTC(), new LambdaConcurrencyLimiter(), null);
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        first.stopGate = new CompletableFuture<>();
        long started = System.nanoTime();
        CompletableFuture<Void> removal = CompletableFuture.runAsync(() ->
                pool.delete(REGION, "example", "live", ACCOUNT));
        try {
            assertSame(first, launcher.stopping.poll(2, TimeUnit.SECONDS));
            removal.get(3, TimeUnit.SECONDS);
            assertTrue(System.nanoTime() - started >= budget.toNanos(),
                    "The removal must not give up before the configured budget ends");
            assertTrue(first.alive);
        } finally {
            first.stopGate.complete(null);
        }
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    pool.reconcileSafely();
                    return !first.alive;
                });
    }

    /** A wait that checks at once and then every 10 ms, for state a worker thread changes within milliseconds. */
    private static ConditionFactory polled(Duration atMost) {
        return await().atMost(atMost).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10));
    }

    private void awaitAvailable(int expected) {
        polled(Duration.ofSeconds(5))
                .until(() -> get().available() == expected);
    }

    @Test
    void interruptedDrainRetainsEveryOwnedEnvironmentForRetry() throws Exception {
        pool.shutdown();
        pool = new ProvisionedConcurrencyPool(
                launcher, functions, aliases, storage, Clock.systemUTC(), 32, 32, false, 15);
        put(32);
        List<Environment> environments = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            Environment environment = launched();
            environments.add(environment);
            environment.initialized.complete(null);
        }
        awaitAvailable(32);
        launcher.stopGate = new CompletableFuture<>();
        AtomicBoolean interruptionPreserved = new AtomicBoolean();
        Thread drain = Thread.ofPlatform().start(() -> {
            pool.stopManagedContainers();
            interruptionPreserved.set(Thread.currentThread().isInterrupted());
        });
        try {
            for (int i = 0; i < environments.size(); i++) {
                assertNotNull(launcher.stopping.poll(2, TimeUnit.SECONDS));
            }
            assertEquals(environments.size(),
                    environments.stream().mapToInt(environment -> environment.stops.get()).sum());
            drain.interrupt();
            drain.join(5000);
            assertFalse(drain.isAlive());
            assertTrue(interruptionPreserved.get());
        } finally {
            drain.interrupt();
            launcher.stopGate.complete(null);
            drain.join(5000);
        }
        int attempts = environments.stream().mapToInt(environment -> environment.stops.get()).sum();
        pool.stopManagedContainers();
        pool.reconcileSafely();
        assertEquals(attempts, environments.stream().mapToInt(environment -> environment.stops.get()).sum());
        // A deliberate reset reopens normal reconciliation; repeated shutdown never does.
        pool.clear();
        polled(Duration.ofSeconds(5))
                .until(() -> {
                    pool.reconcileSafely();
                    return environments.stream().noneMatch(environment -> environment.alive);
                });
        assertTrue(environments.stream().allMatch(environment -> environment.stops.get() > 0));
    }

    @Test
    void failedShutdownIsNotRetriedByReconciliationOrBeanDestruction() throws Exception {
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        launcher.stopFailures.set(1);

        pool.stopManagedContainers();
        assertTrue(first.alive);
        assertEquals(1, first.stops.get());
        pool.reconcileSafely();
        pool.stopManagedContainers();
        pool.shutdown();

        assertTrue(first.alive, "A failed stop must remain visible rather than imply cleanup succeeded");
        assertEquals(1, first.stops.get(), "Shutdown must not renew the drain budget");
    }

    @Test
    void reconciliationCannotRetryWhileTheShutdownDrainIsRunning() throws Exception {
        put(2);
        Environment held = launched();
        Environment failed = launched();
        held.initialized.complete(null);
        failed.initialized.complete(null);
        awaitAvailable(2);
        held.stopGate = new CompletableFuture<>();
        launcher.stopFailures.set(1);
        CompletableFuture<Void> drained = CompletableFuture.runAsync(pool::stopManagedContainers);
        try {
            assertNotNull(launcher.stopping.poll(2, TimeUnit.SECONDS));
            assertNotNull(launcher.stopping.poll(2, TimeUnit.SECONDS));
            polled(Duration.ofSeconds(2))
                    .until(() -> launcher.stopFailures.get() == 0);
            assertFalse(drained.isDone());

            pool.reconcileSafely();
            assertEquals(1, failed.stops.get(), "The scheduler must not compete with shutdown");
            assertEquals(1, held.stops.get());
        } finally {
            held.stopGate.complete(null);
            drained.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void shutdownWaitsForAnAdmittedRetryWithoutStoppingTheHandleTwice() throws Exception {
        Duration budget = Duration.ofSeconds(15);
        useTimelinePool((int) budget.toSeconds());
        put(1);
        Environment first = launched();
        first.initialized.complete(null);
        ready();
        function(ACCOUNT, REGION, "2");
        pool.put(REGION, "example", "2", 1, ACCOUNT);
        Environment second = launched();
        second.initialized.complete(null);
        await().atMost(Duration.ofSeconds(2)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "READY".equals(pool.get(REGION, "example", "2", ACCOUNT).status()));
        launcher.stopFailures.set(1);
        pool.delete(REGION, "example", "live", ACCOUNT);
        launcher.stopping.clear();
        first.stopGate = new CompletableFuture<>();
        try (ExecutorService tasks = Executors.newFixedThreadPool(2)) {
            CompletableFuture<Void> retry = CompletableFuture.runAsync(pool::reconcileSafely, tasks);
            CompletableFuture<Void> shutdown = null;
            try {
                assertSame(first, launcher.stopping.poll(2, TimeUnit.SECONDS));
                shutdown = CompletableFuture.runAsync(pool::stopManagedContainers, tasks);
                assertSame(second, launcher.stopping.poll(2, TimeUnit.SECONDS),
                        "Shutdown has admitted its own handle while joining the earlier retry");
                // The retry's caller, the shutdown's caller, and the shutdown's join of the retry's stop.
                waits.awaitWaiting(3);
                time.advance(budget.minus(ONE_NANOSECOND));
                assertFalse(shutdown.isDone(), "Shutdown must join the retry for as long as the drain budget lasts");
                assertEquals(2, first.stops.get());
            } finally {
                first.stopGate.complete(null);
                retry.get(5, TimeUnit.SECONDS);
                if (shutdown != null) {
                    shutdown.get(5, TimeUnit.SECONDS);
                }
            }
        }
        assertFalse(first.alive);
        assertFalse(second.alive);
        assertEquals(2, first.stops.get());
        assertEquals(1, second.stops.get());
        pool.shutdown();
        assertEquals(2, first.stops.get());
    }

    @Test
    void configurationValidationHasNoLaunchSideEffects() {
        assertThrows(AwsException.class, () -> put(0));
        assertThrows(AwsException.class, () -> put(5));
        assertThrows(AwsException.class, () -> pool.put(REGION, "example", null, 1, ACCOUNT));
        assertThrows(AwsException.class, () -> pool.put(REGION, "example", "$LATEST", 1, ACCOUNT));
        assertThrows(AwsException.class, () -> pool.put(REGION, "absent", "live", 1, ACCOUNT));
        assertThrows(AwsException.class, () -> pool.put(REGION, "example", "2", 1, ACCOUNT));
        alias(ACCOUNT, REGION, "weighted", "1", Map.of("2", 0.1));
        assertThrows(AwsException.class, () -> pool.put(REGION, "example", "weighted", 1, ACCOUNT));
        launcher.supported = false;
        assertThrows(AwsException.class, () -> put(1));
        assertEquals(0, launcher.starts.get());
    }

    @Test
    void reservationsAndMultipleQualifiersShareTheFunctionCeiling() throws Exception {
        LambdaFunction latest = functions.getForAccount(ACCOUNT, REGION, "example").orElseThrow();
        latest.setReservedConcurrentExecutions(1);
        assertThrows(AwsException.class, () -> put(2));
        put(1);
        launched();
        assertThrows(AwsException.class, () -> pool.put(REGION, "example", "1", 1, ACCOUNT));
        assertThrows(AwsException.class, () -> pool.validateReservation(latest, 0));
    }

    @Test
    void deletingOneAccountPreservesTheSameFunctionInAnotherAccount() throws Exception {
        function("222222222222", REGION, "$LATEST");
        function("222222222222", REGION, "1");
        alias("222222222222", REGION, "live", "1", Map.of());
        put(1);
        Environment first = launched();
        pool.put(REGION, "example", "live", 1, "222222222222");
        Environment second = launched();
        first.initialized.complete(null);
        second.initialized.complete(null);
        ready();
        pool.deleteFunction(version);
        assertEquals(1, first.stops.get());
        assertEquals(0, second.stops.get());
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> "READY".equals(pool.get(REGION, "example", "live", "222222222222").status()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void storedConfigurationSurvivesFactoryRestartAndDeletedConfigurationStaysDeleted(String mode) throws Exception {
        pool.shutdown();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().lambda().executor()).thenReturn("docker");
        when(config.services().lambda().containerDrainTimeoutSeconds()).thenReturn(15);
        when(config.storage().persistentPath()).thenReturn(storagePath.toString());
        when(config.storage().wal().compactionIntervalMs()).thenReturn(60_000L);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("lambda")).thenReturn(mode);
        when(access.storageFlushInterval("lambda")).thenReturn(60_000L);
        for (int restart = 0; restart < 3; restart++) {
            StorageFactory factory = new StorageFactory(config, access);
            try {
                pool = new ProvisionedConcurrencyPool(launcher, functions, aliases, factory, config, Clock.systemUTC());
                pool.start();
                if (restart == 0) {
                    put(2);
                    launched().initialized.complete(null);
                    launched().initialized.complete(null);
                    ready();
                    awaitAvailable(2);
                    assertEquals(get(), pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst().status());
                } else if (restart == 1) {
                    assertEquals(2, get().requested());
                    assertEquals("IN_PROGRESS", get().status());
                    assertEquals(0, get().allocated());
                    assertEquals(get(), pool.list(REGION, "example", ACCOUNT, null, null).items().getFirst().status());
                    launched().initialized.complete(null);
                    launched().initialized.complete(null);
                    ready();
                    pool.delete(REGION, "example", "live", ACCOUNT);
                } else {
                    assertThrows(AwsException.class, this::get);
                    assertTrue(pool.list(REGION, "example", ACCOUNT, null, null).items().isEmpty());
                }
            } finally {
                pool.shutdown();
                factory.shutdownAll();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredAliasCannotRetargetToCapacityOwnedByAnotherQualifier(boolean otherAlias) throws Exception {
        function(ACCOUNT, REGION, "2");
        alias(ACCOUNT, REGION, "peer", "2", Map.of());
        put(1);
        launched().initialized.complete(null);
        ready();
        String destination = otherAlias ? "peer" : "2";
        pool.put(REGION, "example", destination, 1, ACCOUNT);
        launched().initialized.complete(null);
        AwsException conflict = assertThrows(AwsException.class,
                () -> pool.validateAliasUpdate(version, "live", "2"));
        assertEquals("ResourceConflictException", conflict.getErrorCode());
        assertEquals(409, conflict.getHttpStatus());
        assertEquals("Alias can't be used for Provisioned Concurrency configuration on an already Provisioned version",
                conflict.getMessage());
        assertEquals(1, get().requested());
        assertEquals(2, storage.scanAllAccounts().size());
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", null));
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "1"));
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "unconfigured", "2"));
        pool.delete(REGION, "example", destination, ACCOUNT);
        assertDoesNotThrow(() -> pool.validateAliasUpdate(version, "live", "2"));
    }

    private static final class Environment {
        final RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        final CompletableFuture<Void> initialized = new CompletableFuture<>();
        final CompletableFuture<Void> runtimeFailure = new CompletableFuture<>();
        final AtomicInteger stops = new AtomicInteger();
        final AtomicBoolean faulted = new AtomicBoolean();
        final ContainerHandle handle;
        volatile CompletableFuture<Void> initializationGate = CompletableFuture.completedFuture(null);
        volatile CompletableFuture<Void> stopGate = CompletableFuture.completedFuture(null);
        volatile boolean alive = true;

        Environment(int id, LambdaFunction fn) throws Exception {
            handle = new ContainerHandle("environment-" + id, fn.getFunctionName(), runtime, ContainerState.WARM);
            doAnswer(call -> {
                initialized.get(5, TimeUnit.SECONDS);
                initializationGate.get(5, TimeUnit.SECONDS);
                return null;
            }).when(runtime).awaitInitialization(anyLong());
            when(runtime.isInitialized()).thenAnswer(call ->
                    initialized.isDone() && !initialized.isCompletedExceptionally() && alive && !faulted.get());
            doAnswer(call -> {
                runtimeFailure.thenRun(call.getArgument(0, Runnable.class));
                return null;
            }).when(runtime).onRuntimeFailure(any(Runnable.class));
        }
    }

    private static final class Launcher implements LambdaRuntimeLauncher {
        final BlockingQueue<Environment> launched = new LinkedBlockingQueue<>();
        final BlockingQueue<Environment> stopping = new LinkedBlockingQueue<>();
        final Map<ContainerHandle, Environment> environments = new ConcurrentHashMap<>();
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stopFailures = new AtomicInteger();
        volatile CompletableFuture<Void> launchGate = CompletableFuture.completedFuture(null);
        volatile CompletableFuture<Void> stopGate = CompletableFuture.completedFuture(null);
        boolean supported = true;
        boolean rejectHealthChecks;
        final AtomicInteger transientLaunchFailures = new AtomicInteger();
        final AtomicInteger launchCalls = new AtomicInteger();
        volatile boolean failedLaunchesKeepTheirContainer;
        /** The refusal of a full limit, null while there is room. */
        volatile Supplier<RuntimeException> fullLimit = () -> null;

        @Override
        public ContainerHandle launch(LambdaFunction fn) {
            throw new AssertionError("Provisioning must not invoke the on-demand launch path");
        }

        @Override
        public boolean supportsProvisionedConcurrency() {
            return supported;
        }

        @Override
        public ContainerHandle launchProvisioned(LambdaFunction fn) {
            launchCalls.incrementAndGet();
            RuntimeException full = fullLimit.get();
            if (full != null) {
                throw full;
            }
            if (transientLaunchFailures.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                IllegalStateException hiccup = new IllegalStateException("Cannot prepare protected network namespace",
                        new InternalServerErrorException("daemon hiccup"));
                throw failedLaunchesKeepTheirContainer ? new RetainedLaunchException(hiccup) : hiccup;
            }
            try {
                Environment environment = new Environment(starts.incrementAndGet(), fn);
                environments.put(environment.handle, environment);
                launched.add(environment);
                launchGate.get(5, TimeUnit.SECONDS);
                return environment.handle;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public boolean isAlive(ContainerHandle handle) {
            if (rejectHealthChecks) {
                throw new AssertionError("Provisioned health must use runtime fault/exit signals");
            }
            return environments.get(handle).alive;
        }

        @Override
        public void stop(ContainerHandle handle) {
            Environment environment = environments.get(handle);
            environment.stops.incrementAndGet();
            stopping.add(environment);
            try {
                stopGate.get(5, TimeUnit.SECONDS);
                environment.stopGate.get(5, TimeUnit.SECONDS);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
            if (stopFailures.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                throw new IllegalStateException("controlled first stop failure");
            }
            environment.alive = false;
            environment.initialized.completeExceptionally(new IllegalStateException("stopped"));
        }
    }
}
