package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.OperationEvent;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackOperation;
import io.floci.aws.services.cloudformation.model.ValidationFinding;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The operations of a stack, which DescribeEvents reports with their events. The statuses the stack itself goes
 * through say where one begins and ends, so every path that records them, a resumed or an automatic rollback
 * included, is covered. A rollback is an operation of its own: the failed create or update ends as it begins.
 */
final class StackOperations {

    static final String CREATE_STACK = "CREATE_STACK";
    static final String UPDATE_STACK = "UPDATE_STACK";
    static final String DELETE_STACK = "DELETE_STACK";
    static final String ROLLBACK = "ROLLBACK";
    static final String CONTINUE_ROLLBACK = "CONTINUE_ROLLBACK";
    static final String CREATE_CHANGESET = "CREATE_CHANGESET";

    /** How many events DescribeEvents answers at once. */
    static final int PAGE_SIZE = 100;

    private StackOperations() {
    }

    record Page(String stackId, List<OperationEvent> events, String nextToken) {
    }

    /** Begins an operation the stack's next status does not tell from another. */
    static void begin(Stack stack, String type, Instant at) {
        StackOperation last = last(stack);
        if (last != null && last.running()) {
            last.end(false, at);
        }
        stack.getOperations().add(StackOperation.begin(type, at));
    }

    /**
     * Adds {@code event} to the operation it belongs to. Where it is the stack's own, its status may begin that
     * operation, or end it.
     */
    static void record(Stack stack, StackEvent event, boolean ofTheStack) {
        String status = event.getResourceStatus();
        String begun = ofTheStack ? begunBy(status) : null;
        StackOperation current = last(stack);
        if (begun != null && !continues(current, begun)) {
            begin(stack, begun, event.getTimestamp());
            current = last(stack);
        }
        if (current != null) {
            event.setOperationId(current.getOperationId());
            if (ofTheStack && status.endsWith("_FAILED") && !current.getFindings().isEmpty()) {
                event.setDetailedStatus("VALIDATION_FAILED");
            }
        }
        stack.getEvents().add(event);
        if (ofTheStack && current != null && current.running() && !status.endsWith("_IN_PROGRESS")) {
            current.end(succeeded(current.getOperationType(), status), event.getTimestamp());
        }
    }

    /**
     * Adds {@code event} to a delete of its own, which did not run. What the stack does meanwhile goes on, and stays
     * its last operation.
     */
    static void recordCanceledDelete(Stack stack, StackEvent event) {
        StackOperation canceled = StackOperation.begin(DELETE_STACK, event.getTimestamp());
        canceled.end(false, event.getTimestamp());
        event.setOperationId(canceled.getOperationId());
        stack.getEvents().add(event);
        List<StackOperation> operations = stack.getOperations();
        StackOperation last = last(stack);
        operations.add(last != null && last.running() ? operations.size() - 1 : operations.size(), canceled);
    }

    private static boolean succeeded(String type, String status) {
        return switch (type) {
            case DELETE_STACK -> "DELETE_COMPLETE".equals(status);
            case CREATE_STACK, UPDATE_STACK -> status.endsWith("_COMPLETE") && !status.contains("ROLLBACK");
            default -> status.endsWith("_COMPLETE");
        };
    }

    private static String begunBy(String status) {
        return switch (status) {
            case "CREATE_IN_PROGRESS" -> CREATE_STACK;
            case "UPDATE_IN_PROGRESS", "IMPORT_IN_PROGRESS" -> UPDATE_STACK;
            case "DELETE_IN_PROGRESS" -> DELETE_STACK;
            case "ROLLBACK_IN_PROGRESS", "UPDATE_ROLLBACK_IN_PROGRESS", "IMPORT_ROLLBACK_IN_PROGRESS" -> ROLLBACK;
            default -> null;
        };
    }

    /** Whether the stack's {@code current} operation goes on where its status would begin one of {@code type}. */
    private static boolean continues(StackOperation current, String type) {
        return current != null && current.running() && (type.equals(current.getOperationType())
                || ROLLBACK.equals(type) && CONTINUE_ROLLBACK.equals(current.getOperationType()));
    }

    private static StackOperation last(Stack stack) {
        List<StackOperation> operations = stack.getOperations();
        return operations.isEmpty() ? null : operations.getLast();
    }

    /** The stack's last create, update or delete and the rollbacks since, newest first. */
    static List<StackOperation> latest(Stack stack) {
        List<StackOperation> latest = new ArrayList<>();
        for (StackOperation operation : stack.operationsSnapshot().reversed()) {
            latest.add(operation);
            if (!ROLLBACK.equals(operation.getOperationType())
                    && !CONTINUE_ROLLBACK.equals(operation.getOperationType())) {
                break;
            }
        }
        return latest;
    }

    /** The stack's operation {@code operationId} names, or the creation of one of its change sets; null for neither. */
    static StackOperation find(Stack stack, String operationId) {
        for (StackOperation operation : stack.operationsSnapshot()) {
            if (operationId.equals(operation.getOperationId())) {
                return operation;
            }
        }
        for (ChangeSet changeSet : stack.changeSetsSnapshot().values()) {
            StackOperation creation = changeSet.getCreation();
            if (creation != null && operationId.equals(creation.getOperationId())) {
                return creation;
            }
        }
        return null;
    }

    /** The events of {@code operations}, which are in the order they began, newest first. */
    static List<OperationEvent> events(Stack stack, List<StackOperation> operations) {
        // An operation ends after its last event is recorded, so one read as ended first has all of them.
        Set<StackOperation> ended = operations.stream().filter(operation -> !operation.running())
                .collect(Collectors.toSet());
        Map<String, List<StackEvent>> progress = new HashMap<>();
        for (StackEvent event : stack.eventsSnapshot()) {
            if (event.getOperationId() != null) {
                progress.computeIfAbsent(event.getOperationId(), id -> new ArrayList<>()).add(event);
            }
        }
        List<OperationEvent> events = new ArrayList<>();
        for (StackOperation operation : operations) {
            events.add(OperationEvent.started(operation));
            for (ValidationFinding finding : operation.getFindings()) {
                events.add(OperationEvent.of(operation, finding));
            }
            for (StackEvent event : progress.getOrDefault(operation.getOperationId(), List.of())) {
                events.add(OperationEvent.of(operation, event));
            }
            if (ended.contains(operation)) {
                events.add(OperationEvent.ended(operation));
            }
        }
        events.sort(Comparator.comparing(OperationEvent::timestamp));
        Collections.reverse(events);
        return events;
    }

    /** The page after the event {@code nextToken} names, which events recorded since do not move. */
    static Page page(Stack stack, List<OperationEvent> events, String nextToken) {
        int from = 0;
        if (nextToken != null) {
            String last = eventIdOf(nextToken);
            while (from < events.size() && !events.get(from).eventId().equals(last)) {
                from++;
            }
            if (from == events.size()) {
                throw invalidToken();
            }
            from++;
        }
        int to = Math.min(from + PAGE_SIZE, events.size());
        List<OperationEvent> page = List.copyOf(events.subList(from, to));
        return new Page(stack.getStackId(), page, to == events.size() ? null : Base64.getUrlEncoder().withoutPadding()
                .encodeToString(page.getLast().eventId().getBytes(StandardCharsets.UTF_8)));
    }

    private static String eventIdOf(String nextToken) {
        try {
            return new String(Base64.getUrlDecoder().decode(nextToken), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            throw invalidToken();
        }
    }

    private static AwsException invalidToken() {
        return new AwsException("ValidationError", "Invalid NextToken.", 400);
    }
}
