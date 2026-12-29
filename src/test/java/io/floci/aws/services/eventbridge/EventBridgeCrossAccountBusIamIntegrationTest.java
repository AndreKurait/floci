package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.pipes.PipesTargetInvoker;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.scheduler.ScheduleInvoker;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SqsTestQueue;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridge.model.Rule;
import software.amazon.awssdk.services.eventbridge.model.RuleState;
import software.amazon.awssdk.services.eventbridge.model.Target;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BiConsumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request naming an event bus by its ARN acts on that bus, in its own account and Region, and for another account's
 * bus that bus's resource policy decides beside the caller's own: "With a resource-based policy, you can allow
 * PutEvents, PutRule, and PutTargets API calls from another account" (EventBridge user guide, "Permissions for event
 * buses in Amazon EventBridge"). The caller has a bus of the same name, and a rule on it, which no such request may
 * read or change.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeCrossAccountBusIamIntegrationTest {

    private static final String OWNER = "565656565657";
    private static final String CALLER = "676767676768";
    private static final String PATTERN = "{\"source\":[\"cross\"]}";
    private static final String RULE = "r";

    private final String bus = "cross-" + suffix();
    private final String busArn = "arn:aws:events:us-east-1:" + OWNER + ":event-bus/" + bus;
    private final String ruleArn = "arn:aws:events:us-east-1:" + OWNER + ":rule/" + bus + "/" + RULE;

    private EventBridgeClient owner;
    private EventBridgeClient callerRoot;
    private EventBridgeClient caller;
    private SqsTestQueue ownersQueue;
    private SqsTestQueue callersQueue;

    @Inject
    SqsService sqsService;

    @Inject
    ScheduleInvoker scheduler;

    @Inject
    PipesTargetInvoker pipes;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Each operation taking a bus by its name or ARN that a policy of the bus can allow another account. */
    private enum Operation {
        PUT_RULE("PutRule", (client, bus) -> client.putRule(r -> r.name(RULE).eventBusName(bus).eventPattern(PATTERN)
                .description("changed"))),
        DESCRIBE_RULE("DescribeRule", (client, bus) -> client.describeRule(r -> r.name(RULE).eventBusName(bus))),
        ENABLE_RULE("EnableRule", (client, bus) -> client.enableRule(r -> r.name(RULE).eventBusName(bus))),
        DISABLE_RULE("DisableRule", (client, bus) -> client.disableRule(r -> r.name(RULE).eventBusName(bus))),
        DELETE_RULE("DeleteRule", (client, bus) -> client.deleteRule(r -> r.name(RULE).eventBusName(bus))),
        PUT_TARGETS("PutTargets", (client, bus) -> client.putTargets(r -> r.rule(RULE).eventBusName(bus)
                .targets(Target.builder().id("new").arn("arn:aws:sqs:us-east-1:" + OWNER + ":q").build()))),
        LIST_TARGETS("ListTargetsByRule",
                (client, bus) -> client.listTargetsByRule(r -> r.rule(RULE).eventBusName(bus))),
        REMOVE_TARGETS("RemoveTargets",
                (client, bus) -> client.removeTargets(r -> r.rule(RULE).eventBusName(bus).ids("t"))),
        DESCRIBE_EVENT_BUS("DescribeEventBus", (client, bus) -> client.describeEventBus(r -> r.name(bus))),
        PUT_EVENTS("PutEvents", EventBridgeCrossAccountBusIamIntegrationTest::send);

        private final String action;
        private final BiConsumer<EventBridgeClient, String> call;

        Operation(String operation, BiConsumer<EventBridgeClient, String> call) {
            this.action = "events:" + operation;
            this.call = call;
        }
    }

    @BeforeEach
    void createBuses() {
        owner = AwsTestClients.create(EventBridgeClient.builder(), OWNER, Region.US_EAST_1);
        callerRoot = AwsTestClients.create(EventBridgeClient.builder(), CALLER, Region.US_EAST_1);
        caller = userAllowed("events:*", "*", Region.US_EAST_1);
        ownersQueue = busWithARule(owner, OWNER);
        callersQueue = busWithARule(callerRoot, CALLER);
    }

    @AfterEach
    void deleteBuses() {
        for (EventBridgeClient client : List.of(owner, callerRoot)) {
            for (Rule rule : client.listRules(r -> r.eventBusName(bus)).rules()) {
                List<String> ids = client.listTargetsByRule(r -> r.rule(rule.name()).eventBusName(bus)).targets()
                        .stream().map(Target::id).toList();
                if (!ids.isEmpty()) {
                    client.removeTargets(r -> r.rule(rule.name()).eventBusName(bus).ids(ids));
                }
                client.deleteRule(r -> r.name(rule.name()).eventBusName(bus));
            }
            client.deleteEventBus(r -> r.name(bus));
            client.close();
        }
        caller.close();
        ownersQueue.delete();
        callersQueue.delete();
    }

    @ParameterizedTest
    @EnumSource
    void anotherAccountsBusRefusesWhatItsPolicyDoesNotAllow(Operation operation) {
        String message = denied(() -> operation.call.accept(caller, busArn));

        assertTrue(message.contains(OWNER) && message.endsWith("because no resource-based policy allows the "
                + operation.action + " action"), message);
        assertUnchanged(owner, ownersQueue);
        assertUnchanged(callerRoot, callersQueue);
    }

    @ParameterizedTest
    @EnumSource
    void anotherAccountsBusRefusesACallerWhoseOwnPolicyDoesNotAllowIt(Operation operation) {
        allowOnBus("\"events:*\"", "");
        try (EventBridgeClient ownBusOnly = userAllowed("events:*", "arn:aws:events:*:" + CALLER + ":*",
                Region.US_EAST_1)) {
            String message = denied(() -> operation.call.accept(ownBusOnly, busArn));

            assertTrue(message.endsWith("because no identity-based policy allows the " + operation.action + " action"),
                    message);
        }
        assertUnchanged(owner, ownersQueue);
        assertUnchanged(callerRoot, callersQueue);
    }

    @ParameterizedTest
    @EnumSource
    void anotherAccountsBusIsActedOnWhereItsPolicyAllowsIt(Operation operation) {
        allowOnBus("\"events:*\"", "");
        if (operation == Operation.DELETE_RULE) {
            owner.removeTargets(r -> r.rule(RULE).eventBusName(bus).ids("t"));
        }

        operation.call.accept(caller, busArn);

        switch (operation) {
            case PUT_RULE -> assertEquals("changed", ownersRule().description());
            case DISABLE_RULE -> assertEquals(RuleState.DISABLED, ownersRule().state());
            case DELETE_RULE -> assertTrue(owner.listRules(r -> r.eventBusName(bus)).rules().isEmpty());
            case PUT_TARGETS -> assertEquals(List.of("new", "t"), targetIds(owner));
            case REMOVE_TARGETS -> assertEquals(List.of(), targetIds(owner));
            default -> assertEquals(RuleState.ENABLED, ownersRule().state());
        }
        assertUnchanged(callerRoot, callersQueue);
    }

    /**
     * The guide's own statement for this, "AllowAccountToManageRulesTheyCreated", lets the other account manage the
     * rules it created on the bus and none of the owner's.
     */
    @Test
    void theGuidesPolicyLetsAnotherAccountManageTheRulesItCreated() throws Exception {
        allowOnBus("\"events:PutRule\",\"events:PutTargets\",\"events:DeleteRule\",\"events:RemoveTargets\","
                + "\"events:DisableRule\",\"events:EnableRule\",\"events:DescribeRule\",\"events:ListTargetsByRule\"",
                ",\"Condition\":{\"StringEqualsIfExists\":{\"events:creatorAccount\":\"" + CALLER + "\"}}");
        String created = caller.putRule(r -> r.name("theirs").eventBusName(busArn).eventPattern(PATTERN)).ruleArn();

        assertEquals("arn:aws:events:us-east-1:" + OWNER + ":rule/" + bus + "/theirs", created);
        assertEquals(CALLER, caller.describeRule(r -> r.name("theirs").eventBusName(busArn)).createdBy());
        assertEquals(CALLER, owner.describeRule(r -> r.name("theirs").eventBusName(bus)).createdBy());
        assertEquals(List.of(RULE), callerRoot.listRules(r -> r.eventBusName(bus)).rules().stream().map(Rule::name)
                .toList());
        SqsTestQueue theirs = queueFor("arn:aws:events:us-east-1:" + OWNER + ":rule/*", OWNER);
        caller.putTargets(r -> r.rule("theirs").eventBusName(busArn)
                .targets(Target.builder().id("q").arn(theirs.arn()).build()));
        assertEquals("q", caller.listTargetsByRule(r -> r.rule("theirs").eventBusName(busArn)).targets().getFirst()
                .id());
        send(owner, bus);
        theirs.awaitJson(Duration.ofSeconds(10));
        caller.disableRule(r -> r.name("theirs").eventBusName(busArn));
        caller.enableRule(r -> r.name("theirs").eventBusName(busArn));
        caller.removeTargets(r -> r.rule("theirs").eventBusName(busArn).ids("q"));
        caller.deleteRule(r -> r.name("theirs").eventBusName(busArn));
        theirs.delete();

        denied(() -> Operation.PUT_RULE.call.accept(caller, busArn));
        denied(() -> Operation.DESCRIBE_RULE.call.accept(caller, busArn));
        denied(() -> Operation.DISABLE_RULE.call.accept(caller, busArn));
        denied(() -> Operation.REMOVE_TARGETS.call.accept(caller, busArn));
        assertEquals(List.of(RULE), owner.listRules(r -> r.eventBusName(bus)).rules().stream().map(Rule::name)
                .toList());
    }

    /** Roles take no other account's iam:PassRole, so a bus's policy does not hand its account's roles out with it. */
    @Test
    void aRoleOfTheBussAccountIsNotPassedFromAnother() {
        allowOnBus("\"events:*\"", "");
        String ownersRole = roleOf(OWNER, "events.amazonaws.com");
        try (EventBridgeClient everything = userAllowed("*", "*", Region.US_EAST_1)) {
            String message = denied(() -> everything.putTargets(r -> r.rule(RULE).eventBusName(busArn)
                    .targets(Target.builder().id("bus").arn(busArn).roleArn(ownersRole).build())));

            assertTrue(message.contains("iam:PassRole") && message.contains(ownersRole), message);
        }
        assertUnchanged(owner, ownersQueue);
    }

    /** The event reaches the rules of the bus named, and says who sent it. */
    @Test
    void anEventSentToAnotherAccountsBusReachesThatBusAlone() throws Exception {
        allowOnBus("\"events:PutEvents\"", "");

        PutEventsResponse answer = caller.putEvents(r -> r.entries(e -> e.eventBusName(busArn).source("cross")
                .detailType("t").detail("{}"), e -> e.eventBusName(bus).source("other").detailType("t").detail("{}")));

        assertEquals(0, answer.failedEntryCount());
        JsonNode event = ownersQueue.awaitJson(Duration.ofSeconds(10));
        assertEquals(CALLER, event.path("account").asString());
        assertEquals("us-east-1", event.path("region").asString());
        assertTrue(callersQueue.receive().isEmpty());
        assertTrue(ownersQueue.receive().isEmpty());
    }

    /** The Service Authorization Reference gives neither a resource type, so no policy of the bus can allow them. */
    @Test
    void listingRulesActsInTheCallersAccountAlone() {
        allowOnBus("\"events:*\"", "");

        String rules = denied(() -> caller.listRules(r -> r.eventBusName(busArn)));
        String byTarget = denied(() -> caller.listRuleNamesByTarget(r -> r.eventBusName(busArn)
                .targetArn(ownersQueue.arn())));

        assertTrue(rules.matches("User: arn:aws:iam::" + CALLER + ":user/\\S+ is not authorized to perform: "
                + "events:ListRules on resource: " + busArn
                + " because no resource-based policy allows the events:ListRules action"), rules);
        assertTrue(byTarget.contains("no resource-based policy allows the events:ListRuleNamesByTarget action"),
                byTarget);
    }

    /** These take a bus's name alone, so an ARN is no name, and the caller's bus of that name stays as it is. */
    @Test
    void anOperationTakingANameRefusesAnArn() {
        allowOnBus("\"events:*\"", "");

        invalid(() -> caller.deleteEventBus(r -> r.name(busArn)));
        invalid(() -> caller.updateEventBus(r -> r.name(busArn).description("changed")));
        invalid(() -> callerRoot.putPermission(r -> r.eventBusName(busArn).action("events:PutEvents")
                .principal("*").statementId("s")));
        invalid(() -> callerRoot.removePermission(r -> r.eventBusName(busArn).removeAllPermissions(true)));

        assertNull(callerRoot.describeEventBus(r -> r.name(bus)).policy());
        assertTrue(owner.describeEventBus(r -> r.name(bus)).policy().contains("theOtherAccount"));
        assertUnchanged(callerRoot, callersQueue);
    }

    /** {@code rule/<bus>/<rule>} of a rule named with a slash on the default bus would be a rule of that bus. */
    @Test
    void aRuleOfAnotherBusIsNotReachedThroughTheDefaultOne() {
        allowOnBus("\"events:*\"", "");

        invalid(() -> caller.describeRule(r -> r.name(bus + "/" + RULE)
                .eventBusName("arn:aws:events:us-east-1:" + OWNER + ":event-bus/default")));
    }

    /** A bus of the caller's own in another Region is checked, and acted on, there alone. */
    @Test
    void aBusOfAnotherRegionIsActedOnInItsRegion() {
        String elsewhere = "arn:aws:events:eu-west-1:" + CALLER + ":event-bus/" + bus;
        try (EventBridgeClient there = AwsTestClients.create(EventBridgeClient.builder(), CALLER, Region.EU_WEST_1);
                EventBridgeClient allowedThere = userAllowed("events:*", "arn:aws:events:eu-west-1:" + CALLER + ":*",
                        Region.US_EAST_1)) {
            there.createEventBus(r -> r.name(bus));

            String created = allowedThere.putRule(r -> r.name("far").eventBusName(elsewhere).eventPattern(PATTERN))
                    .ruleArn();

            assertEquals("arn:aws:events:eu-west-1:" + CALLER + ":rule/" + bus + "/far", created);
            assertEquals("far", there.describeRule(r -> r.name("far").eventBusName(bus)).name());
            denied(() -> allowedThere.putRule(r -> r.name("far").eventBusName(bus).eventPattern(PATTERN)));
            allowedThere.deleteRule(r -> r.name("far").eventBusName(elsewhere));
            there.deleteEventBus(r -> r.name(bus));
        }
        assertUnchanged(callerRoot, callersQueue);
    }

    /**
     * Another account's caller may name an event bus or a resource of the bus's account as the target. An event bus
     * needs a role, which that caller may not pass, so it names one that is a target already and keeps its role.
     */
    @Test
    void anotherAccountPutsNoTargetOutsideTheBussAccountButAnEventBus() {
        allowOnBus("\"events:*\"", "");

        invalid(() -> caller.putTargets(r -> r.rule(RULE).eventBusName(busArn)
                .targets(Target.builder().id("mine").arn(callersQueue.arn()).build())));
        assertEquals(List.of("t"), targetIds(owner));

        Target anotherBus = Target.builder().id("bus").arn(busArn.replace(OWNER, CALLER)).build();
        String ownersRole = roleOf(OWNER, "events.amazonaws.com");
        owner.putTargets(r -> r.rule(RULE).eventBusName(bus)
                .targets(anotherBus.toBuilder().roleArn(ownersRole).build()));
        caller.putTargets(r -> r.rule(RULE).eventBusName(busArn).targets(anotherBus));
        owner.putTargets(r -> r.rule(RULE).eventBusName(bus)
                .targets(Target.builder().id("theirs").arn(callersQueue.arn()).build()));
        assertEquals(List.of("bus", "t", "theirs"), targetIds(owner).stream().sorted().toList());
    }

    /** The schedule's role needs the bus's policy to allow it, as a request of that role would. */
    @Test
    void aScheduleSendsToAnotherAccountsBusWhereItsPolicyAllowsTheRole() throws Exception {
        Schedule schedule = JacksonConfig.jsonMapper().readValue("""
                {"name":"s","groupName":"default","accountId":"%s",
                 "arn":"arn:aws:scheduler:us-east-1:%s:schedule/default/s",
                 "target":{"arn":"%s","roleArn":"%s","eventBridgeParameters":{"detailType":"t","source":"cross"}}}
                """.formatted(CALLER, CALLER, busArn, roleOf(CALLER, "scheduler.amazonaws.com")), Schedule.class);

        AwsException refusal = assertThrows(AwsException.class, () -> scheduler.invoke(schedule, Instant.now()));

        assertEquals("AccessDeniedException", refusal.getErrorCode());
        assertTrue(refusal.getMessage().contains("no resource-based policy allows the events:PutEvents action"),
                refusal.getMessage());
        assertUnchanged(owner, ownersQueue);

        allowOnBus("\"events:PutEvents\"", "");
        scheduler.invoke(schedule, Instant.now());

        assertEquals(CALLER, ownersQueue.awaitJson(Duration.ofSeconds(10)).path("account").asString());
        assertUnchanged(callerRoot, callersQueue);
    }

    /** Pipes has a bus "in the same account and Region" as a target, so no policy of another account's bus matters. */
    @Test
    void aPipeSendsToNoBusOfAnotherAccount() throws Exception {
        allowOnBus("\"events:*\"", "");
        Pipe pipe = new Pipe();
        pipe.setName("p");
        pipe.setAccountId(CALLER);
        pipe.setArn("arn:aws:pipes:us-east-1:" + CALLER + ":pipe/p");
        pipe.setRoleArn(roleOf(CALLER, "pipes.amazonaws.com"));
        pipe.setTargetParameters(JacksonConfig.jsonMapper().readTree(
                "{\"EventBridgeEventBusParameters\":{\"Source\":\"cross\",\"DetailType\":\"t\"}}"));
        pipe.setTarget(busArn);

        assertThrows(RuntimeException.class, () -> pipes.invoke(pipe, "{}", "us-east-1"));

        assertUnchanged(owner, ownersQueue);
        assertUnchanged(callerRoot, callersQueue);

        pipe.setTarget(busArn.replace(OWNER, CALLER));
        pipes.invoke(pipe, "{}", "us-east-1");

        assertEquals(CALLER, callersQueue.awaitJson(Duration.ofSeconds(10)).path("account").asString());
        assertUnchanged(owner, ownersQueue);
    }

    /** A role of {@code account} that {@code service} may assume and that may do anything in EventBridge. */
    private String roleOf(String account, String service) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", "cross-" + suffix(), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole"}]}""".formatted(service),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "events:*", "*")));
    }

    private SqsTestQueue busWithARule(EventBridgeClient client, String account) {
        client.createEventBus(r -> r.name(bus));
        String arn = client.putRule(r -> r.name(RULE).eventBusName(bus).eventPattern(PATTERN)).ruleArn();
        SqsTestQueue queue = queueFor(arn, account);
        client.putTargets(r -> r.rule(RULE).eventBusName(bus)
                .targets(Target.builder().id("t").arn(queue.arn()).build()));
        return queue;
    }

    private SqsTestQueue queueFor(String rule, String account) {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, account, "us-east-1", "cross-");
        queue.setPolicy(EnforcementFixtures.eventBridgeDeliveryPolicy(rule));
        return queue;
    }

    private void allowOnBus(String actions, String condition) {
        String resource = "\"" + busArn + "\",\"" + ruleArn.substring(0, ruleArn.lastIndexOf('/')) + "/*\"";
        owner.putPermission(r -> r.eventBusName(bus).policy("""
                {"Version":"2012-10-17","Statement":[{"Sid":"theOtherAccount","Effect":"Allow",
                 "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":[%s],"Resource":[%s]%s}]}
                """.formatted(CALLER, actions, resource, condition)));
    }

    private EventBridgeClient userAllowed(String action, String resource, Region region) {
        String user = "cross-" + suffix();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(CALLER, "iam"), user);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(CALLER, "iam"), user, "buses",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", action, resource)));
        return AwsTestClients.create(EventBridgeClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), region);
    }

    private static void send(EventBridgeClient client, String bus) {
        PutEventsResponse answer = client.putEvents(r -> r.entries(e -> e.eventBusName(bus).source("cross")
                .detailType("t").detail("{}")));
        assertEquals(0, answer.failedEntryCount(), answer.toString());
    }

    private Rule ownersRule() {
        return owner.listRules(r -> r.eventBusName(bus)).rules().getFirst();
    }

    private List<String> targetIds(EventBridgeClient client) {
        return client.listTargetsByRule(r -> r.rule(RULE).eventBusName(bus)).targets().stream().map(Target::id)
                .toList();
    }

    private void assertUnchanged(EventBridgeClient client, SqsTestQueue queue) {
        List<Rule> rules = client.listRules(r -> r.eventBusName(bus)).rules();
        assertEquals(1, rules.size(), rules.toString());
        assertEquals(RuleState.ENABLED, rules.getFirst().state());
        assertNull(rules.getFirst().description());
        assertEquals(List.of("t"), targetIds(client));
        assertTrue(queue.receive().isEmpty());
    }

    private static String denied(Runnable call) {
        EventBridgeException refusal = assertThrows(EventBridgeException.class, call::run);
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode(), refusal.getMessage());
        return refusal.awsErrorDetails().errorMessage();
    }

    private static void invalid(Runnable call) {
        EventBridgeException refusal = assertThrows(EventBridgeException.class, call::run);
        assertEquals("ValidationException", refusal.awsErrorDetails().errorCode(), refusal.getMessage());
    }
}
