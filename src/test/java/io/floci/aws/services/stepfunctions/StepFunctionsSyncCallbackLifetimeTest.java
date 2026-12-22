package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StepFunctionsSyncCallbackLifetimeTest {
    private static final String OWNER = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String MACHINE = "arn:aws:states:us-east-1:" + OWNER + ":stateMachine:sync";
    private final AslExecutor executor = mock(AslExecutor.class);
    private final AtomicReference<Execution> current = new AtomicReference<>();
    private StepFunctionsService service;
    private AccountAwareStorageBackend<Execution> executions;

    @BeforeEach
    void setup() {
        AccountAwareStorageBackend<StateMachine> machines = AccountAwareStorageBackend.inMemory(OWNER);
        executions = AccountAwareStorageBackend.inMemory(OWNER);
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(machines).doReturn(executions).doReturn(AccountAwareStorageBackend.inMemory(OWNER))
                .when(factory).create(anyString(), anyString(), any());
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(OWNER);
        when(resolver.getRegion()).thenReturn(REGION);
        when(resolver.buildArn(eq("states"), eq(REGION), anyString()))
                .thenAnswer(call -> "arn:aws:states:" + REGION + ":" + OWNER + ":" + call.getArgument(2));
        service = new StepFunctionsService(factory, resolver, executor, JacksonConfig.jsonMapper(),
                mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class),
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn(MACHINE);
        machine.setName("sync");
        machine.setType("EXPRESS");
        machine.setDefinition("{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Succeed\"}}}");
        machines.put(MACHINE, machine);
    }

    @Test
    void callbacksAreLiveOnlyDuringUnstoredSynchronousExecution() {
        doAnswer(call -> {
            Execution execution = call.getArgument(1);
            current.set(execution);
            CompletableFuture<JsonNode> token = token("during", OWNER);
            assertFalse(token.isDone());
            assertTrue(service.sendTaskSuccess("during", "{}"));
            assertTrue(token.isDone());
            execution.setStatus("SUCCEEDED");
            return null;
        }).when(executor).executeSync(any(), any(), anyList(), any(), any(DataKeyRenewal.class), any());

        Execution result = start();

        assertEquals("SUCCEEDED", result.getStatus());
        assertTrue(executions.get(result.getExecutionArn()).isEmpty());
        assertThrows(AwsException.class, () -> service.describeExecution(result.getExecutionArn()));
        assertAborted(token("after", OWNER));
    }

    @Test
    void anotherAccountCannotRegisterAgainstALiveSynchronousExecution() {
        doAnswer(call -> {
            current.set(call.getArgument(1));
            assertAborted(token("foreign", "111111111111"));
            assertFalse(token("owner", OWNER).isDone());
            current.get().setStatus("SUCCEEDED");
            return null;
        }).when(executor).executeSync(any(), any(), anyList(), any(), any(DataKeyRenewal.class), any());
        assertEquals("SUCCEEDED", start().getStatus());
        service.discardPendingToken("owner");
    }

    @Test
    void failedExecutorDoesNotLeaveAnExecutionLive() {
        doAnswer(call -> {
            current.set(call.getArgument(1));
            throw new IllegalStateException("executor failed");
        }).when(executor).executeSync(any(), any(), anyList(), any(), any(DataKeyRenewal.class), any());
        assertThrows(IllegalStateException.class, this::start);
        assertAborted(token("after-exception", OWNER));
    }

    @Test
    void resetClosesLiveExecutionAndItsPendingCallbackWithoutRetainingIt() {
        doAnswer(call -> {
            current.set(call.getArgument(1));
            CompletableFuture<JsonNode> pending = token("before-reset", OWNER);
            assertFalse(pending.isDone());
            service.clear();
            assertInstanceOf(AslExecutor.FailStateException.class,
                    assertThrows(ExecutionException.class, pending::get).getCause());
            assertAborted(token("after-reset", OWNER));
            return null;
        }).when(executor).executeSync(any(), any(), anyList(), any(), any(DataKeyRenewal.class), any());
        Execution result = start();
        assertEquals("ABORTED", result.getStatus());
        assertEquals("States.TaskFailed", result.getError());
        assertNotNull(result.getStopDate());
        assertTrue(executions.get(result.getExecutionArn()).isEmpty());
    }

    @Test
    void resetPreservesAnOutcomeAlreadyPublishedByTheExecutor() {
        doAnswer(call -> {
            current.set(call.getArgument(1));
            current.get().setStatus("SUCCEEDED");
            current.get().setStopDate(7.0);
            service.clear();
            return null;
        }).when(executor).executeSync(any(), any(), anyList(), any(), any(DataKeyRenewal.class), any());
        Execution result = start();
        assertEquals("SUCCEEDED", result.getStatus());
        assertEquals(7.0, result.getStopDate());
        assertNull(result.getError());
    }

    @Test
    void endingOneOfTwoSameArnCallsKeepsTheOtherLive() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(call -> {
            Execution execution = call.getArgument(1);
            current.set(execution);
            int index = calls.getAndIncrement();
            bothStarted.countDown();
            assertTrue((index == 0 ? releaseFirst : releaseSecond).await(10, TimeUnit.SECONDS));
            execution.setStatus("SUCCEEDED");
            return null;
        }).when(executor).executeSync(any(), any(), anyList(), any(), any(DataKeyRenewal.class), any());
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            Future<Execution> first = threads.submit(this::start);
            assertTrue(awaitCalls(calls, 1));
            Future<Execution> second = threads.submit(this::start);
            assertTrue(bothStarted.await(10, TimeUnit.SECONDS));
            try {
                releaseFirst.countDown();
                Execution ended = first.get(10, TimeUnit.SECONDS);
                assertEquals(ended.getExecutionArn(), current.get().getExecutionArn());
                assertFalse(token("second-only", OWNER).isDone());
                releaseSecond.countDown();
                second.get(10, TimeUnit.SECONDS);
                assertAborted(token("both-ended", OWNER));
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
                service.discardPendingToken("second-only");
            }
        }
    }

    private static boolean awaitCalls(AtomicInteger calls, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (calls.get() < count && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return calls.get() >= count;
    }

    private Execution start() {
        return service.startSyncExecution(MACHINE, "same-name", "{}", REGION);
    }

    private CompletableFuture<JsonNode> token(String name, String account) {
        return service.registerPendingToken(name, account, MACHINE, current.get().getExecutionArn());
    }

    private static void assertAborted(CompletableFuture<JsonNode> token) {
        assertInstanceOf(AslExecutor.ExecutionAbortedException.class,
                assertThrows(ExecutionException.class, token::get).getCause());
    }
}
