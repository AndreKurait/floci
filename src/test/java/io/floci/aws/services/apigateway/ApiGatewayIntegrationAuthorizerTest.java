package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer.ServiceCallRefusal;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.testing.TableKeyFixtures;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApiGatewayIntegrationAuthorizerTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/integration";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";
    private static final String SOURCE = "arn:aws:execute-api:us-east-1:000000000000:api/test/POST/send";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:orders";
    private static final JsonNode PUBLISH = JacksonConfig.jsonMapper().createObjectNode()
            .put("TopicArn", TOPIC).put("Message", "hi");

    private ServiceRoleAuthorizer serviceRoles;
    private RoleResourceAccessAuthorizer roleAccess;
    private ServiceCallAuthorizer serviceCalls;
    private EmulatorConfig config;
    private ResolvedServiceCatalog catalog;
    private RegionResolver regionResolver;
    private RoleResourceAccessAuthorizer.CheckDecision caller;
    private ApiGatewayIntegrationAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        serviceCalls = mock(ServiceCallAuthorizer.class);
        serviceRoles = mock(ServiceRoleAuthorizer.class);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope("sns")).thenReturn("sns");
        when(catalog.canonicalCredentialScope("sqs")).thenReturn("sqs");
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.partitionForRegion("us-east-1")).thenReturn("aws");
        authorizer = new ApiGatewayIntegrationAuthorizer(config, serviceCalls, serviceRoles, roleAccess, catalog,
                regionResolver);
        caller = mock(RoleResourceAccessAuthorizer.CheckDecision.class);
        when(caller.refusal(any(), anyMap())).thenReturn(Optional.empty());
    }

    @Test
    void aRoleApiGatewayCannotAssumeRefusesBeforeTheCallIsMade() {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("not trusted"));

        assertEquals(Optional.of(new ServiceCallRefusal(true, "not trusted")), refusal(ROLE, true));
        verifyNoInteractions(roleAccess);
    }

    @Test
    void aRoleThatMayNotMakeTheCallIsRefusedTheCall() {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(roleAccess.refusal(eq(ROLE), eq("sns:Publish"), eq(PUBLISH.path("TopicArn").asString()),
                eq("us-east-1"), any()))
                .thenReturn(Optional.of("no identity-based policy allows the sns:Publish action"));
        doAnswer(invocation -> {
            RoleResourceAccessAuthorizer.CheckDecision decision = invocation.getArgument(5);
            return decision.refusal(new RequestChecks.Check("sns:Publish", PUBLISH.path("TopicArn").asString(),
                    Map.of()), Map.of());
        }).when(roleAccess).requestRefusalAs(eq("sns:Publish"), eq(SentRequest.json(PUBLISH)), eq("aws"),
                eq("us-east-1"), eq("000000000000"), any(), any());

        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "no identity-based policy allows the sns:Publish action")), refusal(ROLE, false));
    }

    @Test
    void callerPassthroughOnAnAuthenticatedRequestIsLeftToTheCheckOfTheCaller() {
        assertEquals(Optional.empty(), refusal(PASSTHROUGH, true));
        verifyNoInteractions(serviceRoles, roleAccess, serviceCalls);
    }

    @Test
    void callerPassthroughWithoutACallerIsDecidedByTheResourcePolicy() {
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("no resource policy allows sns:Publish"));

        assertEquals(Optional.of(new ServiceCallRefusal(false, "no resource policy allows sns:Publish")),
                refusal(PASSTHROUGH, false));
        verifyNoInteractions(serviceRoles);
    }

    @Test
    void anIntegrationWithoutCredentialsOnASignedRequestIsDecidedByTheResourcePolicy() {
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("no resource policy allows sns:Publish"));

        assertEquals(Optional.of(new ServiceCallRefusal(false, "no resource policy allows sns:Publish")),
                refusal(null, true));
        verifyNoInteractions(serviceRoles);
    }

    @Test
    void aVerifiedCallerIsAskedForThePublish() {
        assertEquals(Optional.empty(), tables().serviceRequestRefusalAs("sns", "Publish", SentRequest.json(PUBLISH),
                "us-east-1", "000000000000", caller));

        verifyAsked("sns:Publish", TOPIC);
        verifyNoInteractions(serviceRoles, serviceCalls);
    }

    /** The operations that act on a topic by its ARN: each with the member naming the topic and the action it needs. */
    private static Stream<Arguments> topicOperations() {
        return Stream.of(
                Arguments.of("AddPermission", "TopicArn", "sns:AddPermission"),
                Arguments.of("DeleteTopic", "TopicArn", "sns:DeleteTopic"),
                Arguments.of("GetTopicAttributes", "TopicArn", "sns:GetTopicAttributes"),
                Arguments.of("ListSubscriptionsByTopic", "TopicArn", "sns:ListSubscriptionsByTopic"),
                Arguments.of("ListTagsForResource", "ResourceArn", "sns:ListTagsForResource"),
                Arguments.of("Publish", "TopicArn", "sns:Publish"),
                Arguments.of("PublishBatch", "TopicArn", "sns:Publish"),
                Arguments.of("RemovePermission", "TopicArn", "sns:RemovePermission"),
                Arguments.of("SetTopicAttributes", "TopicArn", "sns:SetTopicAttributes"),
                Arguments.of("Subscribe", "TopicArn", "sns:Subscribe"));
    }

    /**
     * An operation on a topic of another account is asked of the caller on the topic the ARN names: the caller's
     * policies and the topic's own decide together, so a caller both allow reaches it.
     */
    @ParameterizedTest
    @MethodSource("topicOperations")
    void aVerifiedCallerIsAskedOnTheTopicTheRequestNamesInAnotherAccount(String operation, String member,
                                                                         String action) {
        String topic = "arn:aws:sns:us-east-1:000000000002:orders";

        assertEquals(Optional.empty(), topicCall(operation, member, topic));

        verifyAsked(action, topic);
    }

    @ParameterizedTest
    @MethodSource("topicOperations")
    void aVerifiedCallerRefusedOnTheTopicOfAnotherAccountIsRefusedTheCall(String operation, String member,
                                                                          String action) {
        String topic = "arn:aws:sns:us-east-1:000000000002:orders";
        when(caller.refusal(argThat(check -> check != null && action.equals(check.action())
                && topic.equals(check.resource())), anyMap()))
                .thenReturn(Optional.of("not authorized to perform: " + action));

        assertEquals(Optional.of("not authorized to perform: " + action), topicCall(operation, member, topic));
    }

    @Test
    void aVerifiedCallerIsAskedForAListOnEveryTopic() {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("Action", "ListTopics");

        assertEquals(Optional.empty(), tables().serviceFormRequestRefusalAs("sns", "ListTopics", form, "us-east-1",
                "000000000000", caller));

        verifyAsked("sns:ListTopics", "arn:aws:sns:us-east-1:000000000000:*");
    }

    @Test
    void aVerifiedCallerIsAskedForAnotherServicesCallToo() {
        ObjectNode send = JacksonConfig.jsonMapper().createObjectNode()
                .put("QueueUrl", "https://sqs.us-east-1.amazonaws.com/000000000002/orders").put("MessageBody", "hi");

        assertEquals(Optional.empty(), tables().serviceRequestRefusalAs("sqs", "SendMessage", SentRequest.json(send),
                "us-east-1", "000000000000", caller));

        verify(caller).refusal(argThat(check -> check != null && "sqs:SendMessage".equals(check.action())), anyMap());
    }

    @Test
    void aVerifiedCallerIsAskedWithTheRegionTheIntegrationCallsIn() {
        topicCall("Publish", "TopicArn", TOPIC);

        verify(caller).refusal(any(), eq(Map.of("aws:RequestedRegion", List.of("us-east-1"))));
    }

    @Test
    void aRequestTheTablesDoNotReadIsRefusedWithoutAskingTheVerifiedCaller() {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("Action", "NoSuchOperation");

        assertEquals(Optional.of("the generated IAM tables read no sns:NoSuchOperation request"),
                tables().serviceFormRequestRefusalAs("sns", "NoSuchOperation", form, "us-east-1", "000000000000",
                        caller));
        verifyNoInteractions(caller);
    }

    private void verifyAsked(String action, String resource) {
        verify(caller).refusal(argThat(check -> check != null && action.equals(check.action())
                && resource.equals(check.resource())), anyMap());
    }

    /** What the policy of the function, version or alias named by its own ARN gives API Gateway decides. */
    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:lambda:us-east-1:000000000000:function:orders",
            "arn:aws:lambda:us-east-1:000000000000:function:orders:live",
            "arn:aws:lambda:us-east-1:000000000000:function:orders:7",
            "arn:aws:lambda:us-east-1:000000000002:function:orders"})
    void aFunctionInvokedWithNoCallerIdentityIsDecidedByItsPolicy(String function) {
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        when(serviceCalls.authorize(eq("apigateway"), eq("lambda:InvokeFunction"), eq(function), eq(SOURCE),
                eq("000000000000"), anyMap())).thenReturn(Decision.ALLOW, Decision.DENY);

        assertTrue(tables().mayInvokeFunction(PASSTHROUGH, function, "us-east-1", SOURCE, "000000000000", false));
        assertFalse(tables().mayInvokeFunction(null, function, "us-east-1", SOURCE, "000000000000", false));
        verifyNoInteractions(serviceRoles, caller);
    }

    /** An integration naming no identity is decided by the function's policy whoever signed the request. */
    @Test
    void aFunctionInvokedWithoutCredentialsOnASignedRequestIsDecidedByItsPolicy() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:orders";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        when(serviceCalls.authorize(eq("apigateway"), eq("lambda:InvokeFunction"), eq(function), eq(SOURCE),
                eq("000000000000"), anyMap())).thenReturn(Decision.DENY);

        assertFalse(tables().mayInvokeFunction(null, function, "us-east-1", SOURCE, "000000000000", true));
    }

    /** The endpoint that authenticated the caller has Lambda's checks asked of it. */
    @Test
    void aFunctionInvokedAsAVerifiedCallerIsLeftToTheCheckOfTheCaller() {
        String function = "arn:aws:lambda:us-east-1:000000000002:function:orders";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");

        assertTrue(tables().mayInvokeFunction(PASSTHROUGH, function, "us-east-1", SOURCE, "000000000000", true));
        verifyNoInteractions(serviceRoles, serviceCalls);

        SentRequest invoke = SentRequest.json(
                JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", function));
        assertEquals(Optional.empty(), tables().serviceRequestRefusalAs("lambda", "Invoke", invoke, "us-east-1",
                "000000000000", caller));
        verifyAsked("lambda:InvokeFunction", function);
    }

    @Test
    void aFunctionIsInvokedAsTheIntegrationsRole() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:orders:live";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        when(serviceRoles.refusal(ROLE, "000000000000", "apigateway.amazonaws.com", SOURCE, List.of()))
                .thenReturn(Optional.empty());
        when(roleAccess.refusal(eq(ROLE), eq("lambda:InvokeFunction"), eq(function), eq("us-east-1"), anyMap()))
                .thenReturn(Optional.empty(), Optional.of("no identity-based policy allows it"));
        doAnswer(invocation -> {
            RoleResourceAccessAuthorizer.CheckDecision decision = invocation.getArgument(5);
            return decision.refusal(new RequestChecks.Check("lambda:InvokeFunction", function, Map.of()), Map.of());
        }).when(roleAccess).requestRefusalAs(eq("lambda:Invoke"), eq(SentRequest.json(JacksonConfig.jsonMapper()
                .createObjectNode().put("FunctionName", function))), eq("aws"), eq("us-east-1"), eq("000000000000"),
                any(), any());

        assertTrue(authorizer.mayInvokeFunction(ROLE, function, "us-east-1", SOURCE, "000000000000", false));
        assertFalse(authorizer.mayInvokeFunction(ROLE, function, "us-east-1", SOURCE, "000000000000", false));
        verifyNoInteractions(serviceCalls);
    }

    /**
     * A read of a table under a customer managed key, passing an authenticated caller through, has DynamoDB use the key
     * as that caller: the caller is asked for {@code kms:Decrypt} on it, in the table's Region, and refused the call
     * where its policies refuse that.
     */
    @Test
    void aVerifiedCallerReadingATableUnderACustomerManagedKeyIsAskedForTheKey() {
        ApiGatewayIntegrationAuthorizer keyed = keyedTables(true);
        assertEquals(Optional.empty(), keyedReadAsCaller(keyed));
        verifyAsked("dynamodb:GetItem", TableKeyFixtures.TABLE);
        verifyAsked("kms:Decrypt", TableKeyFixtures.KEY);

        when(caller.refusal(argThat(check -> check != null && "kms:Decrypt".equals(check.action())), anyMap()))
                .thenReturn(Optional.of("User: caller is not authorized to perform: kms:Decrypt"));
        assertEquals(Optional.of("User: caller is not authorized to perform: kms:Decrypt"), keyedReadAsCaller(keyed));
    }

    /** A key KMS no longer acts on (disabled, or pending deletion) refuses the call whatever the caller may do. */
    @Test
    void aVerifiedCallerReadingATableUnderAKeyKmsNoLongerActsOnIsRefusedTheCall() {
        assertEquals(Optional.of("User is not authorized to perform: kms:Decrypt"),
                keyedReadAsCaller(keyedTables(false)));
        verify(caller, never()).refusal(argThat(check -> check != null && "kms:Decrypt".equals(check.action())),
                anyMap());
    }

    /**
     * An integration without credentials has the key's policy decide DynamoDB's use of it, as the table's own policy
     * decides the read.
     */
    @Test
    void anIntegrationWithoutCredentialsHasTheKeysPolicyDecideTheKey() {
        when(serviceCalls.authorize(any(), any(), any(), any(), any(), any())).thenReturn(Decision.ALLOW);
        ApiGatewayIntegrationAuthorizer keyed = keyedTables(true);
        assertEquals(Optional.empty(), keyedRead(keyed));

        when(serviceCalls.authorize(eq("apigateway"), eq("kms:Decrypt"), eq(TableKeyFixtures.KEY), eq(SOURCE),
                eq(TableKeyFixtures.ACCOUNT), anyMap())).thenReturn(Decision.DENY);
        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "no resource policy allows kms:Decrypt on " + TableKeyFixtures.KEY)), keyedRead(keyed));
    }

    /** The authorizer over the generated tables, with the table {@link TableKeyFixtures} records under its key. */
    private ApiGatewayIntegrationAuthorizer keyedTables(boolean usable) {
        when(catalog.canonicalCredentialScope("dynamodb")).thenReturn("dynamodb");
        return tables(TableKeyFixtures.builder(TableKeyFixtures.tables(true), TableKeyFixtures.keys(usable)));
    }

    private static SentRequest keyedTableRead() {
        ObjectNode read = JacksonConfig.jsonMapper().createObjectNode().put("TableName", TableKeyFixtures.TABLE);
        read.putObject("Key").putObject("id").put("S", "7");
        return SentRequest.json(read);
    }

    private Optional<ServiceCallRefusal> keyedRead(ApiGatewayIntegrationAuthorizer keyed) {
        return keyed.serviceCallRefusal(null, "dynamodb", "GetItem", keyedTableRead(), "us-east-1", SOURCE,
                TableKeyFixtures.ACCOUNT, false);
    }

    private Optional<String> keyedReadAsCaller(ApiGatewayIntegrationAuthorizer keyed) {
        return keyed.serviceRequestRefusalAs("dynamodb", "GetItem", keyedTableRead(), "us-east-1",
                TableKeyFixtures.ACCOUNT, caller);
    }

    /** A Query request of {@code operation} on {@code topic}, asked of a verified caller. */
    private Optional<String> topicCall(String operation, String member, String topic) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("Action", operation);
        form.putSingle(member, topic);
        return tables().serviceFormRequestRefusalAs("sns", operation, form, "us-east-1", "000000000000", caller);
    }

    /** The authorizer over the generated IAM tables, which name the resource of each operation. */
    private ApiGatewayIntegrationAuthorizer tables() {
        return tables(new ResourceArnBuilder());
    }

    /** {@link #tables()}, finding the resources the service records with {@code arns}. */
    @SuppressWarnings("unchecked")
    private ApiGatewayIntegrationAuthorizer tables(ResourceArnBuilder arns) {
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        IamService iam = mock(IamService.class);
        RoleResourceAccessAuthorizer generated = new RoleResourceAccessAuthorizer(iam,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), mock(Instance.class), arns, conditionContext,
                new PassedRoleLookups(iam, List.of()));
        return new ApiGatewayIntegrationAuthorizer(config, serviceCalls, serviceRoles, generated, catalog,
                regionResolver);
    }

    private Optional<ServiceCallRefusal> refusal(String credentials, boolean callerIdentified) {
        return authorizer.serviceCallRefusal(credentials, "sns", "Publish", SentRequest.json(PUBLISH), "us-east-1",
                SOURCE, "000000000000", callerIdentified);
    }
}
