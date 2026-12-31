package io.floci.aws.services.fis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.fis.model.ExperimentTemplate;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The {@code aws:fis:inject-api-*} and Kinesis stream fault actions in {@link FisService}: the parameters a
 * template must give them, the faults a running one puts in force, and how each completes once its duration runs out.
 */
class FisApiFaultsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT_ID + ":role/fis-role";
    private static final String TARGET_ROLE = "arn:aws:iam::" + ACCOUNT_ID + ":role/app/checkout";
    private static final String STREAM_ARN = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT_ID + ":stream/orders";
    private static final String THROTTLE = "aws:fis:inject-api-throttle-error";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SteppedClock clock = new SteppedClock();
    private final FisExperimentRole role = AllowingAuthorizers.allowing(FisExperimentRole.class);
    private FisStores stores;
    private FisService service;

    @BeforeEach
    void setUp() {
        service = service(false);
    }

    @Test
    void aServiceAwsDoesNotListIsRefusedUnlessAnyServiceIsOn() throws Exception {
        String action = action(THROTTLE, "s3", "GetObject", "100", "PT1M", null);

        AwsException refused = assertThrows(AwsException.class, () -> createTemplate(actions("api", action)));
        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("ec2 and kinesis"), refused.getMessage());

        service = service(true);
        createTemplate(actions("api", action));
    }

    @Test
    void aPercentageOutsideOneToAHundredIsRefused() {
        for (String percentage : List.of("0", "101", "50%")) {
            AwsException refused = assertThrows(AwsException.class, () -> createTemplate(
                    actions("api", action(THROTTLE, "ec2", "DescribeInstances", percentage, "PT1M", null))));
            assertTrue(refused.getMessage().contains("from 1 to 100"), percentage + ": " + refused.getMessage());
        }
    }

    @Test
    void aDurationOutsideAMinuteToTwelveHoursIsRefused() {
        for (String duration : List.of("PT59S", "PT12H1S", "1m")) {
            AwsException refused = assertThrows(AwsException.class, () -> createTemplate(
                    actions("api", action(THROTTLE, "ec2", "DescribeInstances", "100", duration, null))));
            assertTrue(refused.getMessage().contains("one minute to 12 hours"), duration + ": " + refused.getMessage());
        }
    }

    @Test
    void anEmptyOperationBetweenCommasIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> createTemplate(
                actions("api", action(THROTTLE, "ec2", "DescribeInstances,", "100", "PT1M", null))));
        assertTrue(refused.getMessage().contains("separated using commas"), refused.getMessage());
    }

    @Test
    void aRunningActionIsAFaultOnItsTargetRolesCalls() throws Exception {
        start(createTemplate(actions("api",
                action(THROTTLE, "ec2", "DescribeInstances,RunInstances", "40", "PT5M", null))));

        List<FisApiFault> faults = service.activeApiFaults(REGION);

        assertEquals(1, faults.size());
        FisApiFault fault = faults.getFirst();
        assertEquals(FisApiFault.Kind.THROTTLE, fault.kind());
        assertEquals("ec2", fault.service());
        assertEquals(Set.of("DescribeInstances", "RunInstances"), fault.operations());
        assertEquals(40, fault.percentage());
        assertEquals(Set.of(TARGET_ROLE), fault.roleArns());
        assertTrue(fault.matches(TARGET_ROLE, Set.of("ec2"), "RunInstances"));
    }

    @Test
    void theActionCompletesWhenItsDurationRunsOutAndTheExperimentWithIt() throws Exception {
        String id = start(createTemplate(actions("api",
                action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", null))));
        double started = experiment(id).path("startTime").asDouble();

        clock.advance(Duration.ofSeconds(59));
        assertEquals("running", experiment(id).path("actions").path("api").path("state").path("status").asString());
        assertEquals(1, service.activeApiFaults(REGION).size());

        clock.advance(Duration.ofSeconds(30));
        JsonNode experiment = experiment(id);
        JsonNode action = experiment.path("actions").path("api");
        assertEquals("completed", action.path("state").path("status").asString());
        assertEquals(started + 60, action.path("endTime").asDouble(), 0.001);
        assertEquals("completed", experiment.path("state").path("status").asString());
        assertEquals(started + 60, experiment.path("endTime").asDouble(), 0.001);
        assertTrue(service.activeApiFaults(REGION).isEmpty());
    }

    @Test
    void anActionThatStartsAfterAnotherStartsWhenThatOneCompletes() throws Exception {
        String id = start(createTemplate(actions(
                "first", action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", null),
                "second", action("aws:fis:inject-api-internal-error", "kinesis", "PutRecord", "100", "PT2M",
                        "first"))));
        double started = experiment(id).path("startTime").asDouble();

        clock.advance(Duration.ofSeconds(90));
        JsonNode second = experiment(id).path("actions").path("second");
        assertEquals("running", second.path("state").path("status").asString());
        assertEquals(started + 60, second.path("startTime").asDouble(), 0.001);
        List<FisApiFault> faults = service.activeApiFaults(REGION);
        assertEquals(1, faults.size());
        assertEquals(FisApiFault.Kind.INTERNAL, faults.getFirst().kind());

        clock.advance(Duration.ofSeconds(90));
        JsonNode experiment = experiment(id);
        assertEquals("completed", experiment.path("state").path("status").asString());
        assertEquals(started + 180, experiment.path("endTime").asDouble(), 0.001);
    }

    @Test
    void anotherKindOfActionKeepsTheExperimentRunning() throws Exception {
        String id = start(createTemplate(actions(
                "api", action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", null),
                "wait", "{\"actionId\":\"aws:fis:wait\",\"parameters\":{\"duration\":\"PT1M\"}}")));

        clock.advance(Duration.ofMinutes(5));

        JsonNode experiment = experiment(id);
        assertEquals("completed", experiment.path("actions").path("api").path("state").path("status").asString());
        assertEquals("running", experiment.path("actions").path("wait").path("state").path("status").asString());
        assertEquals("running", experiment.path("state").path("status").asString());
    }

    @Test
    void aRegionOrAccountWithoutAnInjectApiExperimentKeepsNothing() throws Exception {
        for (int i = 0; i < 100; i++) {
            assertTrue(service.activeApiFaults("xx-test-" + i).isEmpty());
        }
        assertEquals(0, service.keptApiFaultKeys());

        start(createTemplate(actions("api",
                action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", null))));
        assertEquals(1, service.activeApiFaults(REGION).size());
        clock.advance(Duration.ofMinutes(2));

        assertTrue(service.activeApiFaults(REGION).isEmpty());
        assertEquals(0, service.keptApiFaultKeys());
    }

    @Test
    void aRunningExperimentIsFoundAgainAfterARestart() throws Exception {
        start(createTemplate(actions("api",
                action(THROTTLE, "ec2", "DescribeInstances", "100", "PT10M", null))));

        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT_ID);
        FisService restarted = new FisService(stores, mapper, resolver, new FisCatalog(mapper, resolver),
                new Random(), () -> false, clock, role);

        assertEquals(1, restarted.activeApiFaults(REGION).size());
    }

    @Test
    void aStoredTemplateWhoseDurationWasNeverCheckedIsRefusedAtStart() throws Exception {
        String templateId = createTemplate(actions("api",
                action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", null)));
        String key = REGION + "::template::" + templateId;
        ExperimentTemplate stored = stores.templates.get(key).orElseThrow();
        stored.getActions().get("api").getParameters().put("duration", "forever");
        stores.templates.put(key, stored);

        AwsException refused = assertThrows(AwsException.class, () -> start(templateId));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("one minute to 12 hours"), refused.getMessage());
    }

    @Test
    void stoppingTheExperimentEndsItsFaults() throws Exception {
        String id = start(createTemplate(actions("api",
                action(THROTTLE, "ec2", "DescribeInstances", "100", "PT10M", null))));
        assertEquals(1, service.activeApiFaults(REGION).size());

        service.stopExperiment(REGION, id);

        assertTrue(service.activeApiFaults(REGION).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(FisStreamFault.Kind.class)
    void aStreamActionIsAFaultOnItsStreamsUntilItsDurationRunsOut(FisStreamFault.Kind kind) throws Exception {
        String id = start(createStreamTemplate(kind, "40", "PT1M"));

        assertEquals(List.of(new FisStreamFault(kind, 40, Set.of(STREAM_ARN))), service.activeStreamFaults(REGION));
        assertTrue(service.activeApiFaults(REGION).isEmpty());

        clock.advance(Duration.ofSeconds(61));
        assertTrue(service.activeStreamFaults(REGION).isEmpty());
        assertEquals("completed", experiment(id).path("state").path("status").asString());
    }

    @ParameterizedTest
    @EnumSource(FisStreamFault.Kind.class)
    void aStreamActionsParametersAreChecked(FisStreamFault.Kind kind) {
        AwsException percentage = assertThrows(AwsException.class, () -> createStreamTemplate(kind, "101", "PT1M"));
        assertTrue(percentage.getMessage().contains("from 1 to 100"), percentage.getMessage());
        AwsException duration = assertThrows(AwsException.class, () -> createStreamTemplate(kind, "100", "PT13H"));
        assertTrue(duration.getMessage().contains("one minute to 12 hours"), duration.getMessage());
    }

    @Test
    void anActionTheRoleMayNotInjectFailsTheExperiment() throws Exception {
        refuse("StopInstances", null);
        String id = start(createTemplate(actions(
                "wait", "{\"actionId\":\"aws:fis:wait\",\"parameters\":{\"duration\":\"PT1M\"}}",
                "api", action(THROTTLE, "ec2", "StopInstances", "100", "PT1M", null),
                "after", action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", "api"))));

        assertTrue(service.activeApiFaults(REGION).isEmpty());
        assertEquals(0, service.keptApiFaultKeys());
        JsonNode experiment = experiment(id);
        assertEquals("failed", experiment.path("state").path("status").asString());
        assertEquals("not allowed", experiment.path("state").path("reason").asString());
        assertEquals("""
                {"accountId":"000000000000","code":"AuthorizationFailure","location":"api"}""",
                experiment.path("state").path("error").toString());
        assertEquals(List.of("stopped", "failed", "cancelled"), statuses(experiment, "wait", "api", "after"));
    }

    @Test
    void anActionThatWaitsIsJudgedWhenItStarts() throws Exception {
        refuse("RunInstances", null);
        String id = start(createTemplate(actions(
                "second", action(THROTTLE, "ec2", "RunInstances", "100", "PT10M", "first"),
                "first", action(THROTTLE, "ec2", "DescribeInstances", "100", "PT2M", null),
                "short", action(THROTTLE, "ec2", "DescribeImages", "100", "PT1M", null),
                "long", action(THROTTLE, "ec2", "DescribeVolumes", "100", "PT3M", null))));
        assertEquals(3, service.activeApiFaults(REGION).size());

        clock.advance(Duration.ofMinutes(5));

        assertTrue(service.activeApiFaults(REGION).isEmpty());
        JsonNode experiment = experiment(id);
        assertEquals("failed", experiment.path("state").path("status").asString());
        assertEquals(List.of("failed", "completed", "completed", "stopped"),
                statuses(experiment, "second", "first", "short", "long"));
        assertEquals(experiment.path("startTime").asDouble() + 120, experiment.path("endTime").asDouble());
    }

    @Test
    void aMultiAccountExperimentIsJudgedOnItsOwnAccountsTargets() throws Exception {
        String accountRole = "arn:aws:iam::" + ACCOUNT_ID + ":role/target-account";
        refuse("DescribeInstances", accountRole);
        String action = action(THROTTLE, "ec2", "DescribeInstances", "100", "PT1M", null);
        String foreignRole = TARGET_ROLE.replace(ACCOUNT_ID, "111122223333");

        String ownAccount = multiAccountTemplate(TARGET_ROLE + "\",\"" + foreignRole, action);
        service.createTargetAccountConfiguration(REGION, ownAccount, ACCOUNT_ID, mapper.readTree("""
                {"clientToken":"%s","roleArn":"%s"}""".formatted(UUID.randomUUID(), accountRole)));
        assertEquals("failed", experiment(start(ownAccount)).path("state").path("status").asString());
        verify(role).refusal(any(), any(), eq(Set.of(TARGET_ROLE)), eq(accountRole));

        String otherAccount = multiAccountTemplate(foreignRole, action);
        service.createTargetAccountConfiguration(REGION, otherAccount, "111122223333", mapper.readTree("""
                {"clientToken":"%s","roleArn":"%s"}""".formatted(UUID.randomUUID(), foreignRole)));
        assertEquals("running", experiment(start(otherAccount)).path("state").path("status").asString());
        verifyNoMoreInteractions(role);
    }

    /** Refuses the fault in {@code operation} to an experiment with {@code accountRole}, null for none. */
    private void refuse(String operation, String accountRole) {
        when(role.refusal(any(), argThat(action -> action != null && operation.equals(
                action.path("parameters").path("operations").asString())), any(), eq(accountRole)))
                .thenReturn(Optional.of("not allowed"));
        clearInvocations(role);
    }

    private static List<String> statuses(JsonNode experiment, String... actions) {
        return Stream.of(actions).map(action -> experiment.path("actions").path(action).path("state")
                .path("status").asString()).toList();
    }

    private String multiAccountTemplate(String roles, String action) throws Exception {
        return createTemplate("""
                {"roles":{"resourceType":"aws:iam:role","resourceArns":["%s"],"selectionMode":"ALL"}}
                """.formatted(roles), actions("api", action), "multi-account");
    }

    private String createStreamTemplate(FisStreamFault.Kind kind, String percentage, String duration)
            throws Exception {
        return createTemplate("""
                {"streams":{"resourceType":"aws:kinesis:stream","resourceArns":["%s"],"selectionMode":"ALL"}}
                """.formatted(STREAM_ARN), actions("impair", """
                {"actionId":"%s","targets":{"KinesisStreams":"streams"},
                 "parameters":{"percentage":"%s","duration":"%s"}}
                """.formatted(kind.actionId(), percentage, duration)));
    }

    private FisService service(boolean anyService) {
        stores = FisStores.inMemory();
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT_ID);
        return new FisService(stores, mapper, resolver, new FisCatalog(mapper, resolver), new Random(),
                () -> anyService, clock, role);
    }

    private static String action(String actionId, String service, String operations, String percentage,
                                 String duration, String startAfter) {
        return """
                {"actionId":"%s","targets":{"Roles":"roles"},%s
                 "parameters":{"service":"%s","operations":"%s","percentage":"%s","duration":"%s"}}
                """.formatted(actionId, startAfter == null ? "" : "\"startAfter\":[\"" + startAfter + "\"],",
                service, operations, percentage, duration);
    }

    private static String actions(String... namesAndActions) {
        StringBuilder actions = new StringBuilder("{");
        for (int i = 0; i < namesAndActions.length; i += 2) {
            actions.append(i == 0 ? "" : ",").append('"').append(namesAndActions[i]).append("\":")
                    .append(namesAndActions[i + 1]);
        }
        return actions.append('}').toString();
    }

    private String createTemplate(String actions) throws Exception {
        return createTemplate("""
                {"roles":{"resourceType":"aws:iam:role","resourceArns":["%s"],"selectionMode":"ALL"}}
                """.formatted(TARGET_ROLE), actions);
    }

    private String createTemplate(String targets, String actions) throws Exception {
        return createTemplate(targets, actions, "single-account");
    }

    private String createTemplate(String targets, String actions, String accountTargeting) throws Exception {
        ObjectNode template = (ObjectNode) mapper.readTree("""
                {
                  "clientToken":"%s",
                  "description":"inject-api template",
                  "roleArn":"%s",
                  "stopConditions":[{"source":"none"}],
                  "experimentOptions":{"accountTargeting":"%s"},
                  "targets":%s,
                  "actions":%s
                }
                """.formatted(UUID.randomUUID(), ROLE_ARN, accountTargeting, targets, actions));
        return service.createExperimentTemplate(REGION, template).path("experimentTemplate").path("id").asString();
    }

    private String start(String templateId) throws Exception {
        return service.startExperiment(REGION, mapper.readTree("""
                {"clientToken":"%s","experimentTemplateId":"%s"}
                """.formatted(UUID.randomUUID(), templateId))).path("experiment").path("id").asString();
    }

    private JsonNode experiment(String id) {
        return service.getExperiment(REGION, id).path("experiment");
    }

    /** A clock that stands still until the test moves it on. */
    private static final class SteppedClock extends Clock {

        private Instant instant = Instant.parse("2026-11-17T12:00:00Z");

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
