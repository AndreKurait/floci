package io.floci.aws.services.cloudformation;

import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.StackSetRequests.ACCOUNT;
import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.SET;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.instances;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static io.floci.aws.services.cloudformation.StackSetRequests.value;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A request names a stack set by the ID that CreateStackSet answers as well as by its name. */
class StackSetByIdTest {

    private static final String ANOTHER = SET + ":11111111-2222-3333-4444-555555555555";

    private final StackSetRequests requests = new StackSetRequests();
    private String id;

    @BeforeEach
    void deployStackSet() {
        id = value(requests.answer("CreateStackSet", params("TemplateBody", TEMPLATE)), "StackSetId");
        requests.answer("CreateStackInstances", instances("OperationId", "deploy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeStackSet", "UpdateStackSet", "CreateStackInstances", "UpdateStackInstances",
            "DescribeStackInstance", "ListStackInstances", "ListStackSetOperations", "DescribeStackSetOperation",
            "ListStackSetOperationResults", "DeleteStackInstances"})
    void aRequestThatNamesTheIdIsAnsweredAsOneThatNamesTheStackSet(String action) {
        MultivaluedMap<String, String> params = ofId(id);
        if (action.contains("StackSetOperation")) {
            params.putSingle("OperationId", "deploy");
        }

        requests.answer(action, params);

        params.putSingle("StackSetName", ANOTHER);
        requests.assertRefused(action, params, "StackSetNotFoundException", "StackSet " + ANOTHER + " not found");
    }

    @Test
    void theIdAndTheNameAreTheSameStackSetInARepeatedRequest() {
        MultivaluedMap<String, String> again = instances("OperationId", "deploy");
        again.putSingle("StackSetName", id);

        assertEquals("deploy", value(requests.answer("CreateStackInstances", again), "OperationId"));
        assertEquals(1, requests.service.listStackSetOperations(SET).size());
    }

    @Test
    void aDeleteByAnotherIdLeavesTheStackSet() {
        requests.answer("DeleteStackInstances", ofId(id));

        requests.answer("DeleteStackSet", ofId(ANOTHER));
        assertEquals("ACTIVE", value(requests.answer("DescribeStackSet", params()), "Status"));
        requests.answer("DeleteStackSet", ofId(id));
        requests.assertRefused("DescribeStackSet", params(), "StackSetNotFoundException",
                "StackSet " + SET + " not found");
    }

    /** IAM reads the stack set of a request as its handler does. */
    @Test
    void theChecksFindTheStackSetByItsId() {
        for (String given : List.of(SET, id)) {
            assertEquals(Optional.of("arn:aws:cloudformation:us-east-1:000000000000:stackset/" + id),
                    requests.service.stackSetArn(given, REGION));
            assertEquals(Optional.of("SELF_MANAGED"),
                    requests.service.held("cloudformation:UpdateStackSet", given, "PermissionModel", REGION));
        }
        assertEquals(Optional.empty(), requests.service.stackSetArn(id + "0", REGION));
        assertEquals(Optional.empty(),
                requests.service.held("cloudformation:UpdateStackSet", id + "0", "PermissionModel", REGION));
    }

    private static MultivaluedMap<String, String> ofId(String id) {
        MultivaluedMap<String, String> params = instances("StackInstanceAccount", ACCOUNT, "StackInstanceRegion",
                REGION, "RetainStacks", "false", "UsePreviousTemplate", "true");
        params.putSingle("StackSetName", id);
        return params;
    }
}
