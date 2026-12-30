package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Which status changes {@link StepFunctionsService} hands to the {@link StepFunctionsEventPublisher},
 * over a real service with in-memory stores, a mocked {@link AslExecutor} and a mocked publisher.
 * The executor's completion callback is captured and invoked by the test, standing in for the worker
 * thread, so the cases where no event may be published are checked directly instead of by waiting
 * on an empty queue.
 */
class StepFunctionsServiceExecutionEventsTest {

    private static final String REGION = "us-east-1";
    private static final String STANDARD_SM_ARN = "arn:aws:states:us-east-1:000000000000:stateMachine:standard-sm";
    private static final String EXPRESS_SM_ARN = "arn:aws:states:us-east-1:000000000000:stateMachine:express-sm";

    private AslExecutor executor;
    private StepFunctionsEventPublisher publisher;
    // The status at the moment of each publish: the service hands over the live Execution, which
    // later transitions keep mutating.
    private final List<String> publishedStatuses = new ArrayList<>();
    private final AccountAwareStorageBackend<Execution> executions =
            AccountAwareStorageBackend.inMemory("000000000000");
    private final AccountAwareStorageBackend<MapRun> mapRuns = AccountAwareStorageBackend.inMemory("000000000000");

    private StepFunctionsService buildService() {
        AccountAwareStorageBackend<StateMachine> smStore = AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<Activity> actStore = AccountAwareStorageBackend.inMemory("000000000000");

        StorageFactory factory = mock(StorageFactory.class);
        doReturn(smStore).doReturn(executions).doReturn(actStore).doReturn(mapRuns).doReturn(mapRuns)
                .when(factory).create(anyString(), anyString(), any());

        RegionResolver region = mock(RegionResolver.class);
        when(region.buildArn(eq("states"), any(), anyString()))
                .thenAnswer(i -> "arn:aws:states:us-east-1:000000000000:" + i.getArgument(2));

        executor = mock(AslExecutor.class);
        publisher = mock(StepFunctionsEventPublisher.class);
        doAnswer(i -> publishedStatuses.add(i.<Execution>getArgument(0).getStatus()))
                .when(publisher).emitStatusChange(any(), anyBoolean());
        StepFunctionsService service = new StepFunctionsService(factory, region, executor, JacksonConfig.jsonMapper(),
                mock(SfnMockLoader.class), publisher, mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class));

        smStore.put(STANDARD_SM_ARN, stateMachine(STANDARD_SM_ARN, "standard-sm", "STANDARD"));
        smStore.put(EXPRESS_SM_ARN, stateMachine(EXPRESS_SM_ARN, "express-sm", "EXPRESS"));
        return service;
    }

    private static StateMachine stateMachine(String arn, String name, String type) {
        StateMachine sm = new StateMachine();
        sm.setStateMachineArn(arn);
        sm.setName(name);
        sm.setRoleArn("arn:aws:iam::000000000000:role/r");
        sm.setType(type);
        sm.setDefinition("{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}");
        return sm;
    }

    @SuppressWarnings("unchecked")
    private BiConsumer<Execution, List<HistoryEvent>> completionCallback() {
        ArgumentCaptor<BiConsumer<Execution, List<HistoryEvent>>> callback = ArgumentCaptor.forClass(BiConsumer.class);
        verify(executor).executeAsync(any(), any(), any(), any(), any(), callback.capture());
        return callback.getValue();
    }

    @Test
    void standardExecutionPublishesRunningThenItsTerminalStatus() {
        StepFunctionsService service = buildService();
        Execution exec = service.startExecution(STANDARD_SM_ARN, "run-1", "{}", REGION);
        BiConsumer<Execution, List<HistoryEvent>> callback = completionCallback();

        exec.setStatus("SUCCEEDED");
        exec.setStopDate(exec.getStartDate() + 1);
        callback.accept(exec, List.of());

        assertEquals(List.of("RUNNING", "SUCCEEDED"), publishedStatuses);
    }

    @Test
    void expressExecutionPublishesNothing() {
        StepFunctionsService service = buildService();
        Execution exec = service.startExecution(EXPRESS_SM_ARN, "run-1", "{}", REGION);
        BiConsumer<Execution, List<HistoryEvent>> callback = completionCallback();

        exec.setStatus("SUCCEEDED");
        exec.setStopDate(exec.getStartDate() + 1);
        callback.accept(exec, List.of());

        verifyNoInteractions(publisher);
    }

    @Test
    void stoppedExecutionPublishesAbortedOnceAndTheWorkerAddsNothing() {
        StepFunctionsService service = buildService();
        Execution exec = service.startExecution(STANDARD_SM_ARN, "run-1", "{}", REGION);
        BiConsumer<Execution, List<HistoryEvent>> callback = completionCallback();

        service.stopExecution(exec.getExecutionArn(), "by test", "Halted");
        // The worker notices the abort and reports through the same callback as any other ending.
        callback.accept(exec, List.of());

        assertEquals(List.of("RUNNING", "ABORTED"), publishedStatuses);
    }

    @Test
    void stoppingAnAlreadyStoppedExecutionPublishesNothingMore() {
        StepFunctionsService service = buildService();
        Execution exec = service.startExecution(STANDARD_SM_ARN, "run-1", "{}", REGION);

        service.stopExecution(exec.getExecutionArn(), null, null);
        service.stopExecution(exec.getExecutionArn(), null, null);

        assertEquals(List.of("RUNNING", "ABORTED"), publishedStatuses);
    }

    // Catches: a worker that ends after its account's records are deleted leaves one of them, or a nested execution.
    @Test
    void aWorkerThatEndsAfterItsAccountIsPurgedStoresNothing() {
        StepFunctionsService service = buildService();
        Execution exec = service.startExecution(STANDARD_SM_ARN, "run-1", "{}", REGION);
        BiConsumer<Execution, List<HistoryEvent>> callback = completionCallback();
        ActiveMapRun opened = mapRun("1", exec);
        service.openMapRun(opened);

        service.purgeAccount("000000000000");
        executions.delete(exec.getExecutionArn());
        mapRuns.delete(opened.mapRunArn());
        callback.accept(exec, List.of());
        service.closeMapRun(opened.mapRunArn(), ActiveMapRun.FAILED);
        service.openMapRun(mapRun("2", exec));
        AwsException nested = assertThrows(AwsException.class,
                () -> service.startExecution(STANDARD_SM_ARN, "nested", "{}", REGION));

        assertEquals("StateMachineDoesNotExist", nested.getErrorCode());
        assertEquals(Set.of(), executions.keysIn("000000000000"));
        assertEquals(Set.of(), mapRuns.keysIn("000000000000"));
    }

    // Catches: a Distributed Map worker that ends after its account is purged opens a run and registers children.
    @Test
    void aMapRunOfAPurgedAccountRegistersNoChild() {
        StepFunctionsService service = buildService();
        String purged = "arn:aws:states:us-east-1:000000000000:mapRun:standard-sm/Map:1";
        String other = "arn:aws:states:us-east-1:222222222222:mapRun:standard-sm/Map:1";
        StateMachine machine = stateMachine(STANDARD_SM_ARN, "standard-sm", "STANDARD");

        service.purgeAccount("000000000000");
        service.openMapRunChildren(purged);
        service.openMapRunChildren(other);

        assertNull(service.startMapRunChild(purged,
                child("arn:aws:states:us-east-1:000000000000:execution:standard-sm/Map:c1"), machine, false));
        assertNotNull(service.startMapRunChild(other,
                child("arn:aws:states:us-east-1:222222222222:execution:standard-sm/Map:c1"), machine, false));
    }

    private static ActiveMapRun mapRun(String name, Execution execution) {
        return new ActiveMapRun("arn:aws:states:us-east-1:000000000000:mapRun:standard-sm/Map:" + name,
                execution.getExecutionArn(), 1.0, new MapProgress(1, 1, 1, ToleratedFailures.UNDECLARED));
    }

    private static Execution child(String executionArn) {
        Execution child = new Execution();
        child.setExecutionArn(executionArn);
        child.setName("c1");
        child.setStatus("RUNNING");
        return child;
    }

    // Catches: the purge of one account, or one before a reset, keeps an execution from being stored.
    @Test
    void anExecutionIsStoredAsAnotherAccountIsPurgedAndAfterAReset() {
        StepFunctionsService service = buildService();
        service.purgeAccount("222222222222");
        Execution exec = service.startExecution(STANDARD_SM_ARN, "run-1", "{}", REGION);
        assertEquals(Set.of(exec.getExecutionArn()), executions.keysIn("000000000000"));

        service.purgeAccount("000000000000");
        service.clear();
        Execution again = service.startExecution(STANDARD_SM_ARN, "run-2", "{}", REGION);

        assertEquals(Set.of(exec.getExecutionArn(), again.getExecutionArn()), executions.keysIn("000000000000"));
    }
}
