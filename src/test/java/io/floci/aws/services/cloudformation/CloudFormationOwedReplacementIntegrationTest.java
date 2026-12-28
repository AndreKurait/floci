package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.ConfigRule;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.Rule;
import software.amazon.awssdk.services.eventbridge.model.Tag;
import software.amazon.awssdk.services.eventbridge.model.Target;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Topic;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * An update made a replacement, its rollback could not delete it, and {@code ResourcesToSkip} left it behind. The
 * resource still owes it a delete, so for some types its name is not taken by somebody else when a later update asks
 * for it again. What somebody makes under that name after removing it is theirs, and stays.
 */
@QuarkusTest
class CloudFormationOwedReplacementIntegrationTest {

    private static final AwsException NOT_DELETED = new AwsException("InternalError", "not deleted", 500);
    private static final String LEFT_IN_PLACE = " is no longer the one this stack created, so it is left in place";

    @InjectSpy
    SnsService snsService;

    @InjectSpy
    AwsConfigService configService;

    @InjectSpy
    EventBridgeService eventBridgeService;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-owed");

    /** A topic keeps what its template gave it, such as its subscriptions, so it is deleted and not taken back. */
    @Test
    void aTopicTheRollbackLeftBehindIsRefusedUntilItIsDeleted() {
        SnsClient sns = stack.client(SnsClient.builder());
        String second = arn("second");
        leaveSecondTopicBehind();

        stack.update(topic("second", "\"DisplayName\": \"three\"", ""), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("two", sns.getTopicAttributes(r -> r.topicArn(second)).attributes().get("DisplayName"));
        stack.update(topic("third", "\"DisplayName\": \"three\"", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(arn("third")), topics(sns));
        stack.update(topic("second", "\"DisplayName\": \"four\"", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(second), topics(sns));
        assertEquals("four", sns.getTopicAttributes(r -> r.topicArn(second)).attributes().get("DisplayName"));
    }

    // Catches: a tag of the failed template left on the rule the next update takes back.
    @Test
    void aRuleTheRollbackLeftBehindIsTakenBackWithTheTagsOfTheNewTemplateAlone() {
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        String second = stack.name() + "-second";
        stack.create(rule("first", "team", ""));
        doThrow(NOT_DELETED).when(eventBridgeService).deleteRule(eq(second), any(), anyString());
        leaveBehind(rule("second", "failed", CfnStackWaits.failingResourceAfter("Named")));
        doCallRealMethod().when(eventBridgeService).deleteRule(eq(second), any(), anyString());
        String arn = events.describeRule(r -> r.name(second)).arn();
        assertEquals(List.of("failed"), tagKeys(events, arn));

        stack.update(rule("second", "team", ""), "UPDATE_COMPLETE");

        assertEquals(List.of("team"), tagKeys(events, arn));
        assertEquals(List.of(second), eventRuleNames(events));
    }

    // Catches: a continued rollback that takes the targets off a rule somebody made by hand, or fails when the one it
    // was to delete is gone.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aContinuedRollbackLeavesAnEventRuleMadeAgainByHand(boolean madeAgain) {
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String first = stack.name() + "-first";
        String second = stack.name() + "-second";
        stack.create(rule("first", "team", ""));
        doThrow(NOT_DELETED).when(eventBridgeService).deleteRule(eq(second), any(), anyString());
        stack.update(rule("second", "failed", CfnStackWaits.failingResourceAfter("Named")), "UPDATE_ROLLBACK_FAILED");
        doCallRealMethod().when(eventBridgeService).deleteRule(eq(second), any(), anyString());
        events.deleteRule(r -> r.name(second));
        if (madeAgain) {
            events.putRule(r -> r.name(second).scheduleExpression("rate(2 days)").state("DISABLED"));
            events.putTargets(r -> r.rule(second).targets(target -> target.id("by-hand")
                    .arn("arn:aws:sqs:us-east-1:000000000000:by-hand")));
        }
        try {
            cloudFormation.continueUpdateRollback(r -> r.stackName(stack.name()));

            CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(madeAgain ? List.of(first, second) : List.of(first), eventRuleNames(events));
            if (madeAgain) {
                assertEquals("rate(2 days)", events.describeRule(r -> r.name(second)).scheduleExpression());
                assertEquals(List.of("by-hand"), events.listTargetsByRule(r -> r.rule(second)).targets().stream()
                        .map(Target::id).toList());
                assertEquals("AWS::Events::Rule " + second + LEFT_IN_PLACE, skippedReason(second));
            }
        } finally {
            if (madeAgain) {
                events.removeTargets(r -> r.rule(second).ids("by-hand"));
                events.deleteRule(r -> r.name(second));
            }
        }
    }

    private List<String> eventRuleNames(EventBridgeClient events) {
        return events.listRules(r -> r.namePrefix(stack.name())).rules().stream().map(Rule::name).sorted().toList();
    }

    private static List<String> tagKeys(EventBridgeClient events, String arn) {
        return events.listTagsForResource(r -> r.resourceARN(arn)).tags().stream().map(Tag::key).toList();
    }

    private List<String> topics(SnsClient sns) {
        return sns.listTopics().topics().stream().map(Topic::topicArn).filter(arn -> arn.contains(stack.name()))
                .sorted().toList();
    }

    @Test
    void aConfigRuleTheRollbackLeftBehindIsTakenBack() {
        ConfigClient config = stack.client(ConfigClient.builder());
        String second = stack.name() + "-second";
        stack.create(configRule("first", "one", ""));
        doThrow(NOT_DELETED).when(configService).deleteConfigRule("us-east-1", second);
        leaveBehind(configRule("second", "two", CfnStackWaits.failingResourceAfter("Named")));

        // Taken back by an update that fails as well, it stays owed.
        stack.update(configRule("second", "three", CfnStackWaits.failingResourceAfter("Named")),
                "UPDATE_ROLLBACK_COMPLETE");
        doCallRealMethod().when(configService).deleteConfigRule("us-east-1", second);
        assertEquals(List.of(stack.name() + "-first", second), ruleNames(config));

        stack.update(configRule("second", "four", ""), "UPDATE_COMPLETE");

        assertEquals(List.of(second), ruleNames(config));
        assertEquals("four", description(config, second));
    }

    // Catches: a topic somebody made by hand, deleted by the stack that had left one of its name behind.
    @Test
    void aTopicMadeAgainByHandIsNotDeleted() {
        SnsClient sns = stack.client(SnsClient.builder());
        String second = arn("second");
        leaveSecondTopicBehind();
        sns.deleteTopic(r -> r.topicArn(second));
        sns.createTopic(r -> r.name(stack.name() + "-second").attributes(Map.of("DisplayName", "by hand")));
        try {
            stack.update(topic("third", "\"DisplayName\": \"three\"", ""), "UPDATE_COMPLETE");

            assertEquals(List.of(second, arn("third")), topics(sns));
            assertEquals("by hand", sns.getTopicAttributes(r -> r.topicArn(second)).attributes().get("DisplayName"));
            assertEquals("AWS::SNS::Topic " + second + LEFT_IN_PLACE, skippedReason(second));
        } finally {
            sns.deleteTopic(r -> r.topicArn(second));
        }
    }

    // Catches: a rule somebody made by hand, taken over by the stack that had left one of its name behind.
    @Test
    void aConfigRuleMadeAgainByHandIsNotTakenBack() {
        ConfigClient config = stack.client(ConfigClient.builder());
        String second = stack.name() + "-second";
        stack.create(configRule("first", "one", ""));
        doThrow(NOT_DELETED).when(configService).deleteConfigRule("us-east-1", second);
        leaveBehind(configRule("second", "two", CfnStackWaits.failingResourceAfter("Named")));
        makeAgainByHand(config, second);
        try {
            stack.update(configRule("second", "three", ""), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("by hand", description(config, second));
            stack.update(configRule("third", "three", ""), "UPDATE_COMPLETE");
            assertEquals(List.of(second, stack.name() + "-third"), ruleNames(config));
            assertEquals("by hand", description(config, second));
        } finally {
            config.deleteConfigRule(r -> r.configRuleName(second));
        }
    }

    @Test
    void aContinuedRollbackLeavesAConfigRuleMadeAgainByHand() {
        ConfigClient config = stack.client(ConfigClient.builder());
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String second = stack.name() + "-second";
        stack.create(configRule("first", "one", ""));
        doThrow(NOT_DELETED).when(configService).deleteConfigRule("us-east-1", second);
        stack.update(configRule("second", "two", CfnStackWaits.failingResourceAfter("Named")),
                "UPDATE_ROLLBACK_FAILED");
        makeAgainByHand(config, second);
        try {
            cloudFormation.continueUpdateRollback(r -> r.stackName(stack.name()));

            CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(stack.name() + "-first", second), ruleNames(config));
            assertEquals("by hand", description(config, second));
            assertEquals("AWS::Config::ConfigRule " + second + LEFT_IN_PLACE, skippedReason(second));
        } finally {
            config.deleteConfigRule(r -> r.configRuleName(second));
        }
    }

    private void makeAgainByHand(ConfigClient config, String ruleName) {
        doCallRealMethod().when(configService).deleteConfigRule("us-east-1", ruleName);
        config.deleteConfigRule(r -> r.configRuleName(ruleName));
        config.putConfigRule(r -> r.configRule(rule -> rule.configRuleName(ruleName).description("by hand")
                .source(source -> source.owner("AWS").sourceIdentifier("S3_BUCKET_VERSIONING_ENABLED"))));
    }

    private static String description(ConfigClient config, String ruleName) {
        return config.describeConfigRules(r -> r.configRuleNames(ruleName)).configRules().getFirst().description();
    }

    private void leaveSecondTopicBehind() {
        String second = arn("second");
        stack.create(topic("first", "\"DisplayName\": \"one\"", ""));
        doThrow(NOT_DELETED).when(snsService).deleteTopic(second, "us-east-1");
        leaveBehind(topic("second", "\"DisplayName\": \"two\"", CfnStackWaits.failingResourceAfter("Named")));
        doCallRealMethod().when(snsService).deleteTopic(second, "us-east-1");
    }

    private String skippedReason(String physicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackEvents(r -> r.stackName(stack.name()))
                .stackEvents().stream()
                .filter(event -> physicalId.equals(event.physicalResourceId())
                        && "DELETE_SKIPPED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse("no DELETE_SKIPPED event");
    }

    private List<String> ruleNames(ConfigClient config) {
        return config.describeConfigRules().configRules().stream().map(ConfigRule::configRuleName)
                .filter(name -> name.startsWith(stack.name())).sorted().toList();
    }

    private void leaveBehind(String template) {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        stack.update(template, "UPDATE_ROLLBACK_FAILED");
        cloudFormation.continueUpdateRollback(r -> r.stackName(stack.name()).resourcesToSkip("Named"));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    private String arn(String name) {
        return "arn:aws:sns:us-east-1:000000000000:" + stack.name() + "-" + name;
    }

    private String topic(String name, String properties, String later) {
        return template("AWS::SNS::Topic", "TopicName", name, properties, later);
    }

    private String rule(String name, String tag, String later) {
        return template("AWS::Events::Rule", "Name", name, "\"ScheduleExpression\": \"rate(1 day)\", "
                + "\"State\": \"DISABLED\", \"Tags\": [{\"Key\": \"" + tag + "\", \"Value\": \"x\"}]", later);
    }

    private String configRule(String name, String description, String later) {
        return template("AWS::Config::ConfigRule", "ConfigRuleName", name, "\"Description\": \"" + description
                + "\", \"Source\": {\"Owner\": \"AWS\", \"SourceIdentifier\": \"S3_BUCKET_VERSIONING_ENABLED\"}",
                later);
    }

    private String template(String type, String nameProperty, String name, String properties, String later) {
        return """
                {"Resources": {"Named": {"Type": "%s", "Properties": {"%s": "%s-%s", %s}}%s}}
                """.formatted(type, nameProperty, stack.name(), name, properties, later);
    }
}
