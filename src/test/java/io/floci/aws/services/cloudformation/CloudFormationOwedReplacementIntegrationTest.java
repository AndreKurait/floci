package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.configservice.AwsConfigService;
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
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * An update made a replacement, its rollback could not delete it, and {@code ResourcesToSkip} left it behind. The
 * resource still owes it a delete, so its name is not taken by somebody else when a later update asks for it again.
 */
@QuarkusTest
class CloudFormationOwedReplacementIntegrationTest {

    private static final AwsException NOT_DELETED = new AwsException("InternalError", "not deleted", 500);

    @InjectSpy
    SnsService snsService;

    @InjectSpy
    AwsConfigService configService;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-owed");

    @Test
    void aTopicTheRollbackLeftBehindIsTakenBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        String second = arn("second");
        stack.create(topic("first", "\"DisplayName\": \"one\"", ""));
        doThrow(NOT_DELETED).when(snsService).deleteTopic(second, "us-east-1");
        leaveBehind(topic("second", "\"DisplayName\": \"two\", \"SignatureVersion\": \"2\"",
                CfnStackWaits.failingResourceAfter("Named")));
        doCallRealMethod().when(snsService).deleteTopic(second, "us-east-1");
        assertEquals("two", sns.getTopicAttributes(r -> r.topicArn(second)).attributes().get("DisplayName"));

        stack.update(topic("second", "\"Tags\": [{\"Key\": \"team\", \"Value\": \"three\"}]", ""), "UPDATE_COMPLETE");

        Map<String, String> attributes = sns.getTopicAttributes(r -> r.topicArn(second)).attributes();
        assertEquals("", attributes.getOrDefault("DisplayName", ""));
        assertFalse("2".equals(attributes.get("SignatureVersion")), "a setting of the failed template");
        assertEquals("three", sns.listTagsForResource(r -> r.resourceArn(second)).tags().getFirst().value());
        assertEquals(List.of(second), sns.listTopics().topics().stream().map(topic -> topic.topicArn())
                .filter(arn -> arn.contains(stack.name())).toList());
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
