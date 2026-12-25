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
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.ConfigRule;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.Rule;
import software.amazon.awssdk.services.eventbridge.model.Tag;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Topic;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * An update made a replacement, its rollback could not delete it, and {@code ResourcesToSkip} left it behind. The
 * resource still owes it a delete, so for some types its name is not taken by somebody else when a later update asks
 * for it again.
 */
@QuarkusTest
class CloudFormationOwedReplacementIntegrationTest {

    private static final AwsException NOT_DELETED = new AwsException("InternalError", "not deleted", 500);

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
        stack.create(topic("first", "\"DisplayName\": \"one\"", ""));
        doThrow(NOT_DELETED).when(snsService).deleteTopic(second, "us-east-1");
        leaveBehind(topic("second", "\"DisplayName\": \"two\"", CfnStackWaits.failingResourceAfter("Named")));
        doCallRealMethod().when(snsService).deleteTopic(second, "us-east-1");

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
        assertEquals(List.of(second), events.listRules(r -> r.namePrefix(stack.name())).rules().stream()
                .map(Rule::name).toList());
    }

    private static List<String> tagKeys(EventBridgeClient events, String arn) {
        return events.listTagsForResource(r -> r.resourceARN(arn)).tags().stream().map(Tag::key).toList();
    }

    private List<String> topics(SnsClient sns) {
        return sns.listTopics().topics().stream().map(Topic::topicArn).filter(arn -> arn.contains(stack.name()))
                .toList();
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
        assertEquals("four", config.describeConfigRules(r -> r.configRuleNames(second)).configRules().getFirst()
                .description());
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
