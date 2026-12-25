package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.OperationEvent;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackOperation;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The operations the statuses of a stack make, in the shape recorded on AWS for DescribeEvents and LastOperations. */
class StackOperationsTest {

    private final Stack stack = new Stack();
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void aCreateIsOneOperationOfTheStacksAndItsResourcesEvents() {
        of("REVIEW_IN_PROGRESS");
        of("CREATE_IN_PROGRESS");
        resource("CREATE_IN_PROGRESS");
        resource("CREATE_COMPLETE");
        of("CREATE_COMPLETE");

        assertEquals(List.of("CREATE_STACK SUCCEEDED"), operations());
        assertEquals(List.of("end SUCCEEDED", "CREATE_COMPLETE", "CREATE_COMPLETE", "CREATE_IN_PROGRESS",
                "CREATE_IN_PROGRESS", "start"), rows(StackOperations.events(stack, stack.operationsSnapshot())));
        assertNull(stack.getEvents().getFirst().getOperationId(), "a change set's placeholder runs no operation");
    }

    @Test
    void anAutomaticRollbackIsAnOperationOfItsOwn() {
        of("CREATE_IN_PROGRESS");
        resource("CREATE_FAILED");
        of("ROLLBACK_IN_PROGRESS");
        resource("DELETE_COMPLETE");
        of("ROLLBACK_COMPLETE");

        assertEquals(List.of("CREATE_STACK FAILED", "ROLLBACK SUCCEEDED"), operations());
        assertEquals(List.of("ROLLBACK", "CREATE_STACK"), latest());
        assertEquals(List.of("end SUCCEEDED", "ROLLBACK_COMPLETE", "DELETE_COMPLETE", "ROLLBACK_IN_PROGRESS", "start",
                        "end FAILED", "CREATE_FAILED", "CREATE_IN_PROGRESS", "start"),
                rows(StackOperations.events(stack, stack.operationsSnapshot())));
        assertEquals(List.of("CREATE_FAILED"), StackOperations.events(stack, stack.operationsSnapshot()).stream()
                .filter(OperationEvent::failure).map(row -> row.progress().getResourceStatus()).toList());
    }

    @Test
    void aFailedStackEventBeforeTheRollbackEndsTheCreate() {
        of("CREATE_IN_PROGRESS");
        of("CREATE_FAILED");
        of("ROLLBACK_IN_PROGRESS");
        of("ROLLBACK_FAILED");

        assertEquals(List.of("CREATE_STACK FAILED", "ROLLBACK FAILED"), operations());
    }

    @Test
    void onFailureDeleteDeletesInAnOperationOfItsOwn() {
        of("CREATE_IN_PROGRESS");
        of("DELETE_IN_PROGRESS");
        of("DELETE_COMPLETE");

        assertEquals(List.of("CREATE_STACK FAILED", "DELETE_STACK SUCCEEDED"), operations());
        assertEquals(List.of("DELETE_STACK"), latest());
    }

    @Test
    void aContinuedRollbackFollowsTheFailedOne() {
        of("UPDATE_IN_PROGRESS");
        of("UPDATE_ROLLBACK_IN_PROGRESS");
        of("UPDATE_ROLLBACK_FAILED");
        StackOperations.begin(stack, StackOperations.CONTINUE_ROLLBACK, tick());
        of("UPDATE_ROLLBACK_IN_PROGRESS");
        of("UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS");
        of("UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("UPDATE_STACK FAILED", "ROLLBACK FAILED", "CONTINUE_ROLLBACK SUCCEEDED"), operations());
        assertEquals(List.of("CONTINUE_ROLLBACK", "ROLLBACK", "UPDATE_STACK"), latest());
        of("UPDATE_IN_PROGRESS");
        of("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS");
        assertEquals(List.of("UPDATE_STACK"), latest());
        assertEquals("UPDATE_STACK IN_PROGRESS", operations().getLast());
        of("UPDATE_COMPLETE");
        assertEquals("UPDATE_STACK SUCCEEDED", operations().getLast());
    }

    @Test
    void anInterruptedImportThatIsSettledDidNotSucceed() {
        of("IMPORT_IN_PROGRESS");
        of("IMPORT_ROLLBACK_COMPLETE");

        assertEquals(List.of("UPDATE_STACK FAILED"), operations());
    }

    @Test
    void aResumedRollbackOrDeleteGoesOnInItsOperation() {
        of("CREATE_IN_PROGRESS");
        of("ROLLBACK_IN_PROGRESS");
        of("ROLLBACK_IN_PROGRESS");
        of("ROLLBACK_COMPLETE");
        of("DELETE_IN_PROGRESS");
        of("DELETE_IN_PROGRESS");
        of("DELETE_FAILED");
        of("DELETE_IN_PROGRESS");

        assertEquals(List.of("CREATE_STACK FAILED", "ROLLBACK SUCCEEDED", "DELETE_STACK FAILED",
                "DELETE_STACK IN_PROGRESS"), operations());
    }

    @Test
    void aCanceledDeleteLeavesTheRunningUpdateItsOperation() {
        of("UPDATE_IN_PROGRESS");
        StackEvent canceled = event("UPDATE_IN_PROGRESS");
        StackOperations.recordCanceledDelete(stack, canceled);
        resource("UPDATE_COMPLETE");
        of("UPDATE_COMPLETE");

        assertEquals(List.of("DELETE_STACK FAILED", "UPDATE_STACK SUCCEEDED"), operations());
        assertEquals(List.of("UPDATE_STACK"), latest());
        List<Instant> times = StackOperations.events(stack, stack.operationsSnapshot()).stream()
                .map(OperationEvent::timestamp).toList();
        List<Instant> newestFirst = new ArrayList<>(times);
        newestFirst.sort(Comparator.reverseOrder());
        assertEquals(newestFirst, times);

        StackEvent again = event("UPDATE_COMPLETE");
        StackOperations.recordCanceledDelete(stack, again);
        assertEquals(List.of("DELETE_STACK"), latest());
    }

    @Test
    void aPageGoesOnAfterTheLastEventWhateverHappenedSince() {
        of("CREATE_IN_PROGRESS");
        for (int i = 0; i < 150; i++) {
            resource("CREATE_COMPLETE");
        }
        List<OperationEvent> all = StackOperations.events(stack, stack.operationsSnapshot());
        StackOperations.Page first = StackOperations.page(stack, all, null);
        assertEquals(all.subList(0, 100), first.events());

        of("CREATE_COMPLETE");
        List<OperationEvent> later = StackOperations.events(stack, stack.operationsSnapshot());
        StackOperations.Page second = StackOperations.page(stack, later, first.nextToken());
        assertEquals(all.subList(100, all.size()), second.events());
        assertNull(second.nextToken());

        for (String token : List.of("not a token", "bm9uZQ")) {
            AwsException refused = assertThrows(AwsException.class, () -> StackOperations.page(stack, all, token));
            assertEquals("ValidationError", refused.getErrorCode());
        }
    }

    @Test
    void aStoredStackKeepsItsOperationsAndAnOlderOneHasNone() throws Exception {
        of("CREATE_IN_PROGRESS");
        of("CREATE_COMPLETE");
        String json = JacksonConfig.jsonMapper().writeValueAsString(stack);

        Stack read = JacksonConfig.jsonMapper().readValue(json, Stack.class);
        StackOperation operation = read.getOperations().getFirst();
        assertEquals("CREATE_STACK SUCCEEDED", operation.getOperationType() + " " + operation.getStatus());
        assertEquals(stack.getOperations().getFirst().getEndTime(), operation.getEndTime());
        assertEquals(rows(StackOperations.events(stack, stack.operationsSnapshot())),
                rows(StackOperations.events(read, read.operationsSnapshot())));

        Stack older = JacksonConfig.jsonMapper().readValue(
                "{\"stackName\":\"s\",\"events\":[{\"eventId\":\"e\",\"resourceStatus\":\"CREATE_COMPLETE\"}]}",
                Stack.class);
        assertEquals(List.of(), older.getOperations());
        assertEquals(List.of(), StackOperations.latest(older));
        assertEquals(List.of(), StackOperations.events(older, older.operationsSnapshot()));
    }

    private void of(String status) {
        record(status, true);
    }

    private void resource(String status) {
        record(status, false);
    }

    private void record(String status, boolean ofTheStack) {
        StackOperations.record(stack, event(status), ofTheStack);
    }

    private StackEvent event(String status) {
        StackEvent event = new StackEvent();
        event.setResourceStatus(status);
        event.setTimestamp(tick());
        return event;
    }

    private Instant tick() {
        now = now.plusMillis(1);
        return now;
    }

    private List<String> operations() {
        return stack.operationsSnapshot().stream()
                .map(operation -> operation.getOperationType() + " " + operation.getStatus()).toList();
    }

    private List<String> latest() {
        return StackOperations.latest(stack).stream().map(StackOperation::getOperationType).toList();
    }

    private static List<String> rows(List<OperationEvent> events) {
        return events.stream().map(row -> row.progress() != null ? row.progress().getResourceStatus()
                : row.end() ? "end " + row.operation().getStatus() : "start").toList();
    }
}
