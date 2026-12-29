package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stack set request sent again with its OperationId or ClientRequestToken, as a client does that got no answer. The
 * answers are those AWS's public evaluation suite records for CloudFormation.
 */
class StackSetRepeatedRequestTest {

    private static final String SET = "repeated";
    private static final String ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = "{\"Resources\":{}}";

    private CloudFormationService stacks;
    private StackSetService service;
    private CloudFormationQueryHandler handler;

    @BeforeEach
    void setUp() {
        stacks = mock(CloudFormationService.class);
        when(stacks.resolveTemplateBody(any(), any(), anyString())).thenAnswer(call -> call.getArgument(0));
        when(stacks.executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(stacks.deleteStack(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(stacks.stackStatus(anyString(), anyString(), anyString())).thenReturn("CREATE_COMPLETE");
        Stack deployed = new Stack();
        deployed.setStackId("stack-id");
        deployed.setStatus("CREATE_COMPLETE");
        when(stacks.describeStacks(anyString(), anyString(), anyString())).thenReturn(List.of(deployed));
        service = new StackSetService(stacks, new InMemoryStorageFactory("000000000000"), null,
                new RegionResolver(REGION, "000000000000"));
        handler = new CloudFormationQueryHandler(stacks, service);
    }

    @Test
    void aCreateSentAgainWithItsTokenGivesTheStackSetItMade() {
        MultivaluedMap<String, String> create = params("TemplateBody", TEMPLATE, "Description", "first",
                "ClientRequestToken", "token-1");
        String made = answer("CreateStackSet", create).getString("**.find { it.name() == 'StackSetId' }");

        assertEquals(made, answer("CreateStackSet", create).getString("**.find { it.name() == 'StackSetId' }"));

        assertRefused("CreateStackSet", params("TemplateBody", TEMPLATE, "Description", "first",
                "ClientRequestToken", "token-2"), "NameAlreadyExistsException", "StackSet already exists.");
        assertRefused("CreateStackSet", params("TemplateBody", TEMPLATE, "Description", "second",
                "ClientRequestToken", "token-1"), "NameAlreadyExistsException", "StackSet already exists.");
        assertRefused("CreateStackSet", params("TemplateBody", TEMPLATE, "Description", "first"),
                "NameAlreadyExistsException", "StackSet already exists.");
        assertEquals(List.of(made), service.listStackSets().stream().map(StackSet::getStackSetId).toList());
    }

    @Test
    void aCreateSentAgainAfterItsStackSetWasDeletedMakesAnother() {
        MultivaluedMap<String, String> create = params("TemplateBody", TEMPLATE, "ClientRequestToken", "token-1");
        String first = answer("CreateStackSet", create).getString("**.find { it.name() == 'StackSetId' }");
        answer("DeleteStackSet", params());

        assertNotEquals(first, answer("CreateStackSet", create).getString("**.find { it.name() == 'StackSetId' }"));
    }

    @Test
    void createStackInstancesSentAgainGivesItsOperationAndDeploysOnce() {
        createStackSet();
        MultivaluedMap<String, String> create = instances("OperationId", "create-1");

        assertEquals("create-1", operationOf("CreateStackInstances", create));
        assertEquals("create-1", operationOf("CreateStackInstances", create));

        verify(stacks, times(1)).executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        assertRefused("CreateStackInstances", instances("OperationId", "create-1", "Regions.member.2", "us-west-2"),
                "OperationIdAlreadyExistsException", "Operation with Id create-1 already exists");
        assertRefused("DeleteStackInstances", instances("OperationId", "create-1"),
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
        assertRefused("UpdateStackSet", params("TemplateBody", TEMPLATE, "Description", "changed",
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
        assertRefused("DeleteStackInstances", instances("RetainStacks", "true", "OperationId", "delete-1"),
                "OperationIdAlreadyExistsException", "Operation with Id delete-1 already exists");
        assertRefused("CreateStackInstances", instances("OperationId", "delete-1"),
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
            XmlPath refused = refusal("UpdateStackSet",
                    params("Description", "meanwhile", "OperationId", "update-1"));
            assertEquals("OperationInProgressException", refused.getString("**.find { it.name() == 'Code' }"));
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

        answer("DeleteStackSet", params());
        answer("DeleteStackSet", params());

        assertRefused("DescribeStackSet", params(), "StackSetNotFoundException", "StackSet " + SET + " not found");
        assertRefused("UpdateStackSet", params("TemplateBody", TEMPLATE), "StackSetNotFoundException",
                "StackSet " + SET + " not found");
        assertRefused("DeleteStackSet", new MultivaluedHashMap<>(), "ValidationError", "1 validation error detected: "
                + "Value null at 'stackSetName' failed to satisfy constraint: Member must not be null");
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
        answer("CreateStackSet", params("TemplateBody", TEMPLATE));
    }

    private List<String> operations() {
        return service.listStackSetOperations(SET).stream().map(StackSetOperation::getOperationId).sorted().toList();
    }

    private String operationOf(String action, MultivaluedMap<String, String> params) {
        return answer(action, params).getString("**.find { it.name() == 'OperationId' }");
    }

    private void assertRefused(String action, MultivaluedMap<String, String> params, String code, String message) {
        XmlPath refusal = refusal(action, params);
        assertEquals(code, refusal.getString("**.find { it.name() == 'Code' }"));
        assertEquals(message, refusal.getString("**.find { it.name() == 'Message' }"));
    }

    private XmlPath refusal(String action, MultivaluedMap<String, String> params) {
        try (Response response = handler.handle(action, params, REGION)) {
            assertTrue(response.getStatus() >= 400, action + " answered " + response.getStatus());
            return XmlPath.from((String) response.getEntity());
        }
    }

    private XmlPath answer(String action, MultivaluedMap<String, String> params) {
        try (Response response = handler.handle(action, params, REGION)) {
            assertEquals(200, response.getStatus(), () -> action + " answered " + response.getEntity());
            return XmlPath.from((String) response.getEntity());
        }
    }

    private static MultivaluedMap<String, String> instances(String... more) {
        MultivaluedMap<String, String> params = params(more);
        params.putSingle("Accounts.member.1", ACCOUNT);
        params.putSingle("Regions.member.1", REGION);
        return params;
    }

    private static MultivaluedMap<String, String> params(String... more) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StackSetName", SET);
        for (int i = 0; i < more.length; i += 2) {
            params.putSingle(more[i], more[i + 1]);
        }
        return params;
    }
}
