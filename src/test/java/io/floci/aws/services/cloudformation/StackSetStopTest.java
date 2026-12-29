package io.floci.aws.services.cloudformation;

import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.services.cloudformation.StackSetRequests.ACCOUNT;
import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static io.floci.aws.services.cloudformation.StackSetRequests.value;
import static io.floci.aws.services.cloudformation.StackSetRequests.values;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stack set operation that is stopped while it is in its first Region: the stack in progress is finished, the other
 * Region is left as it was, and an accepted stop always ends in STOPPED, as AWS's public evaluation suite records it.
 */
class StackSetStopTest {

    private static final String OTHER = "us-west-2";
    private static final MultivaluedMap<String, String> OPERATION = params("OperationId", "op");

    private final StackSetRequests stackSets = new StackSetRequests();
    private String toldMeanwhile;

    @BeforeEach
    void createStackSet() {
        stackSets.answer("CreateStackSet", params("TemplateBody", TEMPLATE));
    }

    @Test
    void aStoppedCreateFinishesTheStackInProgressAndCancelsTheRest() {
        stopsWhileItDeploysTo(REGION);

        stackSets.answer("CreateStackInstances", both());

        assertEquals("STOPPING STOPPING", toldMeanwhile);
        assertEquals("STOPPED", status());
        assertEquals("us-east-1 CURRENT SUCCEEDED, us-west-2 OUTDATED CANCELLED", instances());
        XmlPath results = stackSets.answer("ListStackSetOperationResults", OPERATION);
        assertEquals(List.of("SUCCEEDED", "CANCELLED"), values(results, "Status"));
        assertNull(value(results, "StatusReason"));
        verify(stackSets.stacks, never()).executeChangeSet(anyString(), anyString(), eq(OTHER), anyString(),
                anyBoolean());
    }

    @Test
    void stoppingAStoppedOperationChangesNothingAndTheNextOneFinishesItsWork() {
        stopsWhileItDeploysTo(REGION);
        stackSets.answer("CreateStackInstances", both());

        stackSets.answer("StopStackSetOperation", OPERATION);
        assertEquals("STOPPED", status());

        MultivaluedMap<String, String> again = both();
        again.putSingle("OperationId", "next");
        stackSets.answer("CreateStackInstances", again);
        assertEquals("us-east-1 CURRENT SUCCEEDED, us-west-2 CURRENT SUCCEEDED", instances());
        assertEquals("STOPPED", status());
    }

    @Test
    void aStopThatFindsTheLastStackInProgressEndsInStoppedToo() {
        stopsWhileItDeploysTo(OTHER);

        stackSets.answer("CreateStackInstances", both());

        assertEquals("STOPPED", status());
        assertEquals("us-east-1 CURRENT SUCCEEDED, us-west-2 CURRENT SUCCEEDED", instances());
    }

    @Test
    void aStoppedDeleteKeepsTheStacksItHasNotBegunWith() {
        MultivaluedMap<String, String> created = both();
        created.putSingle("OperationId", "create");
        stackSets.answer("CreateStackInstances", created);
        when(stackSets.stacks.deleteStack(anyString(), eq(REGION), anyString(), anyBoolean())).thenAnswer(call -> {
            stopFromAnotherThread();
            return CompletableFuture.completedFuture(null);
        });

        MultivaluedMap<String, String> deleted = both();
        deleted.putSingle("RetainStacks", "false");
        stackSets.answer("DeleteStackInstances", deleted);

        assertEquals("STOPPED", status());
        assertEquals("us-west-2 CURRENT CANCELLED", instances());
        verify(stackSets.stacks, never()).deleteStack(anyString(), eq(OTHER), anyString(), anyBoolean());
    }

    @ParameterizedTest
    @CsvSource({"CREATE_COMPLETE, SUCCEEDED", "ROLLBACK_COMPLETE, FAILED"})
    void anEndedOperationIsNotStopped(String stackStatus, String status) {
        stackSets.stacks.describeStacks("any", REGION, ACCOUNT).getFirst().setStatus(stackStatus);
        stackSets.answer("CreateStackInstances", both());

        stackSets.assertRefused("StopStackSetOperation", OPERATION, "InvalidOperationException",
                "Cannot Stop since Operation is in " + status);

        assertEquals(status, status());
    }

    @Test
    void anUnknownOperationIsNotFound() {
        stackSets.assertRefused("StopStackSetOperation", OPERATION, "OperationNotFoundException",
                "Operation not found");
    }

    private void stopsWhileItDeploysTo(String region) {
        when(stackSets.stacks.executeChangeSet(anyString(), anyString(), eq(region), anyString(), anyBoolean()))
                .thenAnswer(call -> {
                    stopFromAnotherThread();
                    return CompletableFuture.completedFuture(null);
                });
    }

    /** Waits for the answers, so that a stop that waited for the operation in turn would never end. */
    private void stopFromAnotherThread() {
        CompletableFuture.runAsync(() -> {
            if (toldMeanwhile == null) {
                stackSets.answer("StopStackSetOperation", OPERATION);
                toldMeanwhile = status() + " " + value(stackSets.answer("ListStackSetOperations", params()), "Status");
            }
        }).join();
    }

    private static MultivaluedMap<String, String> both() {
        MultivaluedMap<String, String> params = StackSetRequests.instances("Regions.member.2", OTHER);
        params.putSingle("OperationId", "op");
        return params;
    }

    private String status() {
        return value(stackSets.answer("DescribeStackSetOperation", OPERATION), "Status");
    }

    private String instances() {
        XmlPath listed = stackSets.answer("ListStackInstances", params());
        List<String> regions = values(listed, "Region");
        List<String> statuses = values(listed, "Status");
        List<String> detailed = values(listed, "DetailedStatus");
        return IntStream.range(0, regions.size())
                .mapToObj(i -> regions.get(i) + " " + statuses.get(i) + " " + detailed.get(i))
                .collect(Collectors.joining(", "));
    }
}
