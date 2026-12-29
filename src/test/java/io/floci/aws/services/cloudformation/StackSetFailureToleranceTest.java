package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.TreeMap;

import static io.floci.aws.services.cloudformation.StackSetRequests.ACCOUNT;
import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static io.floci.aws.services.cloudformation.StackSetRequests.value;
import static io.floci.aws.services.cloudformation.StackSetRequests.values;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a stack set operation that fails somewhere leaves in its accounts and Regions, and how it is told: an instance
 * that was not begun with is CANCELLED and has no stack, as AWS's public evaluation suite records it.
 */
class StackSetFailureToleranceTest {

    private static final String OTHER = "us-west-2";
    private static final String CANCELLED = "Cancelled since failure tolerance has exceeded";

    private final StackSetRequests stackSets = new StackSetRequests();

    @BeforeEach
    void createStackSet() {
        stackSets.answer("CreateStackSet", params("TemplateBody", TEMPLATE));
    }

    @Test
    void theRegionsAfterAFailureAreCancelledWithoutAStack() {
        fails(REGION);

        XmlPath operation = operation("CreateStackInstances", both());

        assertEquals("FAILED", value(operation, "Status"));
        assertEquals("1", value(operation, "FailedStackInstancesCount"));
        assertEquals("us-east-1 OUTDATED FAILED stack-id, us-west-2 OUTDATED CANCELLED null", instances());
        assertEquals(CANCELLED, value(instance(OTHER), "StatusReason"));
        assertEquals(List.of("FAILED", "CANCELLED"), values(results(operation), "Status"));
        verify(stackSets.stacks, never()).executeChangeSet(anyString(), anyString(), eq(OTHER), anyString(),
                anyBoolean());
    }

    @Test
    void aToleratedFailureLeavesTheOperationSucceeded() {
        fails(REGION);

        XmlPath operation = operation("CreateStackInstances",
                both("OperationPreferences.FailureToleranceCount", "1"));

        assertEquals("SUCCEEDED", value(operation, "Status"));
        assertEquals("1", value(operation, "FailedStackInstancesCount"));
        assertEquals("us-east-1 OUTDATED FAILED stack-id, us-west-2 CURRENT SUCCEEDED stack-id", instances());
        assertEquals(List.of("FAILED", "SUCCEEDED"), values(results(operation), "Status"));
    }

    @Test
    void creatingTheInstancesOnceMoreDeploysTheFailedAndTheCancelledOne() {
        fails(REGION);
        operation("CreateStackInstances", both());
        succeeds(REGION);

        XmlPath operation = operation("CreateStackInstances", both());

        assertEquals("SUCCEEDED", value(operation, "Status"));
        assertEquals("0", value(operation, "FailedStackInstancesCount"));
        assertEquals("us-east-1 CURRENT SUCCEEDED stack-id, us-west-2 CURRENT SUCCEEDED stack-id", instances());
        assertEquals(value(operation, "OperationId"), value(instance(OTHER), "LastOperationId"));
    }

    @Test
    void anUpdateOfTheStackSetDeploysACancelledInstance() {
        fails(REGION);
        operation("CreateStackInstances", both());
        succeeds(REGION);

        XmlPath operation = operation("UpdateStackSet", params("TemplateBody", TEMPLATE));

        assertEquals("SUCCEEDED", value(operation, "Status"));
        assertEquals("us-east-1 CURRENT SUCCEEDED stack-id, us-west-2 CURRENT SUCCEEDED stack-id", instances());
    }

    @Test
    void aCancelledInstanceIsDeletedWithoutAStack() {
        fails(REGION);
        operation("CreateStackInstances", both());

        XmlPath operation = operation("DeleteStackInstances", params("Accounts.member.1", ACCOUNT,
                "Regions.member.1", OTHER, "RetainStacks", "false"));

        assertEquals("SUCCEEDED", value(operation, "Status"));
        assertEquals("us-east-1 OUTDATED FAILED stack-id", instances());
        verify(stackSets.stacks, never()).deleteStack(anyString(), anyString(), anyString(), anyBoolean());
    }

    @Test
    void anUpdateThatEndsLeavesTheOtherInstancesOutdatedWithTheirStacks() {
        operation("CreateStackInstances", both());
        fails(REGION);

        XmlPath operation = operation("UpdateStackSet", params("TemplateBody", TEMPLATE));

        assertEquals("FAILED", value(operation, "Status"));
        assertEquals("us-east-1 OUTDATED FAILED stack-id, us-west-2 OUTDATED CANCELLED stack-id", instances());
        verify(stackSets.stacks, times(1)).executeChangeSet(anyString(), anyString(), eq(OTHER), anyString(),
                anyBoolean());
    }

    @Test
    void anInoperableInstanceEndsNoUpdate() {
        operation("CreateStackInstances", both());
        when(stackSets.stacks.deleteStack(anyString(), eq(REGION), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("The bucket is not empty"));
        operation("DeleteStackInstances", params("Accounts.member.1", ACCOUNT, "Regions.member.1", REGION,
                "RetainStacks", "false"));
        when(stackSets.stacks.stackStatus(anyString(), eq(REGION), anyString())).thenReturn("DELETE_FAILED");

        XmlPath operation = operation("UpdateStackSet", params("TemplateBody", TEMPLATE));

        assertEquals("FAILED", value(operation, "Status"));
        assertEquals("us-east-1 INOPERABLE FAILED stack-id, us-west-2 CURRENT SUCCEEDED stack-id", instances());
    }

    @Test
    void aDeleteThatEndsKeepsTheOtherInstancesAsTheyWere() {
        operation("CreateStackInstances", both());
        when(stackSets.stacks.deleteStack(anyString(), eq(REGION), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("The bucket is not empty"));

        XmlPath operation = operation("DeleteStackInstances", both("RetainStacks", "false"));

        assertEquals("FAILED", value(operation, "Status"));
        assertEquals("false", value(operation, "RetainStacks"));
        assertEquals("us-east-1 INOPERABLE FAILED stack-id, us-west-2 CURRENT CANCELLED stack-id", instances());
        assertEquals(List.of("The bucket is not empty", CANCELLED), values(results(operation), "StatusReason"));
        verify(stackSets.stacks, never()).deleteStack(anyString(), eq(OTHER), anyString(), anyBoolean());

        assertEquals("SUCCEEDED", value(operation("DeleteStackInstances", both("RetainStacks", "true")), "Status"));
        assertEquals("", instances());
    }

    @Test
    void aToleratedFailureOfADeleteDeletesTheOthers() {
        operation("CreateStackInstances", both());
        when(stackSets.stacks.deleteStack(anyString(), eq(REGION), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("The bucket is not empty"));

        XmlPath operation = operation("DeleteStackInstances",
                both("RetainStacks", "false", "OperationPreferences.FailureToleranceCount", "1"));

        assertEquals("SUCCEEDED", value(operation, "Status"));
        assertEquals("us-east-1 INOPERABLE FAILED stack-id", instances());
    }

    @Test
    void anInstanceThatIsCurrentHasItsResultWithoutBeingDeployedAgain() {
        operation("CreateStackInstances", params("Accounts.member.1", ACCOUNT, "Regions.member.1", REGION));

        XmlPath operation = operation("CreateStackInstances", both());

        assertEquals(List.of("SUCCEEDED", "SUCCEEDED"), values(results(operation), "Status"));
        verify(stackSets.stacks, times(1)).executeChangeSet(anyString(), anyString(), eq(REGION), anyString(),
                anyBoolean());
    }

    @Test
    void theOperationIsListedWithItsFailures() {
        fails(REGION);
        XmlPath operation = operation("CreateStackInstances",
                both("OperationPreferences.FailureTolerancePercentage", "0"));

        XmlPath listed = stackSets.answer("ListStackSetOperations", params());

        assertEquals("1", value(listed, "FailedStackInstancesCount"));
        assertEquals("0", value(listed, "FailureTolerancePercentage"));
        assertEquals(value(stackSets.answer("DescribeStackSet", params()), "StackSetId"),
                value(operation, "StackSetId"));
    }

    @ParameterizedTest
    @CsvSource({
            "ListStackSetOperationResults, OPERATION_RESULT_STATUS, CANCELLED,   us-west-2",
            "ListStackSetOperationResults, OPERATION_RESULT_STATUS, SUCCEEDED,   ''",
            "ListStackInstances,           DETAILED_STATUS,         CANCELLED,   us-west-2",
            "ListStackInstances,           DETAILED_STATUS,         FAILED,      us-east-1",
            "ListStackInstances,           DRIFT_STATUS,            NOT_CHECKED, us-east-1 us-west-2",
            "ListStackInstances,           DRIFT_STATUS,            DRIFTED,     ''",
            "ListStackInstances,           LAST_OPERATION_ID,       first,       us-east-1 us-west-2",
            "ListStackInstances,           LAST_OPERATION_ID,       second,      ''"})
    void aListingTakesAFilter(String action, String name, String filtered, String regions) {
        fails(REGION);
        operation("CreateStackInstances", both("OperationId", "first"));

        XmlPath listed = stackSets.answer(action, params("OperationId", "first",
                "Filters.member.1.Name", name, "Filters.member.1.Values", filtered));

        assertEquals(regions, String.join(" ", values(listed, "Region")));
    }

    @ParameterizedTest
    @CsvSource({
            "ListStackSetOperationResults, OPERATION_RESULT_STATUS, OperationResultFilter",
            "ListStackInstances,           DETAILED_STATUS,         StackInstanceFilter"})
    void aSecondFilterIsRefused(String action, String name, String shape) {
        operation("CreateStackInstances", both("OperationId", "first"));

        XmlPath refusal = stackSets.refusal(action, params("OperationId", "first",
                "Filters.member.1.Name", name, "Filters.member.1.Values", "SUCCEEDED",
                "Filters.member.2.Name", name, "Filters.member.2.Values", "FAILED"));

        String filter = "com.amazonaws.maestro.service.v20160713." + shape + "@<id>";
        assertEquals("ValidationError", value(refusal, "Code"));
        assertEquals("1 validation error detected: Value '[" + filter + ", " + filter + "]' at 'filters' failed to "
                + "satisfy constraint: Member must have length less than or equal to 1",
                value(refusal, "Message").replaceAll("@[0-9a-f]+(?=[,\\]])", "@<id>"));
    }

    @Test
    void aFilterOfAnotherNameIsRefused() {
        operation("CreateStackInstances", both("OperationId", "first"));

        stackSets.assertRefused("ListStackSetOperationResults", params("OperationId", "first",
                "Filters.member.1.Name", "DETAILED_STATUS", "Filters.member.1.Values", "FAILED"), "ValidationError",
                "1 validation error detected: Value 'DETAILED_STATUS' at 'filters.1.member.name' failed to satisfy "
                        + "constraint: Member must satisfy enum value set: [OPERATION_RESULT_STATUS]");
    }

    @Test
    void theResultsOfAnUnknownOperationAreRefused() {
        stackSets.assertRefused("ListStackSetOperationResults", params("OperationId", "unknown"),
                "OperationNotFoundException", "Operation not found");
    }

    @Test
    void theResultsComeInPages() {
        XmlPath operation = operation("CreateStackInstances", both());
        String id = value(operation, "OperationId");

        XmlPath first = stackSets.answer("ListStackSetOperationResults", params("OperationId", id, "MaxResults", "1"));
        XmlPath second = stackSets.answer("ListStackSetOperationResults", params("OperationId", id, "MaxResults", "1",
                "NextToken", value(first, "NextToken")));

        assertEquals(List.of(REGION), values(first, "Region"));
        assertEquals(List.of(OTHER), values(second, "Region"));
        assertTrue(values(second, "NextToken").isEmpty());
    }

    /** The operation {@code action} starts, as DescribeStackSetOperation tells it once it has ended. */
    private XmlPath operation(String action, MultivaluedMap<String, String> request) {
        String id = value(stackSets.answer(action, request), "OperationId");
        return stackSets.answer("DescribeStackSetOperation", params("OperationId", id));
    }

    private XmlPath results(XmlPath operation) {
        return stackSets.answer("ListStackSetOperationResults",
                params("OperationId", value(operation, "OperationId")));
    }

    private XmlPath instance(String region) {
        return stackSets.answer("DescribeStackInstance",
                params("StackInstanceAccount", ACCOUNT, "StackInstanceRegion", region));
    }

    /** Each instance's Region, status, detailed status and stack, by Region. */
    private String instances() {
        List<String> regions = values(stackSets.answer("ListStackInstances", params()), "Region");
        TreeMap<String, String> told = new TreeMap<>();
        for (String region : regions) {
            XmlPath instance = instance(region);
            List<String> stack = values(instance, "StackId");
            told.put(region, String.join(" ", region, value(instance, "Status"), value(instance, "DetailedStatus"),
                    stack.isEmpty() ? "null" : stack.getFirst()));
        }
        return String.join(", ", told.values());
    }

    private void fails(String region) {
        ends(region, "ROLLBACK_COMPLETE");
    }

    private void succeeds(String region) {
        ends(region, "CREATE_COMPLETE");
    }

    private void ends(String region, String status) {
        Stack stack = new Stack();
        stack.setStackId("stack-id");
        stack.setStatus(status);
        when(stackSets.stacks.describeStacks(anyString(), eq(region), anyString())).thenReturn(List.of(stack));
    }

    /** A request for {@link StackSetRequests#ACCOUNT} in both Regions. */
    private static MultivaluedMap<String, String> both(String... more) {
        MultivaluedMap<String, String> params = params(more);
        params.putSingle("Accounts.member.1", ACCOUNT);
        params.putSingle("Regions.member.1", REGION);
        params.putSingle("Regions.member.2", OTHER);
        return params;
    }
}
