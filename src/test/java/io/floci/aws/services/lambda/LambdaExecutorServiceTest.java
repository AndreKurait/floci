package io.floci.aws.services.lambda;

import com.github.dockerjava.api.exception.InternalServerErrorException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DelayedTaskScheduler;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.FileSystemMountException;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.services.xray.XraySegmentRecorder;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LambdaExecutorServiceTest {

    private static final AwsException THROTTLED = new AwsException("TooManyRequestsException", "Rate Exceeded.", 429);
    /** The default of floci.services.lambda.async-retry-delay-seconds, which is also what AWS waits. */
    private static final Duration RETRY_DELAY = Duration.ofMinutes(1);
    /** How long a retry that found the function's concurrency in use waits before asking again. */
    private static final Duration THROTTLED_RETRY_POLL = Duration.ofSeconds(1);
    /** Extra time a runtime gets to take an invocation, on top of the function's timeout. */
    private static final Duration DISPATCH_GRACE = Duration.ofSeconds(2);
    private static final Duration TICK = Duration.ofMillis(1);

    @Mock WarmPool warmPool;
    @Mock LambdaConcurrencyLimiter concurrencyLimiter;

    private final TestTime time = TestTime.create();
    private final List<LambdaExecutorService> executors = new ArrayList<>();
    private LambdaExecutorService executor;
    private LambdaFunction fn;

    @BeforeEach
    void setUp() {
        executor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter));

        fn = new LambdaFunction();
        fn.setFunctionName("test-fn");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:test-fn");
        fn.setTimeout(1);

        when(concurrencyLimiter.acquire(any())).thenReturn(() -> {});
    }

    @AfterEach
    void shutDownExecutors() {
        for (LambdaExecutorService owned : executors) {
            owned.shutdown();
        }
    }

    private LambdaExecutorService registerExecutor(LambdaExecutorService owned) {
        executors.add(owned);
        return owned;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "Terminate")
    void asyncInvocationPastTheChainBound_isDroppedWithoutRunningTheFunction(String recursiveLoop) {
        // AWS stops the next invocation in a chain of requests once the same originating event has
        // caused about this many, which is what keeps a destination cycle from running forever.
        // An unset RecursiveLoop is Terminate.
        fn.setRecursiveLoop(recursiveLoop);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.Event,
                LambdaInvocationChain.MAX_DEPTH);

        assertEquals(202, result.getStatusCode());
        assertNotNull(result.getRequestId());
        verify(concurrencyLimiter, never()).acquire(any());
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void aRetryRunsWithTheApplicationsClassLoaderWhicheverThreadStartsIt() throws Exception {
        // The JDK's delay thread, which starts every delayed retry, keeps the loader of the first application that
        // used it; after Quarkus restarts the application in the same JVM that is a stale one.
        try (URLClassLoader stale = new URLClassLoader(new URL[0], null)) {
            CompletableFuture<ClassLoader> seen = new CompletableFuture<>();
            Thread starter = new Thread(() -> LambdaExecutorService.RETRY_THREADS.execute(
                    () -> seen.complete(Thread.currentThread().getContextClassLoader())));
            starter.setContextClassLoader(stale);
            starter.start();
            starter.join(5_000);

            assertSame(LambdaExecutorService.class.getClassLoader(), seen.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aVersionTakesItsPermitAgainstTheFunctionsReservation() {
        // A version's snapshot carries no reservation; reserved concurrency is function-wide.
        fn.setReservedConcurrentExecutions(0);
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("test-fn");
        version.setVersion("1");
        version.setFunctionArn(fn.getFunctionArn() + ":1");
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.findLatest(version)).thenReturn(Optional.of(fn));
        LambdaExecutorService versionExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                new LambdaConcurrencyLimiter(), null, lambdaService));

        AwsException ex = assertThrows(AwsException.class,
                () -> versionExecutor.invoke(version, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("TooManyRequestsException", ex.getErrorCode());
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void aProvisionedRuntimeDoesNotSpendUnreservedCapacityButColdSpilloverDoes() {
        fn.setVersion("1");
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter(1, 0);
        limiter.validateAndSetProvisioned(fn.getFunctionArn(), "live", 1);
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-provisioned", "test-fn", runtime, ContainerState.WARM);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle).thenReturn(null);
        doAnswer(invocation -> {
            PendingInvocation pending = invocation.getArgument(0);
            pending.getResultFuture().complete(new InvokeResult(200, null, "{}".getBytes(), null, pending.getRequestId()));
            return pending.getResultFuture();
        }).when(runtime).enqueue(any());
        LambdaExecutorService provisionedExecutor = new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), limiter);
        executors.add(provisionedExecutor);

        assertEquals(200, provisionedExecutor.invoke(fn, "{}".getBytes(),
                InvocationType.RequestResponse, 0, "live").getStatusCode());
        verify(warmPool).release(handle);
        assertEquals("TooManyRequestsException", assertThrows(AwsException.class,
                () -> provisionedExecutor.invoke(fn, "{}".getBytes(),
                        InvocationType.RequestResponse, 0, "live")).getErrorCode());
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void aRejectedProvisionedInvocationReturnsItsCheckedOutRuntime() {
        fn.setVersion("1");
        fn.setReservedConcurrentExecutions(1);
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        ContainerHandle handle = new ContainerHandle("cid-provisioned", "test-fn",
                mock(RuntimeApiServer.class), ContainerState.WARM);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle);
        LambdaExecutorService provisionedExecutor = new LambdaExecutorService(
                warmPool, JacksonConfig.jsonMapper(), limiter);
        executors.add(provisionedExecutor);

        try (LambdaConcurrencyLimiter.Permit ignored = limiter.acquire(fn)) {
            assertThrows(AwsException.class, () -> provisionedExecutor.invoke(fn, "{}".getBytes(),
                    InvocationType.RequestResponse, 0, "live"));
        }
        verify(warmPool).release(handle);
        verify(handle.getRuntimeApiServer(), never()).enqueue(any());
    }

    @Test
    void aProvisionedInvocationKeepsClientContextResponseStreamingAndLogTail() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = mock(ContainerHandle.class);
        ResponseStreamListener listener = mock(ResponseStreamListener.class);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle);
        when(concurrencyLimiter.acquireProvisioned(fn)).thenReturn(() -> {});
        when(handle.getRuntimeApiServer()).thenReturn(runtime);
        when(handle.beginInvocation(true)).thenReturn(() -> "encoded-log-tail");
        doAnswer(call -> {
            PendingInvocation pending = call.getArgument(0);
            assertEquals("client-context", pending.getClientContext());
            assertSame(listener, pending.getResponseStreamListener());
            assertEquals(fn.getFunctionArn() + ":live", pending.getFunctionArn());
            pending.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, pending.getRequestId()));
            return pending.getResultFuture();
        }).when(runtime).enqueue(any());

        InvokeResult result = executor.invokeStreaming(fn, "{}".getBytes(), 0, "live",
                "client-context", true, listener);

        assertEquals("encoded-log-tail", result.getLogResult());
        verify(warmPool).release(handle);
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void anAsyncStoreFailureDoesNotCheckOutProvisionedCapacity() {
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.isLive(fn)).thenThrow(new IllegalStateException("store unavailable"));
        LambdaExecutorService provisionedExecutor = new LambdaExecutorService(
                warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, null, lambdaService);
        executors.add(provisionedExecutor);

        assertThrows(IllegalStateException.class, () -> provisionedExecutor.invoke(fn, "{}".getBytes(),
                InvocationType.Event, 0, "live"));
        verify(warmPool, never()).acquireProvisioned(any(), any());
        verify(concurrencyLimiter, never()).acquire(any());
    }

    @Test
    void anAsyncInvocationRejectedDuringShutdownDoesNotCheckOutProvisionedRuntimeOrPermit() {
        fn.setVersion("1");
        ContainerHandle handle = new ContainerHandle("cid-provisioned", "test-fn",
                mock(RuntimeApiServer.class), ContainerState.WARM);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle);
        when(concurrencyLimiter.acquireProvisioned(fn)).thenReturn(permit);
        executor.shutdown();

        assertThrows(RejectedExecutionException.class, () -> executor.invoke(fn, "{}".getBytes(),
                InvocationType.Event, 0, "live"));
        verify(warmPool, never()).acquireProvisioned(any(), any());
        verify(concurrencyLimiter, never()).acquireProvisioned(any());
        verify(permit, never()).close();
        verify(handle.getRuntimeApiServer(), never()).enqueue(any());
    }

    @Test
    void aThrottledAsyncProvisionedInvocationReturnsItsRuntimeAndRetriesWithoutSpendingAnAttempt() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService timed = timedExecutor(router, null, RETRY_DELAY);
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-provisioned", "test-fn", runtime, ContainerState.WARM);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle);
        when(concurrencyLimiter.acquireProvisioned(fn)).thenThrow(THROTTLED).thenReturn(permit);
        InvokeResult success = new InvokeResult(200, null, "{}".getBytes(), null, "request");
        doAnswer(call -> {
            PendingInvocation pending = call.getArgument(0);
            assertEquals(fn.getFunctionArn() + ":live", pending.getFunctionArn());
            pending.getResultFuture().complete(success);
            return pending.getResultFuture();
        }).when(runtime).enqueue(any());

        assertEquals(202, timed.invoke(fn, "{}".getBytes(), InvocationType.Event, 0, "live").getStatusCode());
        verify(warmPool, never()).acquireProvisioned(any(), any());
        time.runDue();
        verify(warmPool).release(handle);
        verify(runtime, never()).enqueue(any());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());

        time.advance(THROTTLED_RETRY_POLL);

        verify(warmPool, times(2)).acquireProvisioned(fn, "live");
        verify(warmPool, times(2)).release(handle);
        verify(warmPool, never()).acquire(any(), any());
        verify(concurrencyLimiter, never()).acquire(any());
        verify(permit).close();
        verify(router).route(eq(fn), any(), eq(success), eq(1), eq(0), eq("live"));
        assertEquals(0, time.pendingTasks());
    }

    @Test
    void aQueuedAsyncProvisionedInvocationDeletedBeforeItsAttemptDoesNotCheckOutCapacity() {
        LambdaExecutorService timed = timedExecutor(null, null, RETRY_DELAY);

        assertEquals(202, timed.invoke(fn, "{}".getBytes(), InvocationType.Event, 0, "live").getStatusCode());
        timed.dropPending(fn);
        time.runDue();

        verify(warmPool, never()).acquireProvisioned(any(), any());
        verify(concurrencyLimiter, never()).acquireProvisioned(any());
        verify(concurrencyLimiter, never()).acquire(any());
        assertEquals(0, time.pendingTasks());
    }

    @Test
    void aFailedAsyncProvisionedCapacityAcquisitionReturnsItsRuntimeAndRoutesTheFailure() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService timed = timedExecutor(router, null, RETRY_DELAY);
        ContainerHandle handle = new ContainerHandle("cid-provisioned", "test-fn",
                mock(RuntimeApiServer.class), ContainerState.WARM);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle);
        when(concurrencyLimiter.acquireProvisioned(fn)).thenThrow(new IllegalStateException("capacity unavailable"));

        assertEquals(202, timed.invoke(fn, "{}".getBytes(), InvocationType.Event, 0, "live").getStatusCode());
        time.runDue();

        verify(warmPool).release(handle);
        verify(handle.getRuntimeApiServer(), never()).enqueue(any());
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), any(), outcome.capture(), eq(1), eq(0), eq("live"));
        assertEquals(500, outcome.getValue().getStatusCode());
        assertTrue(new String(outcome.getValue().getPayload()).contains("Lambda.UnknownError"));
        assertEquals(0, time.pendingTasks());
    }

    @Test
    void asyncInvocationPastTheChainBound_stillRunsWhenRecursiveLoopIsAllow() {
        fn.setRecursiveLoop("Allow");

        executor.invoke(fn, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH);

        verify(warmPool, timeout(5000).atLeastOnce()).acquire(eq(fn), any());
    }

    @Test
    void asyncInvocationPastTheChainBound_startsOffThePoolWhenRecursiveLoopIsAllow() {
        // The pool's caller-runs fallback would nest an unbounded loop on one stack.
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService scheduled = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, null, null, retries.clock, Duration.ZERO, Duration.ofSeconds(30), retries));
        fn.setRecursiveLoop("Allow");
        when(warmPool.acquire(eq(fn), any())).thenThrow(new IllegalStateException("no container in this test"));

        scheduled.invoke(fn, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH);

        assertEquals(List.of(0L), retries.delays);
        verify(warmPool, never()).acquire(any(), any());
        retries.due.remove().run();
        verify(warmPool).acquire(eq(fn), any());
    }

    @Test
    void aVersionPastTheChainBound_readsRecursiveLoopFromTheFunction() {
        // A version's snapshot does not carry the setting; RecursiveLoop is function-wide.
        fn.setRecursiveLoop("Allow");
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("test-fn");
        version.setVersion("1");
        version.setFunctionArn(fn.getFunctionArn() + ":1");
        version.setTimeout(1);
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.findLatest(version)).thenReturn(Optional.of(fn));
        when(lambdaService.isLive(version)).thenReturn(true);
        when(lambdaService.findEventInvokeConfig(version, null)).thenReturn(Optional.empty());
        LambdaExecutorService versionExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, null, lambdaService));

        versionExecutor.invoke(version, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH);

        verify(warmPool, timeout(5000).atLeastOnce()).acquire(eq(version), any());
    }

    @Test
    void asyncInvocationShortOfTheChainBound_stillRuns() {
        executor.invoke(fn, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH - 1);

        verify(warmPool, timeout(5000).atLeastOnce()).acquire(eq(fn), any());
    }

    @Test
    void asyncInvocationPassesInvokedAliasToDestinationRouter() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        executor.shutdown();
        executor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-alias", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(eq(fn), any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation invocation = inv.getArgument(0);
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        byte[] payload = "{}".getBytes();
        executor.invoke(fn, payload, InvocationType.Event, 0, "prod");

        verify(router, timeout(5000)).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), eq("prod"));
    }

    @Test
    void syncInvocationPastTheChainBound_isNotAffected() {
        // Only the asynchronous path can be re-entered by a destination chain, and refusing a
        // RequestResponse invoke would need an error shape AWS does not define here.
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-bound", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation invocation = inv.getArgument(0);
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = timedExecutor(null, null, RETRY_DELAY).invoke(fn, "{}".getBytes(), InvocationType.RequestResponse,
                LambdaInvocationChain.MAX_DEPTH);

        verify(warmPool).acquire(eq(fn), any());
        assertNull(result.getFunctionError());
    }

    /** The call has started an environment, and another one becomes free while that initializes. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCallMovesToAFreedEnvironmentUnlessItsRuntimeHasTheInvocation(boolean stillQueued) {
        RuntimeApiServer starting = mock(RuntimeApiServer.class);
        RuntimeApiServer free = mock(RuntimeApiServer.class);
        ContainerHandle own = new ContainerHandle("cid-own", "test-fn", starting, ContainerState.WARM);
        ContainerHandle freed = new ContainerHandle("cid-freed", "test-fn", free, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(own);
        when(warmPool.freedBefore(own)).thenReturn(CompletableFuture.completedFuture(freed));
        when(starting.withdraw(any())).thenReturn(stillQueued);
        for (RuntimeApiServer runtime : List.of(starting, free)) {
            lenient().doAnswer(inv -> {
                PendingInvocation invocation = inv.getArgument(0);
                if (runtime == free || !stillQueued) {
                    invocation.getResultFuture().complete(new InvokeResult(200, null,
                            (runtime == free ? "free" : "own").getBytes(), null, invocation.getRequestId()));
                }
                return invocation.getResultFuture();
            }).when(runtime).enqueue(any(PendingInvocation.class));
        }

        InvokeResult result = timedExecutor(null, null, RETRY_DELAY)
                .invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertEquals(stillQueued ? "free" : "own", new String(result.getPayload()));
        verify(warmPool).release(stillQueued ? freed : own);
        verify(warmPool, times(stillQueued ? 1 : 0)).leaveOwn(fn, own);
        verify(warmPool, times(stillQueued ? 0 : 1)).keepOwn(own);
        verify(warmPool, never()).destroyHandle(any());
    }

    /** Concurrency counts the calls at once, so the environment that a call has left starts without a share of it. */
    @Test
    void aCallThatMovedLeavesTheReservedConcurrencyToTheNextOne() {
        fn.setReservedConcurrentExecutions(1);
        LambdaConcurrencyLimiter limiter = new LambdaConcurrencyLimiter();
        RuntimeApiServer starting = mock(RuntimeApiServer.class);
        RuntimeApiServer free = mock(RuntimeApiServer.class);
        ContainerHandle own = new ContainerHandle("cid-own", "test-fn", starting, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(own);
        when(warmPool.freedBefore(own)).thenReturn(CompletableFuture.completedFuture(
                new ContainerHandle("cid-freed", "test-fn", free, ContainerState.WARM)));
        when(starting.withdraw(any())).thenReturn(true);
        doAnswer(call -> {
            PendingInvocation invocation = call.getArgument(0);
            assertThrows(AwsException.class, () -> limiter.acquire(fn), "the call that runs is the one that is allowed");
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(free).enqueue(any(PendingInvocation.class));
        LambdaExecutorService limited = new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), limiter);
        executors.add(limited);

        for (int call = 0; call < 2; call++) {
            assertEquals(200, limited.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse).getStatusCode());
        }

        verify(warmPool, times(2)).leaveOwn(fn, own);
    }

    @Test
    void invocationWithBusyExtensions_answersFirstAndKeepsTheEnvironmentUntilTheyAreDone() {
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(any())).thenReturn(permit);
        AtomicReference<PendingInvocation> held = new AtomicReference<>();
        ContainerHandle handle = respondHoldingTheEnvironment(held);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(result.getFunctionError());
        verify(warmPool, never()).release(any());
        verify(permit, never()).close();

        held.get().releaseEnvironment();

        verify(permit, timeout(5000)).close();
        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(any());
    }

    @Test
    void invocationWithExtensionsBusyPastTheTimeout_losesTheEnvironmentButNotTheResponse() {
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(any())).thenReturn(permit);
        AtomicReference<PendingInvocation> held = new AtomicReference<>();
        ContainerHandle handle = respondHoldingTheEnvironment(held);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(result.getFunctionError());
        verify(permit, timeout(5000)).close();
        assertTrue(held.get().isTimedOut());
        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(any());
    }

    @Test
    void provisionedEnvironmentWithBusyExtensions_keepsItsConcurrencyUntilTheyAreDone() {
        fn.setVersion("1");
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        AtomicReference<PendingInvocation> held = new AtomicReference<>();
        ContainerHandle handle = answeringWhileHeld(held);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle);
        when(concurrencyLimiter.acquireProvisioned(fn)).thenReturn(permit);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, "live");

        assertNull(result.getFunctionError());
        verify(warmPool, never()).release(any());
        verify(permit, never()).close();

        held.get().releaseEnvironment();

        verify(permit, timeout(5000)).close();
        verify(warmPool).release(handle);
    }

    private ContainerHandle respondHoldingTheEnvironment(AtomicReference<PendingInvocation> held) {
        ContainerHandle handle = answeringWhileHeld(held);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        return handle;
    }

    private static ContainerHandle answeringWhileHeld(AtomicReference<PendingInvocation> held) {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-held", "test-fn", rtas, ContainerState.WARM);
        doAnswer(inv -> {
            PendingInvocation invocation = inv.getArgument(0);
            invocation.holdEnvironment();
            held.set(invocation);
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));
        return handle;
    }

    @Test
    void timeoutInvocation_destroysHandle_doesNotRelease() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-1", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        when(rtas.enqueue(any())).thenReturn(new CompletableFuture<>());

        InvokeResult result = timedExecutor(null, null, RETRY_DELAY)
                .invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals(200, result.getStatusCode());
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("\"errorType\":\"Function.TimedOut\""), payload);
        assertTrue(payload.contains("Task timed out after 1 seconds"), payload);
        assertNotNull(result.getRequestId());
        assertTrue(payload.contains("Function.TimedOut"), "payload should contain error type");
        assertTrue(payload.contains("1 seconds"), "payload should contain timeout value");
        assertEquals(Duration.ofSeconds(1).plus(DISPATCH_GRACE), elapsed(),
                "a runtime that never takes the invocation is given the timeout plus the dispatch grace");
    }

    @Test
    void syncInvoke_clientContext_isPlacedOnTheEnqueuedInvocation() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-ctx", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        AtomicReference<String> seen = new AtomicReference<>();
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            seen.set(pi.getClientContext());
            pi.getResultFuture().complete(new InvokeResult(200, null, "{}".getBytes(), null, "req-ctx"));
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        String clientContext = "{\"custom\":{\"traceparent\":\"00-abc-def-01\"}}";
        executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, null, clientContext);

        assertEquals(clientContext, seen.get());
    }

    @Test
    void aTaskInvocationDecodesItsClientContextAndPlacesItOnTheEnqueuedInvocation() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-task-ctx", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        AtomicReference<String> seen = new AtomicReference<>();
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            seen.set(pi.getClientContext());
            pi.getResultFuture().complete(new InvokeResult(200, null, "{}".getBytes(), null, "req-task-ctx"));
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        String clientContext = "{\"custom\":{\"origin\":\"a-task\"}}";
        InvokeResult result = executor.invokeForTask(fn, "{}".getBytes(), InvocationType.RequestResponse, null,
                Base64.getEncoder().encodeToString(clientContext.getBytes(StandardCharsets.UTF_8)), null, false);

        assertEquals(200, result.getStatusCode());
        assertEquals(clientContext, seen.get());
    }

    @Test
    void aTaskInvocationWhoseClientContextIsNotBase64JsonIsRefusedBeforeTheFunctionRuns() {
        AwsException refused = assertThrows(AwsException.class, () -> executor.invokeForTask(fn, "{}".getBytes(),
                InvocationType.RequestResponse, null, "not base64 json", null, false));

        assertEquals("InvalidRequestContentException", refused.getErrorCode());
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void aTaskDryRunTakesNoClientContextAndRunsNothing() {
        InvokeResult result = executor.invokeForTask(fn, "{}".getBytes(), InvocationType.DryRun, null,
                "not base64 json", null, true);

        assertEquals(204, result.getStatusCode());
        verify(warmPool, never()).acquire(any(), any());
    }

    @ParameterizedTest
    @CsvSource({
            "RequestResponse, 1, live, live, false",
            "Event, 1, live, live, false",
            "RequestResponse, 1, live, live, true",
            "Event, 1, live, live, true",
            "RequestResponse, 1, 1, 1, false",
            "Event, 1, 1, 1, false",
            "RequestResponse, $LATEST, $LATEST, $LATEST, false",
            "Event, $LATEST, $LATEST, $LATEST, false",
            "RequestResponse, $LATEST, , '', false",
            "Event, $LATEST, , '', false"
    })
    void runtimeReceivesTheInvokedQualifierInsteadOfTheResolvedVersion(
            InvocationType type, String version, String qualifier, String expectedQualifier,
            boolean provisioned) throws Exception {
        String baseArn = fn.getFunctionArn();
        fn.setVersion(version);
        if (!"$LATEST".equals(version)) {
            fn.setFunctionArn(baseArn + ":" + version);
        }
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-context", "test-fn", runtime, ContainerState.WARM);
        when(warmPool.acquire(eq(fn), any())).thenReturn(handle);
        if (provisioned) {
            when(warmPool.acquireProvisioned(fn, qualifier)).thenReturn(handle);
            when(concurrencyLimiter.acquireProvisioned(fn)).thenReturn(() -> {});
        }
        CompletableFuture<String> observedArn = new CompletableFuture<>();
        doAnswer(call -> {
            PendingInvocation invocation = call.getArgument(0);
            observedArn.complete(invocation.getFunctionArn());
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(runtime).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), type, 0, qualifier);

        assertEquals(type == InvocationType.Event ? 202 : 200, result.getStatusCode());
        String expectedArn = expectedQualifier.isEmpty() ? baseArn : baseArn + ":" + expectedQualifier;
        assertEquals(expectedArn, observedArn.get(5, TimeUnit.SECONDS));
        assertEquals(version, fn.getVersion());
        verify(warmPool, timeout(5000)).release(handle);
    }

    @Test
    void successfulInvocation_releasesHandle_doesNotDestroy() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-2", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult expected = new InvokeResult(200, null, "{\"ok\":true}".getBytes(), null, "req-1");
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.getResultFuture().complete(expected);
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(handle);
        assertEquals(200, result.getStatusCode());
        assertNull(result.getFunctionError());
    }

    @Test
    void requestedLogTailIsReadBeforeTheEnvironmentIsReleased() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("logs", "test-fn", runtime, ContainerState.WARM);
        handle.setLogTailReader(initialization -> () -> {
            verify(warmPool, never()).release(handle);
            return "aGVsbG8K";
        });
        stubInvocationResult(handle, new InvokeResult(200, "Unhandled", "{}".getBytes(), null, "logs"));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, null, null, true);

        assertEquals("aGVsbG8K", result.getLogResult());
        assertEquals("Unhandled", result.getFunctionError());
        verify(warmPool).release(handle);
    }

    @Test
    void anInvocationWithoutTailDoesNotReadTheEnvironmentLogs() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("no-logs", "test-fn", runtime, ContainerState.WARM);
        handle.setLogTailReader(initialization -> () -> {
            throw new AssertionError("Logs were not requested");
        });
        stubInvocationResult(handle, new InvokeResult(200, null, "{}".getBytes(), null, "no-logs"));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(result.getLogResult());
        verify(warmPool).release(handle);
    }

    @Test
    void aLogReadFailurePreservesTheFunctionResultAndReleasesItsEnvironment() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("bad-logs", "test-fn", runtime, ContainerState.WARM);
        handle.setLogTailReader(initialization -> () -> {
            throw new IllegalStateException("log driver unavailable");
        });
        stubInvocationResult(handle, new InvokeResult(200, null, "{}".getBytes(), null, "bad-logs"));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, null, null, true);

        assertEquals(200, result.getStatusCode());
        assertNull(result.getFunctionError());
        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(handle);
    }

    private static final String TRACE_ROOT = "1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b";

    private XraySegmentRecorder.LambdaInvocation tracedInvocation(XraySegmentRecorder xray) {
        XraySegmentRecorder.Trace trace = new XraySegmentRecorder.Trace("000000000000", "us-east-1", TRACE_ROOT, null,
                "1111111111111111", 1.0);
        XraySegmentRecorder.LambdaInvocation invocation =
                new XraySegmentRecorder.LambdaInvocation(trace, "2222222222222222");
        when(xray.beginLambda("000000000000", "us-east-1", null)).thenReturn(Optional.of(invocation));
        return invocation;
    }

    /** Answers the invocation with {@code result} and returns what the runtime was told is the trace. */
    private AtomicReference<String> answerAndKeepTraceHeader(InvokeResult result) {
        AtomicReference<String> header = new AtomicReference<>();
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("traced", "test-fn", runtime, ContainerState.WARM);
        when(warmPool.acquire(eq(fn), any())).thenReturn(handle);
        doAnswer(call -> {
            PendingInvocation pending = call.getArgument(0);
            header.set(pending.getTraceId());
            pending.getResultFuture().complete(result);
            return pending.getResultFuture();
        }).when(runtime).enqueue(any());
        return header;
    }

    @Test
    void anActiveFunctionRecordsItsSegmentsAndItsRuntimeSeesTheTraceHeader() {
        XraySegmentRecorder xray = mock(XraySegmentRecorder.class);
        XraySegmentRecorder.LambdaInvocation invocation = tracedInvocation(xray);
        LambdaExecutorService traced = registerExecutor(
                new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, xray));
        fn.setTracingMode("Active");
        AtomicReference<String> header = answerAndKeepTraceHeader(
                new InvokeResult(200, null, "{}".getBytes(), null, "traced"));

        InvokeResult result = traced.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertEquals(200, result.getStatusCode());
        assertEquals("Root=" + TRACE_ROOT + ";Parent=2222222222222222;Sampled=1", header.get());
        verify(xray).recordLambda(eq(invocation), eq("test-fn"), eq(fn.getFunctionArn()), any(), eq(false));
    }

    @Test
    void aFunctionErrorOfAnActiveFunctionIsRecordedAsAFault() {
        XraySegmentRecorder xray = mock(XraySegmentRecorder.class);
        XraySegmentRecorder.LambdaInvocation invocation = tracedInvocation(xray);
        LambdaExecutorService traced = registerExecutor(
                new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, xray));
        fn.setTracingMode("Active");
        answerAndKeepTraceHeader(new InvokeResult(200, "Unhandled", "{}".getBytes(), null, "traced"));

        traced.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(xray).recordLambda(eq(invocation), eq("test-fn"), eq(fn.getFunctionArn()), any(), eq(true));
    }

    @Test
    void aFunctionThatIsNotActiveRecordsNoSegmentsAndKeepsTheTraceItWasSent() {
        XraySegmentRecorder xray = mock(XraySegmentRecorder.class);
        LambdaExecutorService traced = registerExecutor(
                new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, xray));
        fn.setTracingMode("PassThrough");
        AtomicReference<String> header = answerAndKeepTraceHeader(
                new InvokeResult(200, null, "{}".getBytes(), null, "traced"));

        traced.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(header.get());
        verify(xray, never()).beginLambda(any(), any(), any());
        verify(xray, never()).recordLambda(any(), any(), any(), any(), anyBoolean());
    }

    private void stubInvocationResult(ContainerHandle handle, InvokeResult result) {
        when(warmPool.acquire(eq(fn), any())).thenReturn(handle);
        doAnswer(call -> {
            PendingInvocation invocation = call.getArgument(0);
            invocation.getResultFuture().complete(result);
            return invocation.getResultFuture();
        }).when(handle.getRuntimeApiServer()).enqueue(any());
    }

    @Test
    void dispatchWait_coldRuntimeGetsTheInitBudget() {
        LambdaExecutorService withBudget =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, 10));
        try {
            assertEquals(10_000, withBudget.dispatchWaitMs(1, true, 50_000, 50_000));
        } finally {
            withBudget.shutdown();
        }
    }

    @Test
    void dispatchWait_warmRuntimeGetsTheTimeoutPlusGraceNotTheInitBudget() {
        LambdaExecutorService withBudget =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, 10));
        try {
            assertEquals(3_000, withBudget.dispatchWaitMs(1, false, 50_000, 50_000));
        } finally {
            withBudget.shutdown();
        }
    }

    @Test
    void dispatchWait_lateStartedRuntimeGetsWhatIsLeftOfTheInitBudget() {
        LambdaExecutorService withBudget =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, 10));
        try {
            // The launcher spent 4 of the 10 seconds after the start (extensions, log attach).
            assertEquals(6_000, withBudget.dispatchWaitMs(1, true, 50_000, 54_000));
            // Once less is left than Timeout plus grace, that wait applies instead.
            assertEquals(3_000, withBudget.dispatchWaitMs(1, true, 50_000, 59_000));
        } finally {
            withBudget.shutdown();
        }
    }

    @Test
    void resultAfterConfiguredDeadline_timesOutAndDestroysHandle() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-late", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        dispatchAndCompleteAfter(rtas, Duration.ofMillis(1200), "req-late");

        InvokeResult result = timedExecutor(null, null, RETRY_DELAY)
                .invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("Function.TimedOut"));
        assertEquals(Duration.ofSeconds(1), elapsed(), "the invocation is cut off at the function's timeout");
    }

    @Test
    void resultJustInsideConfiguredDeadline_isReturnedAndReleasesHandle() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-in-time", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        dispatchAndCompleteAfter(rtas, Duration.ofSeconds(1).minus(TICK), "req-in-time");

        InvokeResult result = timedExecutor(null, null, RETRY_DELAY)
                .invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(handle);
        assertNull(result.getFunctionError());
        assertEquals("req-in-time", result.getRequestId());
        assertEquals(Duration.ofSeconds(1).minus(TICK), elapsed());
    }

    @Test
    void timeoutResponse_containsCorrectErrorPayload() {
        fn.setTimeout(2);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-3", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        when(rtas.enqueue(any())).thenReturn(new CompletableFuture<>());

        InvokeResult result = timedExecutor(null, null, RETRY_DELAY)
                .invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNotNull(result.getPayload());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("\"errorType\":\"Function.TimedOut\""));
        assertTrue(payload.contains("Task timed out after 2 seconds"));
        assertNotNull(result.getRequestId());
        assertEquals(Duration.ofSeconds(2).plus(DISPATCH_GRACE), elapsed());
    }

    @Test
    void dryRunInvocation_doesNotAcquireContainer() {
        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.DryRun);

        verify(warmPool, never()).acquire(any(), any());
        verify(warmPool, never()).release(any());
        verify(warmPool, never()).destroyHandle(any());
        assertEquals(204, result.getStatusCode());
    }

    @Test
    void interruptedInvocation_destroysHandle_doesNotRelease() throws Exception {
        fn.setTimeout(30);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-int", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        CountDownLatch enqueued = new CountDownLatch(1);
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            enqueued.countDown();
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        AtomicReference<InvokeResult> resultRef = new AtomicReference<>();
        Thread worker = new Thread(() -> resultRef.set(
                executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse)));
        worker.start();

        assertTrue(enqueued.await(5, TimeUnit.SECONDS), "enqueue never called");
        worker.interrupt();
        worker.join(5_000);

        InvokeResult result = resultRef.get();
        assertNotNull(result, "invoke did not return");
        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals(200, result.getStatusCode());
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("Interrupted"));
    }

    @Test
    void eventInvocation_answers202AndRoutesTheResultToDestinations() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService routingExecutor =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router));

        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-async", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult expected = new InvokeResult(200, null, "{\"ok\":true}".getBytes(), null, "req-async");
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.getResultFuture().complete(expected);
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(inv -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), isNull());

        byte[] payload = "{}".getBytes();
        InvokeResult result = routingExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        verify(router).route(fn, payload, expected, 1, 0, null);
    }

    @Test
    void eventInvocation_retriesFailedInvocationUpToMaximumRetryAttempts() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = mock(LambdaService.class);
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(2);
        config.setMaximumEventAgeInSeconds(21600);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);

        LambdaExecutorService retryExecutor =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                        concurrencyLimiter, router, lambdaService));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-retry", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult failureResult = new InvokeResult(200, "Unhandled",
                "{\"errorMessage\":\"fails\"}".getBytes(), null, "req-retry");
        doAnswer(invocation -> {
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failureResult);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        verify(rtas, times(3)).enqueue(any(PendingInvocation.class));
        verify(router).route(eq(fn), eq(payload), eq(failureResult), eq(3), eq(0), isNull());
    }

    @Test
    void eventInvocation_stopsRetryingWhenMaxEventAgeExceeded() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = mock(LambdaService.class);
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(2);
        config.setMaximumEventAgeInSeconds(0);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);
        LambdaExecutorService retryExecutor =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                        concurrencyLimiter, router, lambdaService));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        verify(warmPool, never()).acquire(any(), any());
        ArgumentCaptor<InvokeResult> resultCaptor = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), resultCaptor.capture(), eq(0), eq(0), isNull());
        assertTrue(new String(resultCaptor.getValue().getPayload()).contains("EventAgeExceeded"),
                "an event that expires before execution needs an expiration result");
    }

    @Test
    void eventInvocation_preservesLastAttemptWhenAgeExpiresBetweenAttempts() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = mock(LambdaService.class);
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(2);
        config.setMaximumEventAgeInSeconds(1);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);
        MutableClock clock = new MutableClock();
        LambdaExecutorService retryExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, router, lambdaService, clock, Duration.ZERO));

        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-age-after-failure", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult failedAttempt = new InvokeResult(200, "Unhandled",
                "{\"errorMessage\":\"fails\"}".getBytes(), null, "req-age");
        doAnswer(invocation -> {
            clock.advance(Duration.ofSeconds(1));
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failedAttempt);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        ArgumentCaptor<InvokeResult> resultCaptor = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), resultCaptor.capture(), eq(1), eq(0), isNull());
        assertSame(failedAttempt, resultCaptor.getValue(),
                "age expiration should preserve the last invocation result");
    }

    @Test
    void eventInvocation_waitsLongerBeforeEachRetry() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 21600), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        InvokeResult failure = failedAttempt("req-wait");
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failure);
        Instant start = time.now();

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        time.runDue();
        assertEquals(List.of(start), enqueuedAt);

        time.advance(RETRY_DELAY.minus(TICK));
        assertEquals(1, enqueuedAt.size(), "the first retry waits the whole delay");
        time.advance(TICK);
        assertEquals(2, enqueuedAt.size());

        time.advance(RETRY_DELAY.multipliedBy(2).minus(TICK));
        assertEquals(2, enqueuedAt.size(), "the second retry waits twice the delay");
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        time.advance(TICK);

        assertEquals(List.of(start, start.plus(RETRY_DELAY), start.plus(RETRY_DELAY.multipliedBy(3))), enqueuedAt);
        verify(router).route(eq(fn), eq(payload), eq(failure), eq(3), eq(0), isNull());
    }

    @ParameterizedTest(name = "fails at each of its first {0} starts")
    @ValueSource(ints = {1, 2})
    void anEnvironmentThatFailsBeforeItTakesTheInvocationIsStartedOnceMore(int failures) {
        InvokeResult failed = new InvokeResult(200, "Unhandled", "{\"errorType\":\"Runtime.ExitError\"}".getBytes(), null, "r");
        InvokeResult answered = new InvokeResult(200, null, "{}".getBytes(), null, "r");
        List<ContainerHandle> handles = new ArrayList<>();
        for (int start = 1; start <= 3; start++) {
            RuntimeApiServer runtime = mock(RuntimeApiServer.class);
            when(runtime.isFaulted()).thenReturn(start <= failures);
            ContainerHandle handle = new ContainerHandle("cid-" + start, "test-fn", runtime, ContainerState.WARM);
            stubInvocationResult(handle, start <= failures ? failed : answered);
            handles.add(handle);
        }
        when(warmPool.acquire(eq(fn), any())).thenReturn(handles.get(0), handles.get(1), handles.get(2));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertSame(failures == 1 ? answered : failed, result);
        verify(warmPool, times(2)).acquire(eq(fn), any());
        verify(warmPool).release(handles.get(0));
        verify(warmPool).release(handles.get(1));
    }

    @Test
    void anInvocationARuntimeTookIsNotRunAgainWhenTheRuntimeExits() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        when(runtime.isFaulted()).thenReturn(true);
        when(warmPool.acquire(eq(fn), any())).thenReturn(new ContainerHandle("cid-took-it", "test-fn", runtime, ContainerState.WARM));
        InvokeResult exited = new InvokeResult(200, "Unhandled", "{}".getBytes(), null, "r");
        doAnswer(call -> {
            PendingInvocation invocation = call.getArgument(0);
            invocation.prepareForDispatch();
            invocation.markDispatched();
            invocation.getResultFuture().complete(exited);
            return invocation.getResultFuture();
        }).when(runtime).enqueue(any());

        assertSame(exited, executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));
        verify(warmPool, times(1)).acquire(eq(fn), any());
    }

    @Test
    void theFutureOfAnEventEndsWithItsLastAttempt() {
        LambdaExecutorService retryExecutor = retryingExecutor(null, eventInvokeConfig(2, 21600), RETRY_DELAY);
        InvokeResult failure = failedAttempt("req-future");
        List<Instant> enqueuedAt = failEveryAttempt(mock(RuntimeApiServer.class), failure);

        CompletableFuture<InvokeResult> ended = retryExecutor.invokeEvent(fn, "{}".getBytes(), null);
        time.advance(RETRY_DELAY.multipliedBy(3).minus(TICK));
        assertEquals(2, enqueuedAt.size());
        assertFalse(ended.isDone(), "one more attempt follows");
        time.advance(TICK);

        assertEquals(3, enqueuedAt.size());
        assertSame(failure, ended.getNow(null));
    }

    // Catches: a stack that waits an hour for its custom resource, and never learns why, while the host starts nothing.
    @Test
    void theFutureOfAnEventThatTheHostCannotStartEndsAfterItsAttemptsWithTheReason() {
        LambdaExecutorService retryExecutor = retryingExecutor(null, eventInvokeConfig(2, 21600), RETRY_DELAY);
        when(warmPool.acquire(any(), any())).thenThrow(lostSystemd());

        CompletableFuture<InvokeResult> ended = retryExecutor.invokeEvent(fn, "{}".getBytes(), null);
        time.advance(RETRY_DELAY.multipliedBy(3).minus(TICK));
        assertFalse(ended.isDone(), "one more attempt follows");
        time.advance(TICK);

        verify(warmPool, times(3)).acquire(any(), any());
        InvokeResult result = ended.getNow(null);
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("ServiceException") && payload.contains("launch failed"), payload);
    }

    @Test
    void theFutureOfAnEventEndsWhenItsFunctionIsDeleted() {
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        LambdaExecutorService retryExecutor = retryingExecutor(null, lambdaService, RETRY_DELAY);
        InvokeResult failure = failedAttempt("req-future-deleted");
        failEveryAttempt(mock(RuntimeApiServer.class), failure);

        CompletableFuture<InvokeResult> waiting = retryExecutor.invokeEvent(fn, "{}".getBytes(), null);
        time.runDue();
        retryExecutor.dropPending(fn);
        time.advance(RETRY_DELAY);
        assertSame(failure, waiting.getNow(null));

        when(lambdaService.isLive(fn)).thenReturn(false);
        InvokeResult gone = retryExecutor.invokeEvent(fn, "{}".getBytes(), null).getNow(null);
        assertEquals("Unhandled", gone.getFunctionError());
        assertTrue(new String(gone.getPayload()).contains("Function not found"));
    }

    @Test
    void eventInvocation_releasesTheConcurrencyPermitBetweenAttempts() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor = retryingExecutor(router, eventInvokeConfig(2, 21600), RETRY_DELAY);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(fn)).thenReturn(permit);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        failEveryAttempt(rtas, failedAttempt("req-permit"));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        time.advance(RETRY_DELAY.multipliedBy(3));

        verify(router).route(any(), any(), any(), eq(3), anyInt(), any());
        InOrder inOrder = inOrder(concurrencyLimiter, permit);
        for (int attempt = 1; attempt <= 3; attempt++) {
            inOrder.verify(concurrencyLimiter).acquire(fn);
            inOrder.verify(permit).close();
        }
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    void eventInvocation_throttledRetryPollsAgainWithoutSpendingAnAttempt() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor = retryingExecutor(router, eventInvokeConfig(1, 21600), RETRY_DELAY);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(fn))
                .thenReturn(permit)
                .thenThrow(THROTTLED)
                .thenReturn(permit);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-throttled"));

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        // The first attempt fails and the retry, a minute later, finds the concurrency in use
        time.advance(RETRY_DELAY);
        verify(concurrencyLimiter, times(2)).acquire(fn);

        time.advance(THROTTLED_RETRY_POLL.minus(TICK));
        verify(concurrencyLimiter, times(2)).acquire(fn);
        assertEquals(1, enqueuedAt.size());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());

        time.advance(TICK);
        assertEquals(2, enqueuedAt.size());
        verify(concurrencyLimiter, times(3)).acquire(fn);
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(2), eq(0), isNull());
    }

    @Test
    void eventInvocation_throttledWhenInvoked_isAcceptedAndRunsOnceAPermitFrees() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(0, 21600), retries);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED)
                .thenReturn(permit);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-throttled-invoke"));
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(202, result.getStatusCode());
        assertEquals(List.of(1000L), retries.delays);
        assertEquals(1, enqueuedAt.size());
        verify(concurrencyLimiter, times(2)).acquire(fn);
        verify(permit).close();
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), isNull());
    }

    @Test
    void eventInvocation_throttledWaitsDoubleUpToTheCapAndNeverPassTheEventAge() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(2, 100), retries);
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        // 1 to 16 seconds, then the 30 second cap, bring the event to 91 s of its 100 s age; the last wait ends there.
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 9000L), retries.delays);
        verify(warmPool, never()).acquire(any(), any());
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(0), eq(0), isNull());
        assertTrue(new String(outcome.getValue().getPayload()).contains("EventAgeExceeded"));
    }

    @Test
    void eventInvocation_throttledWaitStartsOverAfterAnAttemptRuns() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(1, 21600), retries);
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED)
                .thenThrow(THROTTLED)
                .thenReturn(() -> { })
                .thenThrow(THROTTLED)
                .thenReturn(() -> { });
        failEveryAttempt(mock(RuntimeApiServer.class), failedAttempt("req-backoff-reset"));
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        retries.runUntil(routed);

        // Two throttled waits, the zero retry delay after the failed attempt, then a fresh one-second wait.
        assertEquals(List.of(1000L, 2000L, 0L, 1000L), retries.delays);
        verify(router).route(eq(fn), any(), any(InvokeResult.class), eq(2), eq(0), isNull());
    }

    @Test
    void eventInvocation_whoseFunctionLookupFails_isRoutedAsAFailedAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        when(lambdaService.findLatest(fn)).thenThrow(new IllegalStateException("store unavailable"));
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, lambdaService, retries);
        CountDownLatch routed = countRoutes(router);

        assertInvokeRoutesUnknownError(retryExecutor, router, retries, routed);
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void eventInvocation_whoseExecutionFails_isRoutedAsAFailedAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(2, 21600), retries);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        when(rtas.hasRuntimePolled()).thenThrow(new IllegalStateException("runtime unavailable"));
        when(warmPool.acquire(eq(fn), any())).thenReturn(new ContainerHandle("cid-broken", "test-fn", rtas, ContainerState.WARM));
        CountDownLatch routed = countRoutes(router);

        assertInvokeRoutesUnknownError(retryExecutor, router, retries, routed);
    }

    @Test
    void eventInvocation_throttledWaitStopsAtAnInjectedCap() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(2, 30), retries,
                Duration.ofSeconds(8));
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED);
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 8000L, 7000L), retries.delays);
    }

    @Test
    void eventInvocation_withZeroReservedConcurrency_goesToTheFailureDestinationWithoutAnAttempt() throws Exception {
        fn.setReservedConcurrentExecutions(0);
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        when(lambdaService.findLatest(fn)).thenReturn(Optional.of(fn));
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService zeroExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                new LambdaConcurrencyLimiter(), router, lambdaService, retries.clock, Duration.ZERO,
                LambdaExecutorService.THROTTLED_RETRY_MAX_WAIT, retries));
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        InvokeResult result = zeroExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "the event never reached the failure destination");
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(0), eq(0), isNull());
        assertEquals(429, outcome.getValue().getStatusCode());
        assertEquals("Unhandled", outcome.getValue().getFunctionError());
        assertTrue(new String(outcome.getValue().getPayload()).contains("TooManyRequestsException"));
        assertEquals(List.of(), retries.delays);
        verify(warmPool, never()).acquire(any(), any());
    }

    // Catches: a run started outside Invoke (an event source mapping, a task, a durable step) handing the
    // function's environment to a container although its KMS key cannot decrypt it.
    @Test
    void syncInvocation_whoseEnvironmentKeyIsRefused_answersTheKmsErrorWithoutStartingAContainer() {
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.environmentRefusal(fn)).thenReturn(Optional.of(
                new AwsException("KMSNotFoundException", "the key was not found", 502)));
        LambdaExecutorService keyedExecutor = registerExecutor(new LambdaExecutorService(warmPool,
                JacksonConfig.jsonMapper(), concurrencyLimiter, mock(AsyncInvokeDestinationRouter.class), lambdaService));

        AwsException ex = assertThrows(AwsException.class,
                () -> keyedExecutor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("KMSNotFoundException", ex.getErrorCode());
        assertEquals(502, ex.getHttpStatus());
        verify(warmPool, never()).acquire(any(), any());
    }

    // Catches: an asynchronous attempt starting a function whose environment key is refused, which Invoke
    // alone did not check; the event must carry the error Invoke lists for the key's state (not a placeholder)
    // to its destination once it has waited out its maximum age.
    @Test
    void eventInvocation_whoseEnvironmentKeyIsDisabled_isRoutedWithTheErrorInvokeListsForIt() throws Exception {
        assertRefusedEventIsRoutedWith("KMSDisabledException", "the key is disabled");
    }

    @Test
    void eventInvocation_whoseEnvironmentKeyIsInAnUnusableState_isRoutedWithTheErrorInvokeListsForIt()
            throws Exception {
        assertRefusedEventIsRoutedWith("KMSInvalidStateException", "the key is pending deletion");
    }

    @Test
    void eventInvocation_whoseEnvironmentKeyIsMissing_isRoutedWithTheErrorInvokeListsForIt() throws Exception {
        assertRefusedEventIsRoutedWith("KMSNotFoundException", "the key was not found");
    }

    // Catches: an event dropped for a key that is enabled again before the event's maximum age.
    @Test
    void eventInvocation_whoseEnvironmentKeyIsUsableAgain_runsWhenTheKeyIsBack() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(1, 21600);
        AwsException refusal = new AwsException("KMSDisabledException", "the key is disabled", 502);
        when(lambdaService.environmentRefusal(fn)).thenReturn(Optional.of(refusal), Optional.of(refusal),
                Optional.empty());
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, lambdaService, retries);
        failEveryAttempt(mock(RuntimeApiServer.class), failedAttempt("req-key-back"));
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        retries.runUntil(routed);

        // Two waits for the key, then the zero retry delay after the first run, which failed.
        assertEquals(List.of(1000L, 2000L, 0L), retries.delays);
        verify(router).route(eq(fn), any(), any(InvokeResult.class), eq(2), eq(0), isNull());
    }

    // Catches: a DryRun, which decrypts nothing, asking about the key.
    @Test
    void dryRunInvocation_whoseEnvironmentKeyIsRefused_stillAnswers204() {
        LambdaService lambdaService = mock(LambdaService.class);
        LambdaExecutorService keyedExecutor = registerExecutor(new LambdaExecutorService(warmPool,
                JacksonConfig.jsonMapper(), concurrencyLimiter, mock(AsyncInvokeDestinationRouter.class), lambdaService));

        InvokeResult result = keyedExecutor.invoke(fn, "{}".getBytes(), InvocationType.DryRun);

        assertEquals(204, result.getStatusCode());
        verify(lambdaService, never()).environmentRefusal(any());
        verify(warmPool, never()).acquire(any(), any());
    }

    // Catches: a refused run taking the one provisioned environment and not giving it back, so the next call after
    // the key is enabled again finds none and starts a cold one.
    @Test
    void eventInvocation_whoseEnvironmentKeyIsRefused_keepsTheProvisionedEnvironmentForTheRunAfterTheKeyIsBack() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        AwsException refusal = new AwsException("KMSDisabledException", "the key is disabled", 502);
        when(lambdaService.environmentRefusal(fn)).thenReturn(Optional.of(refusal), Optional.empty());
        LambdaExecutorService timed = timedExecutor(router, lambdaService, RETRY_DELAY);
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle environment = new ContainerHandle("cid-provisioned", "test-fn", runtime, ContainerState.WARM);
        AtomicReference<ContainerHandle> idle = new AtomicReference<>(environment);
        when(warmPool.acquireProvisioned(fn, "live")).thenAnswer(call -> idle.getAndSet(null));
        doAnswer(call -> {
            idle.set(call.getArgument(0));
            return null;
        }).when(warmPool).release(environment);
        when(concurrencyLimiter.acquireProvisioned(any())).thenReturn(() -> {});
        InvokeResult success = new InvokeResult(200, null, "{}".getBytes(), null, "request");
        doAnswer(call -> {
            PendingInvocation pending = call.getArgument(0);
            pending.getResultFuture().complete(success);
            return pending.getResultFuture();
        }).when(runtime).enqueue(any());

        assertEquals(202, timed.invoke(fn, "{}".getBytes(), InvocationType.Event, 0, "live").getStatusCode());
        time.runDue();

        verify(warmPool, never()).acquireProvisioned(any(), any());
        assertSame(environment, idle.get());
        verify(runtime, never()).enqueue(any());

        time.advance(THROTTLED_RETRY_POLL);

        verify(warmPool).acquireProvisioned(fn, "live");
        verify(runtime).enqueue(any());
        verify(warmPool, never()).acquire(any(), any());
        verify(router).route(eq(fn), any(), eq(success), eq(1), eq(0), eq("live"));
        assertSame(environment, idle.get());
    }

    // Catches: a call that the key refuses taking provisioned capacity or a permit before it is turned away.
    @Test
    void syncInvocation_whoseEnvironmentKeyIsRefused_takesNeitherProvisionedEnvironmentNorPermit() {
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.environmentRefusal(fn)).thenReturn(Optional.of(
                new AwsException("KMSDisabledException", "the key is disabled", 502)));
        LambdaExecutorService keyedExecutor = registerExecutor(new LambdaExecutorService(warmPool,
                JacksonConfig.jsonMapper(), concurrencyLimiter, mock(AsyncInvokeDestinationRouter.class), lambdaService));

        AwsException ex = assertThrows(AwsException.class,
                () -> keyedExecutor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, "live"));

        assertEquals("KMSDisabledException", ex.getErrorCode());
        verify(warmPool, never()).acquireProvisioned(any(), any());
        verify(concurrencyLimiter, never()).acquire(any());
        verify(concurrencyLimiter, never()).acquireProvisioned(any());
    }

    // Catches: an event of a published version asking about the key of the function's latest version, which may be
    // another key than the one the version was published with.
    @Test
    void eventInvocation_ofAVersionWhoseKeyIsRefused_waitsEvenWhenTheLatestKeyIsUsable() {
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("test-fn");
        version.setFunctionArn(fn.getFunctionArn());
        version.setVersion("3");
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.isLive(version)).thenReturn(true);
        when(lambdaService.findLatest(version)).thenReturn(Optional.of(fn));
        when(lambdaService.environmentRefusal(version)).thenReturn(Optional.of(
                new AwsException("KMSDisabledException", "the key is disabled", 502)));
        LambdaExecutorService timed = timedExecutor(mock(AsyncInvokeDestinationRouter.class), lambdaService, RETRY_DELAY);

        assertEquals(202, timed.invoke(version, "{}".getBytes(), InvocationType.Event).getStatusCode());
        time.runDue();

        verify(lambdaService).environmentRefusal(version);
        verify(lambdaService, never()).environmentRefusal(fn);
        verify(warmPool, never()).acquire(any(), any());
        assertEquals(1, time.pendingTasks());
    }

    // Catches: a key that goes unusable between the check and the start of a cold environment answered as a failure of
    // the function's init, which Lambda does not do for a key it cannot use.
    @Test
    void syncInvocation_whoseKeyIsRefusedAtTheStartOfTheEnvironment_answersTheKmsError() {
        when(warmPool.acquire(eq(fn), any())).thenThrow(new IllegalStateException("launch failed",
                new EnvironmentKeyRefusedException(new AwsException("KMSDisabledException", "the key is disabled", 502))));

        AwsException ex = assertThrows(AwsException.class,
                () -> executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("KMSDisabledException", ex.getErrorCode());
        assertEquals(502, ex.getHttpStatus());
    }

    @Test
    void syncInvocation_whoseFileSystemIsRefusedAtTheStartOfTheEnvironment_answersTheMountError() {
        when(warmPool.acquire(eq(fn), any())).thenThrow(new IllegalStateException("launch failed",
                new FileSystemMountException("arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-1",
                        "access denied by server")));

        AwsException ex = assertThrows(AwsException.class,
                () -> executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("EFSMountFailureException", ex.getErrorCode());
        assertEquals(403, ex.getHttpStatus());
    }

    @Test
    void eventInvocation_whoseKeyIsRefusedAtTheStartOfTheEnvironment_waitsForTheKeyWithoutSpendingAnAttempt()
            throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(0, 21600), retries);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-key-at-start"));
        ContainerHandle handle = warmPool.acquire(fn, null);
        when(warmPool.acquire(any(), any()))
                .thenThrow(new IllegalStateException("launch failed", new EnvironmentKeyRefusedException(
                        new AwsException("KMSDisabledException", "the key is disabled", 502))))
                .thenReturn(handle);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(1000L), retries.delays);
        assertEquals(1, enqueuedAt.size());
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), isNull());
    }

    private static RuntimeException lostSystemd() {
        return new IllegalStateException("launch failed", new InternalServerErrorException("runc create failed: unable to "
                + "start container process: unable to apply cgroup configuration: unable to start unit \"docker-1.scope\" "
                + "(properties []): Remote peer disconnected: unknown"));
    }

    // Catches: a start that failed for the host's sake answered as an error of the function, which callers do not retry.
    @Test
    void syncInvocation_thatTheHostCouldNotStart_answersServiceException() {
        when(warmPool.acquire(eq(fn), any())).thenThrow(lostSystemd());

        AwsException ex = assertThrows(AwsException.class,
                () -> executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("ServiceException", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
        verify(warmPool).acquire(eq(fn), any());
    }

    @Test
    void syncInvocation_whoseStartFailsForAnotherReason_staysAnInitError() {
        when(warmPool.acquire(eq(fn), any())).thenThrow(new IllegalStateException("launch failed",
                new InternalServerErrorException("runc create failed: exec format error: unknown")));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("Lambda.InitError"));
    }

    // Catches: an event dropped, or one of its attempts spent, because the host could not start its function for a while.
    @Test
    void eventInvocation_thatTheHostCannotStartForAWhile_runsAfterwardsWithoutSpendingAnAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(0, 21600), retries);
        List<Instant> enqueuedAt = failEveryAttempt(mock(RuntimeApiServer.class), failedAttempt("req-host"));
        ContainerHandle handle = warmPool.acquire(fn, null);
        when(warmPool.acquire(any(), any())).thenThrow(lostSystemd(), lostSystemd()).thenReturn(handle);
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(1000L, 2000L), retries.delays);
        assertEquals(1, enqueuedAt.size());
        verify(router).route(eq(fn), any(), any(InvokeResult.class), eq(1), eq(0), isNull());
    }

    // Catches: a launch refused by Lambda's Docker budget answered as an Unhandled function error
    // instead of the throttle an SDK backs off from, or the refusal lost when the launch wraps it.
    @Test
    void syncInvocation_overTheDockerBudget_answersTooManyRequests() {
        when(warmPool.acquire(eq(fn), any())).thenThrow(
                new IllegalStateException("launch failed", new DockerCapacityExceededException("lambda", 2)));

        AwsException ex = assertThrows(AwsException.class,
                () -> executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("TooManyRequestsException", ex.getErrorCode());
        assertEquals(429, ex.getHttpStatus());
    }

    // Catches: an event refused by Lambda's Docker budget routed as a failure, or retried at once
    // instead of backed off like a throttled one without spending an attempt.
    @Test
    void eventInvocation_overTheDockerBudget_backsOffWithoutSpendingAnAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(0, 21600), retries);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-over-budget"));
        ContainerHandle handle = warmPool.acquire(fn, null);
        when(warmPool.acquire(any(), any()))
                .thenThrow(new DockerCapacityExceededException("lambda", 2))
                .thenReturn(handle);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(1000L), retries.delays);
        assertEquals(1, enqueuedAt.size());
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), isNull());
    }

    @Test
    void syncInvocation_withZeroReservedConcurrency_isThrottled() {
        fn.setReservedConcurrentExecutions(0);
        LambdaExecutorService zeroExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                new LambdaConcurrencyLimiter()));

        AwsException ex = assertThrows(AwsException.class,
                () -> zeroExecutor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("TooManyRequestsException", ex.getErrorCode());
        assertEquals(429, ex.getHttpStatus());
        verify(warmPool, never()).acquire(any(), any());
    }

    @Test
    void eventInvocation_expiryDuringTheRetryWaitRoutesTheLastAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        Duration maximumEventAge = Duration.ofSeconds(1);
        LambdaExecutorService retryExecutor = retryingExecutor(router,
                eventInvokeConfig(2, (int) maximumEventAge.toSeconds()), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        InvokeResult failure = failedAttempt("req-expiry");
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failure);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        time.advance(maximumEventAge.minus(TICK));
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());

        // The retry wait ends when the event expires, not after the full delay
        time.advance(TICK);
        verify(router).route(eq(fn), eq(payload), eq(failure), eq(1), eq(0), isNull());

        time.advance(RETRY_DELAY);
        assertEquals(1, enqueuedAt.size());
        assertEquals(0, time.pendingTasks());
    }

    @Test
    void eventInvocation_resetDropsAPendingRetry() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 21600), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-reset", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-reset");
        doAnswer(invocation -> {
            retryExecutor.clear();
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        time.runDue();
        assertEquals(1, time.pendingTasks(), "the retry is waiting for its delay");

        time.advance(RETRY_DELAY);

        assertEquals(0, time.pendingTasks());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_resetDropsAPendingRetryBeforeStorageIsWiped() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 21600), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-before-reset", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-before-reset");
        doAnswer(invocation -> {
            retryExecutor.beforeReset();
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        time.runDue();
        assertEquals(1, time.pendingTasks(), "the retry is waiting for its delay");

        time.advance(RETRY_DELAY);

        assertEquals(0, time.pendingTasks());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    // Catches: a retry that still runs a closed account's function, and a purge that drops another account's retry.
    @ParameterizedTest
    @CsvSource({"000000000000, 1", "222222222222, 2"})
    void eventInvocation_purgeDropsThePendingRetriesOfItsAccountOnly(String purgedAccount, int attempts) {
        LambdaExecutorService retryExecutor = retryingExecutor(mock(AsyncInvokeDestinationRouter.class),
                eventInvokeConfig(2, 21600), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Instant> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-purged"));
        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        time.runDue();
        assertEquals(1, time.pendingTasks(), "the retry is waiting for its delay");

        retryExecutor.purgeAccount(purgedAccount);
        time.advance(RETRY_DELAY);

        assertEquals(attempts, enqueuedAt.size());
    }

    @Test
    void eventInvocation_dropsThePendingRetryOfADeletedFunction() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor = retryingExecutor(router, eventInvokeConfig(2, 21600), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-deleted", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-deleted");
        doAnswer(invocation -> {
            retryExecutor.dropPending(fn);
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        time.runDue();
        assertEquals(1, time.pendingTasks(), "the retry is waiting for its delay");

        time.advance(RETRY_DELAY);

        assertEquals(0, time.pendingTasks());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_dropsTheExpiringEventOfADeletedFunction() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        Duration maximumEventAge = Duration.ofSeconds(1);
        LambdaExecutorService retryExecutor = retryingExecutor(router,
                eventInvokeConfig(2, (int) maximumEventAge.toSeconds()), RETRY_DELAY);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-deleted-expiry", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-deleted-expiry");
        doAnswer(invocation -> {
            retryExecutor.dropPending(fn);
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        time.runDue();
        assertEquals(1, time.pendingTasks(), "the event is waiting to expire");

        time.advance(maximumEventAge);

        assertEquals(0, time.pendingTasks());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_ofAFunctionDeletedAfterItWasResolved_isDroppedWithoutAnAttempt() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        LambdaExecutorService retryExecutor = retryingExecutor(router, lambdaService, Duration.ZERO);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        failEveryAttempt(rtas, failedAttempt("req-deleted-before-invoke"));
        // DeleteFunction ran between the caller resolving fn and this invoke: the function has left
        // the store and its deletion count has already moved.
        when(lambdaService.isLive(fn)).thenReturn(false);
        retryExecutor.dropPending(fn);

        InvokeResult result = retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertEquals(0, time.pendingTasks(), "no attempt may be handed to the executor");
        verify(warmPool, never()).acquire(any(), any());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(concurrencyLimiter, never()).acquire(any());
    }

    @Test
    void exceptionDuringInvocation_destroysHandle_doesNotRelease() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-exc", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any(), any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.getResultFuture().completeExceptionally(new RuntimeException("runtime crash"));
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals(200, result.getStatusCode());
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("InvocationError"));
    }

    // Catches: an invocation that ran not counted for the function metrics, or counted without how long it took.
    @Test
    void syncInvocation_isCountedWithTheTimeTheRuntimeTookToAnswer() {
        LambdaInvocationActivity activity = new LambdaInvocationActivity();
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        when(warmPool.acquire(any(), any())).thenReturn(new ContainerHandle("cid-metric", "test-fn", rtas, ContainerState.WARM));
        dispatchAndCompleteAfter(rtas, Duration.ofMillis(400), "req-metric");

        activityExecutor(activity).invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        LambdaInvocationActivity.Snapshot own = ownSeries(activity);
        assertEquals(1, own.invocations());
        assertEquals(0, own.errors());
        assertEquals(1, own.durations().count());
        assertEquals(400, own.durations().sum());
        assertEquals(1, own.concurrent());
    }

    // Catches: a function error answered with a 200 counted as a success in Errors.
    @Test
    void syncInvocation_thatEndsInAFunctionError_isCountedAsAnError() {
        LambdaInvocationActivity activity = new LambdaInvocationActivity();
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        when(warmPool.acquire(any(), any())).thenReturn(new ContainerHandle("cid-error", "test-fn", rtas, ContainerState.WARM));
        failEveryAttempt(rtas, failedAttempt("req-error"));

        activityExecutor(activity).invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        LambdaInvocationActivity.Snapshot own = ownSeries(activity);
        assertEquals(1, own.invocations());
        assertEquals(1, own.errors());
    }

    // Catches: a timed out invocation missing from Errors, or its duration not the function's timeout.
    @Test
    void syncInvocation_thatTimesOut_isCountedAsAnErrorWithTheTimeoutAsItsDuration() {
        LambdaInvocationActivity activity = new LambdaInvocationActivity();
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        when(warmPool.acquire(any(), any())).thenReturn(new ContainerHandle("cid-slow", "test-fn", rtas, ContainerState.WARM));
        dispatchAndCompleteAfter(rtas, Duration.ofMillis(1200), "req-slow");

        activityExecutor(activity).invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        LambdaInvocationActivity.Snapshot own = ownSeries(activity);
        assertEquals(1, own.invocations());
        assertEquals(1, own.errors());
        assertEquals(1000, own.durations().sum());
    }

    // Catches: a request the concurrency limit turned away missing from Throttles, or counted as an invocation.
    @Test
    void syncInvocation_overTheConcurrencyLimit_isCountedAsThrottledNotInvoked() {
        LambdaInvocationActivity activity = new LambdaInvocationActivity();
        when(concurrencyLimiter.acquire(any())).thenThrow(THROTTLED);

        assertThrows(AwsException.class,
                () -> activityExecutor(activity).invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        LambdaInvocationActivity.Snapshot own = ownSeries(activity);
        assertEquals(1, own.throttles());
        assertEquals(0, own.invocations());
        assertEquals(0, own.concurrent());
    }

    // Catches: a run on provisioned concurrency and one that spilled over counted alike.
    @Test
    void syncInvocations_ofAnAliasWithProvisionedConcurrency_areCountedByWhatTheyRanOn() {
        fn.setVersion("1");
        LambdaInvocationActivity activity = new LambdaInvocationActivity();
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-metric", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.configuredProvisionedConcurrency(fn, "live")).thenReturn(1);
        when(warmPool.acquireProvisioned(fn, "live")).thenReturn(handle).thenReturn(null);
        when(concurrencyLimiter.acquireProvisioned(fn)).thenReturn(() -> {});
        when(warmPool.acquire(fn, "live")).thenReturn(handle);
        dispatchAndCompleteAfter(rtas, Duration.ofMillis(400), "req-metric");
        LambdaExecutorService executor = activityExecutor(activity);

        for (int run = 0; run < 2; run++) {
            executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, "live");
        }

        Map<String, MetricSamples> provisioned = functionSeries(activity)
                .get(new LambdaInvocationActivity.Dimensions("test-fn:live", null)).provisioned();
        assertEquals(1, provisioned.get("ProvisionedConcurrencyInvocations").sum());
        assertEquals(1, provisioned.get("ProvisionedConcurrencySpilloverInvocations").sum());
        assertEquals(1, provisioned.get("ProvisionedConcurrentExecutions").sum(), "nothing used it at the second run");
    }

    // Catches: a launch refused by Lambda's Docker budget missing from Throttles, or leaving its place in the concurrency.
    @Test
    void syncInvocation_overTheDockerBudget_isCountedAsThrottledAndReleasesItsConcurrency() {
        LambdaInvocationActivity activity = new LambdaInvocationActivity();
        when(warmPool.acquire(eq(fn), any())).thenThrow(
                new IllegalStateException("launch failed", new DockerCapacityExceededException("lambda", 2)));

        assertThrows(AwsException.class,
                () -> activityExecutor(activity).invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        LambdaInvocationActivity.Snapshot own = ownSeries(activity);
        assertEquals(1, own.throttles());
        assertEquals(0, own.invocations());
        assertEquals(List.of(), activity.drain(), "nothing stays in flight once the request was refused");
    }

    private LambdaExecutorService activityExecutor(LambdaInvocationActivity activity) {
        return registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, null,
                null, time.clock(), RETRY_DELAY, time.newScheduler(), new TimelineInvocationTimer(time), activity));
    }

    /** What the function's own series saw; draining it leaves what is still running for the next call. */
    private static LambdaInvocationActivity.Snapshot ownSeries(LambdaInvocationActivity activity) {
        return functionSeries(activity).get(LambdaInvocationActivity.Dimensions.NONE);
    }

    private static Map<LambdaInvocationActivity.Dimensions, LambdaInvocationActivity.Snapshot> functionSeries(
            LambdaInvocationActivity activity) {
        return activity.drain().stream()
                .filter(drained -> "test-fn".equals(drained.subject().functionName())).findFirst().orElseThrow()
                .series();
    }

    private LambdaExecutorService retryingExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                   Duration asyncRetryDelay) {
        return timedExecutor(router, lambdaService, asyncRetryDelay);
    }

    /**
     * An executor on the test's timeline: an Event invocation's first attempt waits for the timeline to
     * run it, and timeouts and retry delays pass only as the timeline advances.
     */
    private LambdaExecutorService timedExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                Duration asyncRetryDelay) {
        return registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router,
                lambdaService, time.clock(), asyncRetryDelay, time.newScheduler(), new TimelineInvocationTimer(time)));
    }

    private Duration elapsed() {
        return Duration.between(TestTime.DEFAULT_START, time.now());
    }

    /** Has the runtime take each invocation at once and answer it {@code delay} later. */
    private void dispatchAndCompleteAfter(RuntimeApiServer rtas, Duration delay, String requestId) {
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.prepareForDispatch();
            pi.markDispatched();
            time.scheduler().schedule(() -> pi.getResultFuture().complete(
                    new InvokeResult(200, null, "{\"ok\":true}".getBytes(), null, requestId)),
                    delay.toMillis(), TimeUnit.MILLISECONDS);
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));
    }

    private LambdaExecutorService manualRetryExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                      ManualRetries retries) {
        return manualRetryExecutor(router, lambdaService, retries, LambdaExecutorService.THROTTLED_RETRY_MAX_WAIT);
    }

    private LambdaExecutorService manualRetryExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                      ManualRetries retries, Duration throttledRetryMaxWait) {
        return registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router,
                lambdaService, retries.clock, Duration.ZERO, throttledRetryMaxWait, retries));
    }

    private LambdaService eventInvokeConfig(int maximumRetryAttempts, int maximumEventAgeInSeconds) {
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(maximumRetryAttempts);
        config.setMaximumEventAgeInSeconds(maximumEventAgeInSeconds);
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);
        return lambdaService;
    }

    private static InvokeResult failedAttempt(String requestId) {
        return new InvokeResult(200, "Unhandled", "{\"errorMessage\":\"fails\"}".getBytes(), null, requestId);
    }

    /** Makes every attempt fail with {@code failure}; the list records when each one reached the runtime. */
    private List<Instant> failEveryAttempt(RuntimeApiServer rtas, InvokeResult failure) {
        ContainerHandle handle = new ContainerHandle("cid-failing", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any(), any())).thenReturn(handle);
        List<Instant> enqueuedAt = new ArrayList<>();
        doAnswer(invocation -> {
            enqueuedAt.add(time.now());
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));
        return enqueuedAt;
    }

    /**
     * Queues each retry the executor schedules instead of starting a timer, recording its delay; running a
     * queued retry first moves the clock on by that delay, so a whole sequence of waits plays out at once.
     */
    private static final class ManualRetries implements DelayedTaskScheduler {
        private final ManualClock clock = new ManualClock(Instant.parse("2026-01-01T00:00:00Z"));
        private final List<Long> delays = new CopyOnWriteArrayList<>();
        private final BlockingQueue<Runnable> due = new LinkedBlockingQueue<>();

        @Override
        public void schedule(Runnable task, long delayMs) {
            delays.add(delayMs);
            due.add(() -> {
                clock.advance(Duration.ofMillis(delayMs));
                task.run();
            });
        }

        void runUntil(CountDownLatch routed) throws InterruptedException {
            while (routed.getCount() > 0) {
                Runnable next = due.poll(5, TimeUnit.SECONDS);
                assertNotNull(next, "the event was neither routed nor scheduled again");
                next.run();
            }
        }
    }

    private void assertInvokeRoutesUnknownError(LambdaExecutorService retryExecutor, AsyncInvokeDestinationRouter router,
                                                ManualRetries retries, CountDownLatch routed) throws InterruptedException {
        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "the event was lost");
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(1), eq(0), isNull());
        assertEquals(500, outcome.getValue().getStatusCode());
        assertTrue(new String(outcome.getValue().getPayload()).contains("Lambda.UnknownError"));
        assertEquals(List.of(), retries.delays);
    }

    private void assertRefusedEventIsRoutedWith(String errorCode, String message) throws InterruptedException {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 30);
        when(lambdaService.findLatest(fn)).thenReturn(Optional.of(fn));
        when(lambdaService.environmentRefusal(fn)).thenReturn(Optional.of(new AwsException(errorCode, message, 502)));
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, lambdaService, retries,
                Duration.ofSeconds(8));
        CountDownLatch routed = countRoutes(router);
        byte[] payload = "{}".getBytes();

        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(202, result.getStatusCode());
        // The event waits for the key as a throttled one does, with no attempt spent, until its maximum age.
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 8000L, 7000L), retries.delays);
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(0), eq(0), isNull());
        assertEquals(502, outcome.getValue().getStatusCode());
        assertEquals("Unhandled", outcome.getValue().getFunctionError());
        String body = new String(outcome.getValue().getPayload());
        assertTrue(body.contains(errorCode), body);
        assertTrue(body.contains(message), body);
        assertFalse(body.contains("Lambda.UnknownError"), body);
        verify(warmPool, never()).acquire(any(), any());
    }

    private static CountDownLatch countRoutes(AsyncInvokeDestinationRouter router) {
        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());
        return routed;
    }
}
