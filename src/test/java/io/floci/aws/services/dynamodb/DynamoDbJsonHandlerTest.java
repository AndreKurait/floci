package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DynamoDbJsonHandlerTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final RegionResolver REGIONS = new RegionResolver("us-east-1", "000000000000");
    private static final DynamoDbRequestMetrics NO_METRICS = new DynamoDbRequestMetrics(null, null, null,
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    private static final String ROLE = "arn:aws:iam::000000000000:role/task";
    private static final Caller SIGNER = Caller.signer("AWS4-HMAC-SHA256 Credential=user");

    @Test
    void anotherAccountsTableArnIsDeniedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        AwsException denied = assertThrows(AwsException.class, () -> handler.handle("DescribeTable",
                json("{\"TableName\":\"arn:aws:dynamodb:us-east-1:111111111111:table/orders\"}"), null));
        assertEquals("AccessDeniedException", denied.getErrorCode());
        assertEquals("Access is denied", denied.getMessage());
        assertTrue(calls.isEmpty());

        handler.handle("DescribeTable",
                json("{\"TableName\":\"arn:aws:dynamodb:us-east-1:000000000000:table/orders\"}"), null);
        assertEquals(1, calls.size());
    }

    @Test
    void replicaAutoScalingLeavesAnotherAccountToTheBackend() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);
        JsonNode request = json("{\"TableName\":\"arn:aws:dynamodb:us-east-1:111111111111:table/orders\"}");

        handler.handle("DescribeTableReplicaAutoScaling", request, null);
        handler.handle("UpdateTableReplicaAutoScaling", request, null);

        assertEquals(2, calls.size());
    }

    @Test
    void nullWritesToAnotherAccountAreDeniedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);
        String other = "arn:aws:dynamodb:us-east-1:111111111111:table/orders";

        AwsException denied = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem",
                json("{\"RequestItems\":{\"" + other + "\":null},\"ReturnConsumedCapacity\":\"BOGUS\"}"), null));
        assertEquals("AccessDeniedException", denied.getErrorCode());
        assertEquals("Access is denied", denied.getMessage());
        assertTrue(calls.isEmpty());
    }

    @Test
    void nullWritesToTwoAccountsAreRefusedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        AwsException refused = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem", json(
                "{\"RequestItems\":{\"orders\":[],\"arn:aws:dynamodb:us-east-1:111111111111:table/items\":null}}"),
                null));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("Invalid request! All tables in the request must be from a single account.",
                refused.getMessage());
        assertTrue(calls.isEmpty());
    }

    @Test
    void writesToAnotherAccountReachTheBackend() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        handler.handle("BatchWriteItem",
                json("{\"RequestItems\":{\"arn:aws:dynamodb:us-east-1:111111111111:table/orders\":[]}}"), null);
        assertEquals(1, calls.size());
    }

    @Test
    void batchWriteItemOfTheCallersTablesReachesTheBackend() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        handler.handle("BatchWriteItem", json("{\"RequestItems\":{\"orders\":[],\"items\":[]}}"), null);
        handler.handle("BatchWriteItem", json("{\"RequestItems\":{\"orders\":[],"
                + "\"arn:aws:dynamodb:us-east-1:000000000000:table/items\":[]}}"), null);
        assertEquals(2, calls.size());
    }

    @Test
    void anotherRegionsTableArnIsRefusedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);
        String arn = "arn:aws:dynamodb:us-west-2:000000000000:table/orders";

        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle("DescribeTable", json("{\"TableName\":\"" + arn + "\"}"), null));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Invalid AWS region in '" + arn + "'", refused.getMessage());
        assertTrue(calls.isEmpty());

        handler.handle("DescribeTable", json("{\"TableName\":\"orders\"}"), null);
        assertEquals(1, calls.size());
    }

    @Test
    void aNullMemberIsOneTheRequestDoesNotHave() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);
        String item = "\"Item\":{\"pk\":{\"S\":\"a\"},\"gone\":{\"M\":{\"x\":{\"NULL\":true}}}}";

        handler.handle("PutItem", json("{\"TableName\":null,\"ConditionExpression\":null," + item + "}"), null);
        handler.handle("TransactWriteItems", json("{\"ClientRequestToken\":null,\"TransactItems\":[{\"Put\":{"
                + "\"TableName\":null," + item + "}},{\"Delete\":null}]}"), null);
        handler.handle("ImportTable", json("{\"TableCreationParameters\":{\"TableName\":null,"
                + "\"BillingMode\":\"PAY_PER_REQUEST\"}}"), null);

        assertEquals(List.of(json("{" + item + "}"),
                json("{\"TransactItems\":[{\"Put\":{" + item + "}},{}]}"),
                json("{\"TableCreationParameters\":{\"BillingMode\":\"PAY_PER_REQUEST\"}}")),
                calls.stream().map(Call::body).toList());
    }

    @Test
    void aRequestWithoutANullMemberIsTheSameRequest() throws Exception {
        JsonNode request = json("{\"TableName\":\"null\",\"Item\":{\"pk\":{\"S\":null}}}");
        assertSame(request, DynamoDbRequestShapes.withoutNullMembers("PutItem", request));
        JsonNode notAnObject = json("[null]");
        assertSame(notAnObject, DynamoDbRequestShapes.withoutNullMembers("PutItem", notAnObject));
        assertNull(DynamoDbRequestShapes.withoutNullMembers("PutItem", null));
    }

    @Test
    void aCallersRequestIsDecidedBeforeTheBackendRunsAndItsRolesAreMadeOnceItSucceeds() throws Exception {
        List<Call> calls = new ArrayList<>();
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);
        when(roles.refusal(anyString(), any())).thenReturn(Optional.empty());
        DynamoDbJsonHandler handler = handlerRecording(calls, roles, 200);
        JsonNode request = json("{\"TableName\":\"orders\",\"ContributorInsightsAction\":\"ENABLE\"}");

        handler.handle("UpdateContributorInsights", request, null, SIGNER);

        InOrder order = inOrder(roles);
        order.verify(roles).refusal("dynamodb:UpdateContributorInsights", request);
        order.verify(roles).create("dynamodb:UpdateContributorInsights", request);
        assertEquals(1, calls.size());
    }

    @Test
    void aCallersRequestTheBackendFailsMakesNoRole() throws Exception {
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);
        when(roles.refusal(anyString(), any())).thenReturn(Optional.empty());
        JsonNode request = json("{\"TableName\":\"orders\",\"ContributorInsightsAction\":\"ENABLE\"}");

        handlerRecording(new ArrayList<>(), roles, 400).handle("UpdateContributorInsights", request, null, SIGNER);
        DynamoDbJsonHandler throwing = handler(call -> {
            throw new AwsException("ResourceNotFoundException", "Requested resource not found", 400);
        }, roles, mock(DynamoDbCallerAccess.class));
        assertThrows(AwsException.class, () -> throwing.handle("UpdateContributorInsights", request, null, SIGNER));

        verify(roles, never()).create(anyString(), any());
    }

    @Test
    void aCallersRequestTheCallerMayNotHaveItsRolesMadeForIsRefusedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);
        String refusal = "User: arn:aws:iam::000000000000:user/u is not authorized to perform: "
                + "iam:CreateServiceLinkedRole";
        when(roles.refusal(eq("dynamodb:EnableKinesisStreamingDestination"), any())).thenReturn(Optional.of(refusal));
        DynamoDbJsonHandler handler = handlerRecording(calls, roles);

        AwsException refused = assertThrows(AwsException.class, () -> handler.handle(
                "EnableKinesisStreamingDestination", json("{\"TableName\":\"orders\"}"), null, SIGNER));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(refusal, refused.getMessage());
        assertTrue(calls.isEmpty());
        verify(roles, never()).create(anyString(), any());
    }

    /**
     * A request served for another service's role, an API Gateway integration's or a Step Functions task's, has the
     * service-linked roles it creates made once it succeeds, the service having decided the role beforehand: nothing
     * is decided for the caller of the request it serves.
     */
    @Test
    void aRequestServedForAnotherServicesRoleMakesItsRolesWithoutDecidingItsCaller() throws Exception {
        List<Call> calls = new ArrayList<>();
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);
        DynamoDbJsonHandler handler = handlerRecording(calls, roles);
        JsonNode request = json("{\"TableName\":\"orders\",\"ContributorInsightsAction\":\"ENABLE\"}");

        handler.handle("UpdateContributorInsights", request, null, Caller.role(ROLE));

        verify(roles, never()).refusal(anyString(), any());
        verify(roles).create("dynamodb:UpdateContributorInsights", request);
        assertEquals(1, calls.size());
    }

    @Test
    void aRequestServedForAnotherServicesRoleTheBackendFailsMakesNoRole() throws Exception {
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);

        handlerRecording(new ArrayList<>(), roles, 400).handle("UpdateContributorInsights",
                json("{\"TableName\":\"orders\",\"ContributorInsightsAction\":\"ENABLE\"}"), null, Caller.role(ROLE));

        verifyNoInteractions(roles);
    }

    @Test
    void anotherAccountsTableIsRefusedBeforeAnyRoleIsDecided() throws Exception {
        List<Call> calls = new ArrayList<>();
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);
        DynamoDbJsonHandler handler = handlerRecording(calls, roles);

        AwsException denied = assertThrows(AwsException.class, () -> handler.handle(
                "UpdateContributorInsights",
                json("{\"TableName\":\"arn:aws:dynamodb:us-east-1:111111111111:table/orders\"}"), null, SIGNER));

        assertEquals("AccessDeniedException", denied.getErrorCode());
        verifyNoInteractions(roles);
        assertTrue(calls.isEmpty());
    }

    /**
     * An operation another service calls as a role it acts as runs with that role as the caller it reads and writes
     * Amazon S3 as, in the Region given or the default one, and creates the service-linked roles it creates as its
     * signer's request does, the role decided beforehand.
     */
    @Test
    void anOperationCalledAsARoleRunsWithTheRoleAsItsCaller() throws Exception {
        DynamoDbCallerAccess access = runningAsTheRole();
        CreatedServiceLinkedRoles roles = mock(CreatedServiceLinkedRoles.class);
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handler(call -> {
            calls.add(call);
            return new Reply(200, MAPPER.createObjectNode(), Map.of());
        }, roles, access);
        JsonNode request = json("{\"TableName\":\"orders\"}");

        handler.handleAsRole("ImportTable", request, "eu-west-1", ROLE);
        handler.handle("ImportTable", request, null, Caller.role(ROLE));

        verify(access).asRole(eq(ROLE), eq("eu-west-1"), any());
        verify(access).asRole(eq(ROLE), eq("us-east-1"), any());
        assertEquals(List.of("eu-west-1", "us-east-1"), calls.stream().map(call -> call.scope().region()).toList());
        verify(roles, never()).refusal(anyString(), any());
        verify(roles, times(2)).create("dynamodb:ImportTable", request);
    }

    private static DynamoDbJsonHandler handlerRecording(List<Call> calls) throws Exception {
        return handlerRecording(calls, mock(CreatedServiceLinkedRoles.class));
    }

    private static DynamoDbJsonHandler handlerRecording(List<Call> calls, CreatedServiceLinkedRoles roles)
            throws Exception {
        return handlerRecording(calls, roles, 200);
    }

    private static DynamoDbJsonHandler handlerRecording(List<Call> calls, CreatedServiceLinkedRoles roles,
                                                        int status) throws Exception {
        return handler(call -> {
            calls.add(call);
            return new Reply(status, MAPPER.createObjectNode(), Map.of());
        }, roles, runningAsTheRole());
    }

    private static DynamoDbJsonHandler handler(DynamoDbOperations operations, CreatedServiceLinkedRoles roles,
                                               DynamoDbCallerAccess access) {
        return new DynamoDbJsonHandler(operations, REGIONS,
                new DynamoDbTableKeyAuthorizer(null, null, mock(DynamoDbTableAccess.class), REGIONS), NO_METRICS,
                roles, access);
    }

    /** Runs what it is given, as {@link DynamoDbCallerAccess#asRole} does. */
    private static DynamoDbCallerAccess runningAsTheRole() throws Exception {
        DynamoDbCallerAccess access = mock(DynamoDbCallerAccess.class);
        when(access.asRole(any(), any(), any())).thenAnswer(call -> {
            Callable<?> operation = call.getArgument(2);
            return operation.call();
        });
        return access;
    }

    private static JsonNode json(String body) throws Exception {
        return MAPPER.readTree(body);
    }
}
