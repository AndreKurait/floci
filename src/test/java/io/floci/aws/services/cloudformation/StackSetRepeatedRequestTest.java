package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static io.floci.aws.services.cloudformation.StackSetRequests.SET;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.instances;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static io.floci.aws.services.cloudformation.StackSetRequests.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stack set request sent again with its OperationId or ClientRequestToken, as a client does that got no answer. The
 * answers are those AWS's public evaluation suite records for CloudFormation.
 */
class StackSetRepeatedRequestTest {

    private final StackSetRequests requests = new StackSetRequests();
    private final CloudFormationService stacks = requests.stacks;
    private final StackSetService service = requests.service;

    @Test
    void aCreateSentAgainWithItsTokenGivesTheStackSetItMade() {
        MultivaluedMap<String, String> create = params("TemplateBody", TEMPLATE, "Description", "first",
                "ClientRequestToken", "token-1");
        String made = value(requests.answer("CreateStackSet", create), "StackSetId");

        assertEquals(made, value(requests.answer("CreateStackSet", create), "StackSetId"));

        requests.assertRefused("CreateStackSet", params("TemplateBody", TEMPLATE, "Description", "first",
                "ClientRequestToken", "token-2"), "NameAlreadyExistsException", "StackSet already exists.");
        requests.assertRefused("CreateStackSet", params("TemplateBody", TEMPLATE, "Description", "second",
                "ClientRequestToken", "token-1"), "NameAlreadyExistsException", "StackSet already exists.");
        requests.assertRefused("CreateStackSet", params("TemplateBody", TEMPLATE, "Description", "first"),
                "NameAlreadyExistsException", "StackSet already exists.");
        assertEquals(List.of(made), service.listStackSets().stream().map(StackSet::getStackSetId).toList());
    }

    @Test
    void aCreateSentAgainAfterItsStackSetWasDeletedMakesAnother() {
        MultivaluedMap<String, String> create = params("TemplateBody", TEMPLATE, "ClientRequestToken", "token-1");
        String first = value(requests.answer("CreateStackSet", create), "StackSetId");
        requests.answer("DeleteStackSet", params());

        assertNotEquals(first, value(requests.answer("CreateStackSet", create), "StackSetId"));
    }

    @Test
    void createStackInstancesSentAgainGivesItsOperationAndDeploysOnce() {
        createStackSet();
        MultivaluedMap<String, String> create = instances("OperationId", "create-1");

        assertEquals("create-1", operationOf("CreateStackInstances", create));
        assertEquals("create-1", operationOf("CreateStackInstances", create));

        verify(stacks, times(1)).executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        requests.assertRefused("CreateStackInstances",
                instances("OperationId", "create-1", "Regions.member.2", "us-west-2"),
                "OperationIdAlreadyExistsException", "Operation with Id create-1 already exists");
        requests.assertRefused("DeleteStackInstances", instances("OperationId", "create-1", "RetainStacks", "false"),
                "OperationIdAlreadyExistsException", "Operation with Id create-1 already exists");
        assertEquals(List.of("create-1"), operations());
        assertEquals(1, service.listStackInstances(SET, null, null).size());
    }

    @Test
    void updateStackSetSentAgainGivesItsOperationAndUpdatesNothing() {
        createStackSet();
        MultivaluedMap<String, String> update = params("TemplateBody", TEMPLATE, "Description", "updated once",
                "OperationId", "update-1");
        assertEquals("update-1", operationOf("UpdateStackSet", update));
        service.updateStackSet(SET, null, null, null, null, "updated since");

        assertEquals("update-1", operationOf("UpdateStackSet", update));

        assertEquals("updated since", service.describeStackSet(SET).getDescription());
        assertEquals(2, operations().size());
        requests.assertRefused("UpdateStackSet", params("TemplateBody", TEMPLATE, "Description", "changed",
                "OperationId", "update-1"), "OperationIdAlreadyExistsException",
                "Operation with Id update-1 already exists");
        assertEquals("updated since", service.describeStackSet(SET).getDescription());
    }

    @Test
    void deleteStackInstancesKeepsTheIdItIsGivenAndSentAgainGivesItsOperation() {
        createStackSet();
        operationOf("CreateStackInstances", instances("OperationId", "create-1"));
        MultivaluedMap<String, String> delete = instances("RetainStacks", "false", "OperationId", "delete-1");

        assertEquals("delete-1", operationOf("DeleteStackInstances", delete));
        StackSetOperation ended = service.describeStackSetOperation(SET, "delete-1");
        assertEquals("DELETE", ended.getAction());
        assertEquals("SUCCEEDED", ended.getStatus());
        assertEquals("delete-1", operationOf("DeleteStackInstances", delete));

        verify(stacks, times(1)).deleteStack(anyString(), anyString(), anyString(), anyBoolean());
        requests.assertRefused("DeleteStackInstances", instances("RetainStacks", "true", "OperationId", "delete-1"),
                "OperationIdAlreadyExistsException", "Operation with Id delete-1 already exists");
        requests.assertRefused("CreateStackInstances", instances("OperationId", "delete-1"),
                "OperationIdAlreadyExistsException", "Operation with Id delete-1 already exists");
        assertEquals(List.of("create-1", "delete-1"), operations());
    }

    @Test
    void aDeleteOfInstancesIsAnOperationWhileItRunsAndGivenToTheSameRequest() {
        createStackSet();
        operationOf("CreateStackInstances", instances("OperationId", "create-1"));
        MultivaluedMap<String, String> delete = instances("RetainStacks", "false", "OperationId", "delete-1");
        when(stacks.deleteStack(anyString(), anyString(), anyString(), anyBoolean())).thenAnswer(call -> {
            assertEquals("RUNNING", service.describeStackSetOperation(SET, "delete-1").getStatus());
            assertEquals("delete-1", operationOf("DeleteStackInstances", delete));
            XmlPath refused = requests.refusal("UpdateStackSet",
                    params("Description", "meanwhile", "OperationId", "update-1"));
            assertEquals("OperationInProgressException", value(refused, "Code"));
            return CompletableFuture.completedFuture(null);
        });

        assertEquals("delete-1", operationOf("DeleteStackInstances", delete));

        assertEquals("SUCCEEDED", service.describeStackSetOperation(SET, "delete-1").getStatus());
        assertEquals("update-1", operationOf("UpdateStackSet",
                params("Description", "after", "OperationId", "update-1")));
    }

    @Test
    void aStackSetIsDeletedAgainAndOneThatNeverWasToo() {
        createStackSet();

        requests.answer("DeleteStackSet", params());
        requests.answer("DeleteStackSet", params());

        requests.assertRefused("DescribeStackSet", params(), "StackSetNotFoundException",
                "StackSet " + SET + " not found");
        requests.assertRefused("UpdateStackSet", params("TemplateBody", TEMPLATE), "StackSetNotFoundException",
                "StackSet " + SET + " not found");
        requests.assertRefused("DeleteStackSet", new MultivaluedHashMap<>(), "ValidationError",
                "1 validation error detected: Value null at 'stackSetName' failed to satisfy constraint: Member "
                        + "must not be null");
    }

    @Test
    void aSignatureInTheParametersIsNoPartOfTheRequest() {
        createStackSet();
        assertEquals("create-1", operationOf("CreateStackInstances",
                instances("OperationId", "create-1", "X-Amz-Signature", "aa", "X-Amz-Date", "20310506T070809Z")));

        assertEquals("create-1", operationOf("CreateStackInstances",
                instances("OperationId", "create-1", "X-Amz-Signature", "bb", "X-Amz-Date", "20310506T070810Z")));
    }

    private void createStackSet() {
        requests.answer("CreateStackSet", params("TemplateBody", TEMPLATE));
    }

    private List<String> operations() {
        return service.listStackSetOperations(SET).stream().map(StackSetOperation::getOperationId).sorted().toList();
    }

    private String operationOf(String action, MultivaluedMap<String, String> params) {
        return value(requests.answer(action, params), "OperationId");
    }
}
