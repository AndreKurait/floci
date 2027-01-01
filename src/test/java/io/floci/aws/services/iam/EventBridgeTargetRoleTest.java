package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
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
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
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
import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.AllowingAuthorizers.allowQueueKeys;
import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The role a rule's delivery to a target needs, with IAM enforcement on, as the EventBridge user guide gives it: a
 * target the rule reaches through its resource-based policy needs none, and any other is reached as the role in its
 * RoleArn, a role of the rule's account that trusts EventBridge, looked up in a real {@link IamService} with a real
 * trust evaluation. The roles here may do anything, so that their trust alone decides; what a role needs besides is in
 * {@link EventBridgeCrossTenantTargetsTest}. A refused delivery delivers nothing.
 */
// The invoker builds its API destination client; the class opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeTargetRoleTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String RULE = "arn:aws:events:us-east-1:" + ACCOUNT + ":rule/orders";
    private static final String BUS = "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/central";
    private static final String OTHER_BUS = "arn:aws:events:us-east-1:" + OTHER + ":event-bus/central";
    private static final String V2_BUS = "arn:aws:events:us-east-1:" + ACCOUNT + ":event-busv2/central";
    private static final String DESTINATION = "arn:aws:events:us-east-1:" + ACCOUNT + ":api-destination/hook/1";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
    private static final String OTHER_STREAM = "arn:aws:kinesis:us-east-1:" + OTHER + ":stream/orders";
    private static final String MACHINE = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:orders";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":orders";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:orders";
    private static final String EVENT = "{\"id\":\"e-1\",\"source\":\"orders\",\"detail-type\":\"Placed\","
            + "\"account\":\"" + ACCOUNT + "\",\"region\":\"us-east-1\",\"detail\":{\"n\":1}}";

    private IamService iamService;
    private EmulatorConfig config;
    private EventBridgeService eventBridgeService;
    private EventBridgeV2Service eventBridgeV2Service;
    private KinesisService kinesisService;
    private StepFunctionsService stepFunctionsService;
    private SqsService sqsService;
    private LambdaService lambdaService;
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
        // The other account's bus, the queue and the function take what the rule's account or EventBridge sends them.
        ResourcePolicyProvider open = (scope, resourceArn) -> BUS.equals(resourceArn) ? List.of()
                : List.of(new ResourcePolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["events:PutEvents","sqs:SendMessage",
                  "lambda:InvokeFunction"],"Resource":"%s","Principal":{"Service":"events.amazonaws.com",
                  "AWS":"arn:aws:iam::%s:root"}}]}""".formatted(resourceArn, ACCOUNT),
                AwsArnUtils.parse(resourceArn).accountId()));
        Instance<ResourcePolicyProvider> policies = mock(Instance.class);
        when(policies.iterator()).thenAnswer(call -> List.of(open).iterator());
        AssumeRolePolicyEvaluator trust = new AssumeRolePolicyEvaluator(mapper, evaluator);
        EventBridgeTargetAccess access = new EventBridgeTargetAccess(config,
                ServiceRoleAuthorizers.over(config, iamService),
                new RoleResourceAccessAuthorizer(iamService, evaluator, policies, scps, new ResourceArnBuilder(),
                        mock(IamConditionContextResolver.class), new PassedRoleLookups(iamService, List.of())),
                new ServiceRoleCallAuthorizer(config, iamService, trust, evaluator, policies, scps,
                        mock(IamConditionContextResolver.class), clock),
                new ServiceCallAuthorizer(config, evaluator, policies), allowQueueKeys(),
                allowing(SnsKeyAuthorizer.class), allowing(KinesisKeyAuthorizer.class),
                        allowing(FirehoseKeyAuthorizer.class));

        eventBridgeV2Service = mock(EventBridgeV2Service.class);
        eventBridgeService = mock(EventBridgeService.class);
        when(eventBridgeService.putEvents(anyList(), anyString(), any()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));
        kinesisService = mock(KinesisService.class);
        stepFunctionsService = mock(StepFunctionsService.class);
        sqsService = mock(SqsService.class);
        lambdaService = mock(LambdaService.class);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT);
        when(resolver.getRegion()).thenReturn("us-east-1");
        invoker = new EventBridgeInvoker(lambdaService, sqsService, mock(SnsService.class),
                null, null, kinesisService, eventBridgeService, null, null, stepFunctionsService,
                mock(RedshiftDataService.class), allowing(RedshiftTargetAuthorizer.class), mock(ServiceRegistry.class),
                resolver, mapper, config, null, eventBridgeV2Service, access, null);
    }

    // Catches: a bus of the rule's account, an EventBridge V2 bus or an API destination delivered to with no role.
    @ParameterizedTest
    @ValueSource(strings = {BUS, OTHER_BUS, V2_BUS, DESTINATION, STREAM, MACHINE})
    void aTargetWithoutARoleIsNotDeliveredTo(String target) {
        assertRefused(target, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {BUS, OTHER_BUS, V2_BUS, DESTINATION, STREAM, MACHINE})
    void aTargetWhoseRoleDoesNotTrustEventBridgeIsNotDeliveredTo(String target) {
        assertRefused(target, role(trust("lambda.amazonaws.com", "")));
    }

    @ParameterizedTest
    @ValueSource(strings = {BUS, OTHER_BUS, V2_BUS, STREAM, MACHINE})
    void aTargetWhoseRoleTrustsEventBridgeIsDeliveredTo(String target) {
        invoker.invokeTarget(target(target, role(trust("events.amazonaws.com", ""))), EVENT, "us-east-1", RULE);

        assertDelivered(target);
    }

    // Catches: the trust checked without the rule, so a role that trusts EventBridge for one rule serves every rule.
    @Test
    void aRoleThatTrustsEventBridgeForAnotherRuleIsNotUsed() {
        assertRefused(STREAM, role(trust("events.amazonaws.com",
                ",\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\"" + RULE + "-archive\"}}")));
    }

    // Catches: an API destination refused though its role trusts EventBridge. This one does not exist, which only a
    // delivery that got past the role finds out.
    @Test
    void anApiDestinationIsLookedUpForARoleThatTrustsEventBridge() {
        AwsException missing = assertThrows(AwsException.class, () -> invoker.invokeTarget(
                target(DESTINATION, role(trust("events.amazonaws.com", ""))), EVENT, "us-east-1", RULE));

        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertDelivered(DESTINATION);
    }

    // Catches: a bus of the rule's own account sent to by a role that may not put events on it.
    @Test
    void aBusOfTheRulesAccountIsNotSentToByARoleNotAllowedPutEvents() {
        String role = role(trust("events.amazonaws.com", ""));
        iamService.putRolePolicy("delivery", "anything", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"events:PutRule","Resource":"*"}]}""");

        assertRefused(BUS, role, "AccessDeniedException");
    }

    // Catches: a role of the target's account taken in place of one of the rule's.
    @Test
    void aRoleOfTheTargetsAccountIsNotUsed() {
        assertRefused(OTHER_STREAM, "arn:aws:iam::" + OTHER + ":role/delivery");
    }

    // Catches: every target asked for a role, where the user guide gives queues and functions a resource-based policy.
    @Test
    void aTargetReachedThroughItsResourceBasedPolicyNeedsNoRole() {
        invoker.invokeTarget(target(QUEUE, null), EVENT, "us-east-1", RULE);
        invoker.invokeTarget(target(FUNCTION, null), EVENT, "us-east-1", RULE);

        verify(sqsService).sendMessage(eq("http://localhost:4566/" + ACCOUNT + "/orders"), eq(EVENT), isNull(),
                isNull(), isNull(), eq("us-east-1"));
        verify(lambdaService).invokeArn(eq(FUNCTION), any(byte[].class), eq(InvocationType.Event));
    }

    // Catches: a target of a rule an AWS service manages asked for a role, which only the service could set.
    @ParameterizedTest
    @ValueSource(strings = {BUS, V2_BUS})
    void aBusAManagedRuleSendsToNeedsNoRole(String target) {
        invoker.invokeManagedTarget(target(target, null), EVENT, "us-east-1", RULE, Instant.EPOCH);

        assertDelivered(target);
    }

    // Catches: a managed rule taken for one that may deliver anywhere, past what the target or its account asks.
    @ParameterizedTest
    @ValueSource(strings = {OTHER_BUS, STREAM, MACHINE})
    void aManagedRulesOtherTargetIsStillDeliveredToOnlyAsARoleThatMay(String target) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> invoker.invokeManagedTarget(target(target, null), EVENT, "us-east-1", RULE, Instant.EPOCH));

        assertEquals("FAILED_TO_ASSUME_ROLE", refusal.getErrorCode());
        assertEquals(List.of(), delivered());
    }

    @ParameterizedTest
    @ValueSource(strings = {BUS, OTHER_BUS, V2_BUS, STREAM, OTHER_STREAM, MACHINE})
    void withoutIamEnforcementNoTargetNeedsARole(String target) {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        invoker.invokeTarget(target(target, null), EVENT, "us-east-1", RULE);

        assertDelivered(target);
    }

    /** Refused for a role EventBridge cannot assume. */
    private void assertRefused(String target, String roleArn) {
        assertRefused(target, roleArn, "FAILED_TO_ASSUME_ROLE");
    }

    private void assertRefused(String target, String roleArn, String code) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target(target, roleArn), EVENT, "us-east-1", RULE));

        assertEquals(code, refusal.getErrorCode());
        assertEquals(List.of(), delivered());
    }

    private void assertDelivered(String target) {
        assertEquals(List.of(target), delivered());
    }

    /** The ARNs of the targets something was sent to. */
    private List<String> delivered() {
        return Stream.of(eventBridgeService, eventBridgeV2Service, kinesisService, stepFunctionsService)
                .flatMap(service -> mockingDetails(service).getInvocations().stream())
                .flatMap(call -> switch (call.getMethod().getName()) {
                    case "putEvents" -> Stream.of("arn:aws:events:us-east-1:"
                            + (call.getArgument(2) == null ? ACCOUNT : call.<String>getArgument(2))
                            + ":event-bus/central");
                    case "forwardServiceEvent", "findApiDestinationByArn" -> Stream.of(call.<String>getArgument(0));
                    case "putRecordForAccount" -> Stream.of("arn:aws:kinesis:us-east-1:" + call.getArgument(0)
                            + ":stream/" + call.getArgument(1));
                    case "startExecution" -> Stream.of(call.<String>getArgument(0));
                    default -> Stream.<String>empty();
                }).toList();
    }

    private String role(String trustPolicy) {
        String arn = iamService.createRole("delivery", "/", trustPolicy, null, 3600, null).getArn();
        iamService.putRolePolicy("delivery", "anything", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""");
        return arn;
    }

    private static String trust(String service, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"%s}]}""".formatted(service, condition);
    }

    private static Target target(String arn, String roleArn) {
        Target target = new Target("t-1", arn, null, null);
        target.setRoleArn(roleArn);
        return target;
    }
}
