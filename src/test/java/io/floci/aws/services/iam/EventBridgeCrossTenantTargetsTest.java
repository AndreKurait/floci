package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.EventBridgeTargetAccess;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.redshiftdata.RedshiftTargetAuthorizer;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ServiceRoleAuthorizers;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowQueueKeys;
import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A rule's deliveries to targets EventBridge reaches through the target's execution role, under IAM enforcement,
 * decided by a real {@link IamService}, {@link IamPolicyEvaluator} and trust evaluation: an event bus of another
 * account, a Kinesis stream and a Step Functions state machine. A refused delivery delivers nothing.
 */
// The invoker builds its API destination client; the class opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeCrossTenantTargetsTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String RULE = "arn:aws:events:us-east-1:" + ACCOUNT + ":rule/orders";
    private static final String OTHER_BUS = "arn:aws:events:us-east-1:" + OTHER + ":event-bus/central";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
    private static final String OTHER_STREAM = "arn:aws:kinesis:us-east-1:" + OTHER + ":stream/orders";
    private static final String MACHINE = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:orders";
    private static final String OTHER_MACHINE = "arn:aws:states:us-east-1:" + OTHER + ":stateMachine:orders";
    private static final String EVENT = "{\"id\":\"e-1\",\"source\":\"orders\",\"detail-type\":\"Placed\","
            + "\"account\":\"" + ACCOUNT + "\",\"region\":\"us-east-1\",\"detail\":{\"n\":1}}";
    private static final String TRUSTS_EVENTBRIDGE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    private final Map<String, String> busPolicies = new HashMap<>();
    private IamService iamService;
    private EmulatorConfig config;
    private EventBridgeService eventBridgeService;
    private KinesisService kinesisService;
    private StepFunctionsService stepFunctionsService;
    private LambdaService lambdaService;
    private SqsService sqsService;
    private SnsService snsService;
    private EventBridgeInvoker invoker;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        iamService = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, clock);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.baseUrl()).thenReturn("http://localhost:4566");

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        Instance<ScpProvider> scps = mock(Instance.class);
        ResourcePolicyProvider buses = (scope, resourceArn) -> busPolicies.containsKey(resourceArn)
                ? List.of(new ResourcePolicy(busPolicies.get(resourceArn), OTHER)) : List.of();
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(buses).iterator());
        AssumeRolePolicyEvaluator trust = new AssumeRolePolicyEvaluator(mapper, evaluator);
        ServiceRoleAuthorizer serviceRoles = ServiceRoleAuthorizers.over(config, iamService);
        ServiceRoleCallAuthorizer roleSessions = new ServiceRoleCallAuthorizer(config, iamService, trust, evaluator,
                providers, scps, mock(IamConditionContextResolver.class), clock);
        RoleResourceAccessAuthorizer roleAccess = new RoleResourceAccessAuthorizer(iamService, evaluator, providers,
                scps, new ResourceArnBuilder(), mock(IamConditionContextResolver.class),
                new PassedRoleLookups(iamService, List.of()));

        eventBridgeService = mock(EventBridgeService.class);
        when(eventBridgeService.putEvents(anyList(), anyString(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));
        kinesisService = mock(KinesisService.class);
        stepFunctionsService = mock(StepFunctionsService.class);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT);
        when(resolver.getRegion()).thenReturn("us-east-1");
        lambdaService = mock(LambdaService.class);
        sqsService = mock(SqsService.class);
        snsService = mock(SnsService.class);
        invoker = new EventBridgeInvoker(lambdaService, sqsService, snsService,
                null, null, kinesisService, eventBridgeService, null, null, stepFunctionsService,
                mock(RedshiftDataService.class), allowing(RedshiftTargetAuthorizer.class), mock(ServiceRegistry.class),
                resolver, mapper, config, null,
                null, new EventBridgeTargetAccess(config, serviceRoles, roleAccess, roleSessions,
                        new ServiceCallAuthorizer(config, evaluator, providers),
                        allowQueueKeys(), allowing(SnsKeyAuthorizer.class),
                        allowing(KinesisKeyAuthorizer.class),
                        allowing(FirehoseKeyAuthorizer.class)));
    }

    // Catches: an event bus of another account delivered to with no role, against the user guide's rule.
    @Test
    void anotherAccountsBusIsNotSentToWithoutARole() {
        allowPutEventsOnTheOtherBus();

        assertTrue(notAssumed(target(OTHER_BUS, null)).getMessage().contains("has no RoleArn"));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    // Catches: the bus's policy alone letting a role send to it from another account.
    @Test
    void anotherAccountsBusIsNotSentToByARoleNotAllowedPutEvents() {
        allowPutEventsOnTheOtherBus();

        refused(target(OTHER_BUS, role("relay", null)));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    @Test
    void anotherAccountsBusIsSentToByARoleAllowedPutEventsThatItsPolicyAllows() {
        allowPutEventsOnTheOtherBus();

        invoker.invokeTarget(target(OTHER_BUS, role("relay", allow("events:PutEvents", OTHER_BUS))), EVENT,
                "us-east-1", RULE);

        verify(eventBridgeService).putEvents(anyList(), eq("us-east-1"), eq(OTHER));
    }

    // Catches: the role's own policy alone letting it send into another account's bus.
    @Test
    void anotherAccountsBusIsNotSentToWhenItsPolicyAllowsNothing() {
        refused(target(OTHER_BUS, role("relay", allow("events:PutEvents", OTHER_BUS))));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    // Catches: a forward to another account's bus decided without events:eventBusInvocation, which a receiving bus
    // policy may require.
    @Test
    void anotherAccountsBusThatAllowsForwardedEventsOnlyIsSentTo() {
        busPolicies.put(OTHER_BUS, forwardedEventsPolicy(OTHER_BUS));

        invoker.invokeTarget(target(OTHER_BUS, role("relay", allow("events:PutEvents", OTHER_BUS))), EVENT,
                "us-east-1", RULE);

        verify(eventBridgeService).putEvents(anyList(), eq("us-east-1"), eq(OTHER));
    }

    @Test
    void anotherAccountsBusThatDeniesForwardedEventsIsNotSentTo() {
        busPolicies.put(OTHER_BUS, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"events:PutEvents","Resource":"%2$s"},
                 {"Effect":"Deny","Principal":"*","Action":"events:PutEvents","Resource":"%2$s",
                  "Condition":{"Bool":{"events:eventBusInvocation":"true"}}}]}""".formatted(ACCOUNT, OTHER_BUS));

        refused(target(OTHER_BUS, role("relay", allow("events:PutEvents", OTHER_BUS))));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    // Catches: a forward to a bus of another Region taken for an event bus invocation, which the user guide says is
    // one only "when the rule and the target event bus are in the same Region".
    @Test
    void aForwardToABusOfAnotherRegionIsNoEventBusInvocation() {
        String bus = "arn:aws:events:us-west-2:" + OTHER + ":event-bus/central";
        busPolicies.put(bus, forwardedEventsPolicy(bus));

        refused(target(bus, role("relay", allow("events:PutEvents", bus))));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    @Test
    void aStreamIsNotWrittenToWithoutARole() {
        assertTrue(notAssumed(target(STREAM, null)).getMessage().contains("has no RoleArn"));

        verify(kinesisService, never()).putRecordForAccount(any(), any(), any(), any(), any());
    }

    @Test
    void aStreamIsWrittenToByARoleAllowedPutRecord() {
        invoker.invokeTarget(target(STREAM, role("writer", allow("kinesis:PutRecord", STREAM))), EVENT,
                "us-east-1", RULE);

        verify(kinesisService).putRecordForAccount(eq(ACCOUNT), eq("orders"), any(), eq("e-1"), eq("us-east-1"));
    }

    // Catches: a record written into another account's stream, whose policy Floci does not read yet.
    @Test
    void anotherAccountsStreamIsNotWrittenTo() {
        AwsException refusal = refused(target(OTHER_STREAM, role("writer", allow("kinesis:PutRecord", "*"))));

        assertTrue(refusal.getMessage().contains("stream policies"), refusal.getMessage());
        verify(kinesisService, never()).putRecordForAccount(any(), any(), any(), any(), any());
    }

    @Test
    void aStateMachineIsNotStartedWithoutARole() {
        assertTrue(notAssumed(target(MACHINE, null)).getMessage().contains("has no RoleArn"));

        verify(stepFunctionsService, never()).startExecution(any(), any(), any(), any());
    }

    // Catches: a role that does not trust EventBridge used to start an execution.
    @Test
    void aStateMachineIsNotStartedByARoleThatDoesNotTrustEventBridge() {
        String untrusted = iamService.createRole("untrusted", "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                null, 3600, null).getArn();
        iamService.putRolePolicy("untrusted", "start", allow("states:StartExecution", MACHINE));

        notAssumed(target(MACHINE, untrusted));

        verify(stepFunctionsService, never()).startExecution(any(), any(), any(), any());
    }

    @Test
    void aStateMachineIsStartedByARoleAllowedStartExecution() {
        invoker.invokeTarget(target(MACHINE, role("starter", allow("states:StartExecution", MACHINE))), EVENT,
                "us-east-1", RULE);

        verify(stepFunctionsService).startExecution(eq(MACHINE), any(), eq(EVENT), eq("us-east-1"));
    }

    // Catches: an execution started in another account's state machine, which no rule may target.
    @Test
    void anotherAccountsStateMachineIsNotStarted() {
        AwsException refusal = refused(target(OTHER_MACHINE, role("starter", allow("states:StartExecution", "*"))));

        assertTrue(refusal.getMessage().contains("delivers to no state machine of another account"),
                refusal.getMessage());
        verify(stepFunctionsService, never()).startExecution(any(), any(), any(), any());
    }

    // Catches: a role of another partition, with the rule's account id, taken for one of the rule's account.
    @Test
    void aRoleOfAnotherPartitionIsNotUsed() {
        role("writer", allow("kinesis:PutRecord", STREAM));

        assertNotOfTheRulesPartition(target(STREAM, otherPartition("writer")));

        verify(kinesisService, never()).putRecordForAccount(any(), any(), any(), any(), any());
    }

    @Test
    void aRoleOfAnotherPartitionSendsToNoBus() {
        allowPutEventsOnTheOtherBus();
        role("relay", allow("events:PutEvents", OTHER_BUS));

        assertNotOfTheRulesPartition(target(OTHER_BUS, otherPartition("relay")));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    @Test
    void aRoleOfAnotherPartitionStartsNoStateMachine() {
        role("starter", allow("states:StartExecution", MACHINE));

        assertNotOfTheRulesPartition(target(MACHINE, otherPartition("starter")));

        verify(stepFunctionsService, never()).startExecution(any(), any(), any(), any());
    }

    // Catches: a target of another partition delivered to through a role of the rule's partition allowed everything.
    @Test
    void aStreamOfAnotherPartitionIsNotWrittenTo() {
        String stream = "arn:aws-cn:kinesis:cn-north-1:" + ACCOUNT + ":stream/orders";

        assertTargetNotOfTheRulesPartition(target(stream, role("writer", allow("kinesis:PutRecord", "*"))));

        verify(kinesisService, never()).putRecordForAccount(any(), any(), any(), any(), any());
    }

    @Test
    void aStateMachineOfAnotherPartitionIsNotStarted() {
        String machine = "arn:aws-cn:states:cn-north-1:" + ACCOUNT + ":stateMachine:orders";

        assertTargetNotOfTheRulesPartition(target(machine, role("starter", allow("states:StartExecution", "*"))));

        verify(stepFunctionsService, never()).startExecution(any(), any(), any(), any());
    }

    @Test
    void aBusOfAnotherPartitionIsNotSentTo() {
        String bus = "arn:aws-cn:events:cn-north-1:" + OTHER + ":event-bus/central";
        busPolicies.put(bus, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"events:PutEvents",
                  "Resource":"%s"}]}""".formatted(bus));

        assertTargetNotOfTheRulesPartition(target(bus, role("relay", allow("events:PutEvents", "*"))));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    // Catches: a check made as the role and not as a session of it, which no aws:TokenIssueTime condition matches,
    // such as the Deny IAM adds when a role's active sessions are revoked.
    @Test
    void aRoleWhoseSessionsAreRevokedDeliversNothing() {
        String writer = role("writer", allow("kinesis:PutRecord", STREAM));
        revokeSessions("writer");

        refused(target(STREAM, writer));

        verify(kinesisService, never()).putRecordForAccount(any(), any(), any(), any(), any());
    }

    @Test
    void aRoleWhoseSessionsAreRevokedSendsToNoBus() {
        allowPutEventsOnTheOtherBus();
        String relay = role("relay", allow("events:PutEvents", OTHER_BUS));
        revokeSessions("relay");

        refused(target(OTHER_BUS, relay));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    @Test
    void aRoleWhoseSessionsAreRevokedStartsNoStateMachine() {
        String starter = role("starter", allow("states:StartExecution", MACHINE));
        revokeSessions("starter");

        refused(target(MACHINE, starter));

        verify(stepFunctionsService, never()).startExecution(any(), any(), any(), any());
    }

    // Catches: a check made as the role and not as a session of it, which a grant to the role's sessions alone,
    // those with an aws:TokenIssueTime, does not allow.
    @Test
    void aGrantToSessionsOfTheRoleAllowsItsDelivery() {
        String writer = role("writer", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kinesis:PutRecord","Resource":"%s",
                  "Condition":{"Null":{"aws:TokenIssueTime":"false"}}}]}""".formatted(STREAM));

        invoker.invokeTarget(target(STREAM, writer), EVENT, "us-east-1", RULE);

        verify(kinesisService).putRecordForAccount(eq(ACCOUNT), eq("orders"), any(), eq("e-1"), eq("us-east-1"));
    }

    // Catches: a role with a permissions boundary spared by a NotPrincipal Deny, which the IAM User Guide says "will
    // always deny any IAM principal that has a permissions boundary policy attached".
    @Test
    void aBusPolicysNotPrincipalDenyRefusesARoleWithAPermissionsBoundary() {
        String relay = role("relay", allow("events:PutEvents", OTHER_BUS));
        denyAllButTheRelayOnTheOtherBus(relay);
        String boundary = iamService.createPolicy("limit", "/", null, allow("events:PutEvents", "*"), null).getArn();
        iamService.putRolePermissionsBoundary("relay", boundary);

        refused(target(OTHER_BUS, relay));

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), anyString());
    }

    @Test
    void aBusPolicysNotPrincipalDenySparesTheRoleItNamesWithoutAPermissionsBoundary() {
        String relay = role("relay", allow("events:PutEvents", OTHER_BUS));
        denyAllButTheRelayOnTheOtherBus(relay);

        invoker.invokeTarget(target(OTHER_BUS, relay), EVENT, "us-east-1", RULE);

        verify(eventBridgeService).putEvents(anyList(), eq("us-east-1"), eq(OTHER));
    }

    @Test
    void withoutIamEnforcementEveryTargetIsDeliveredToAsBefore() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        invoker.invokeTarget(target(OTHER_BUS, null), EVENT, "us-east-1", RULE);
        invoker.invokeTarget(target(OTHER_STREAM, null), EVENT, "us-east-1", RULE);
        invoker.invokeTarget(target(OTHER_MACHINE, null), EVENT, "us-east-1", RULE);

        verify(eventBridgeService).putEvents(anyList(), eq("us-east-1"), eq(OTHER));
        verify(kinesisService).putRecordForAccount(eq(OTHER), eq("orders"), any(), eq("e-1"), eq("us-east-1"));
        verify(stepFunctionsService).startExecution(eq(OTHER_MACHINE), any(), eq(EVENT), eq("us-east-1"));
    }

    private AwsException refused(Target target) {
        return refused(target, "AccessDeniedException");
    }

    /** The refusal of a target with no role EventBridge can assume, which goes by a code of its own. */
    private AwsException notAssumed(Target target) {
        return refused(target, "FAILED_TO_ASSUME_ROLE");
    }

    private AwsException refused(Target target, String code) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target, EVENT, "us-east-1", RULE));
        assertEquals(code, refusal.getErrorCode());
        assertEquals(403, refusal.getHttpStatus());
        return refusal;
    }

    private void assertNotOfTheRulesPartition(Target target) {
        AwsException refusal = notAssumed(target);
        assertTrue(refusal.getMessage().contains("The role " + target.getRoleArn() + " is not of the rule's partition"),
                refusal.getMessage());
    }

    // Catches: a Lambda, SQS or SNS target of another partition with no role, delivered to as its own policy allowed.
    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws-cn:lambda:cn-north-1:" + ACCOUNT + ":function:orders",
            "arn:aws-cn:sqs:cn-north-1:" + ACCOUNT + ":orders",
            "arn:aws-cn:sns:cn-north-1:" + ACCOUNT + ":orders"})
    void aTargetOfAnotherPartitionWithNoRoleIsNotDeliveredTo(String targetArn) {
        busPolicies.put(targetArn, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"events.amazonaws.com"},
                  "Action":["lambda:InvokeFunction","sqs:SendMessage","sns:Publish"],"Resource":"%s"}]}"""
                .formatted(targetArn));

        assertTargetNotOfTheRulesPartition(target(targetArn, null));

        verify(lambdaService, never()).invokeArn(any(), any(), any());
        verify(sqsService, never()).sendMessage(any(), any(), any(), any(), any(), any());
        verify(snsService, never()).publish(any(), any(), any(), any(), any());
    }

    private void assertTargetNotOfTheRulesPartition(Target target) {
        AwsException refusal = refused(target);
        assertTrue(refusal.getMessage().contains("The target " + target.getArn() + " is not of the rule's partition"),
                refusal.getMessage());
    }

    /** A bus policy that allows only events a rule of the rule's account forwards to it. */
    private static String forwardedEventsPolicy(String bus) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"events:PutEvents","Resource":"%s",
                  "Condition":{"Bool":{"events:eventBusInvocation":"true"}}}]}""".formatted(ACCOUNT, bus);
    }

    private void allowPutEventsOnTheOtherBus() {
        busPolicies.put(OTHER_BUS, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"events:PutEvents","Resource":"%s"}]}"""
                .formatted(ACCOUNT, OTHER_BUS));
    }

    /** The other bus allows the rule's account, and denies everyone but that account and {@code relay}. */
    private void denyAllButTheRelayOnTheOtherBus(String relay) {
        busPolicies.put(OTHER_BUS, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"events:PutEvents","Resource":"%2$s"},
                 {"Effect":"Deny","NotPrincipal":{"AWS":["arn:aws:iam::%1$s:root","%3$s"]},
                  "Action":"events:PutEvents","Resource":"%2$s"}]}""".formatted(ACCOUNT, OTHER_BUS, relay));
    }

    /** The Deny IAM attaches when the role's active sessions are revoked, for every session issued until 2099. */
    private void revokeSessions(String roleName) {
        iamService.putRolePolicy(roleName, "revoke-older-sessions", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*",
                  "Condition":{"DateLessThan":{"aws:TokenIssueTime":"2099-01-01T00:00:00Z"}}}]}""");
    }

    private static String otherPartition(String roleName) {
        return "arn:aws-cn:iam::" + ACCOUNT + ":role/" + roleName;
    }

    /** A role of the rule's account that trusts EventBridge, with {@code policy} as its one inline policy. */
    private String role(String name, String policy) {
        String arn = iamService.createRole(name, "/", TRUSTS_EVENTBRIDGE, null, 3600, null).getArn();
        if (policy != null) {
            iamService.putRolePolicy(name, "delivery", policy);
        }
        return arn;
    }

    private static String allow(String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource);
    }

    private static Target target(String arn, String roleArn) {
        Target target = new Target("t-1", arn, null, null);
        target.setRoleArn(roleArn);
        return target;
    }
}
