package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.KeyPairInfo;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ResourceTypeForTagging;

import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The tags of a stack are on its resources and follow the stack's. CloudFormationTagUpdateTest has every type;
 * this test has what does not depend on it.
 */
@QuarkusTest
class CloudFormationStackLevelTagsTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-stack-tags");

    @Test
    void theTagsOfTheStackJoinThoseOfEachResourceAlone() {
        String template = template("""
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s",
                  "Tags": [{"Key": "team", "Value": "topics"}, {"Key": "own", "Value": "1"}]}},
                "Parameter": {"Type": "AWS::SSM::Parameter", "Properties": {"Name": "%s", "Type": "String",
                  "Value": "v", "Tags": {"kind": "setting"}}}""");

        stack.create(template, Map.of("team", "platform", "cost", "7"));

        assertEquals(Map.of("team", "topics", "own", "1", "cost", "7"), topicTags(),
                "The template's tag is the one a resource gets where the stack has another with its key");
        assertEquals(Map.of("team", "platform", "kind", "setting", "cost", "7"), parameterTags());
    }

    @Test
    void anUpdateOfTheTagsAloneTagsTheResourcesInPlace() {
        String template = template("""
                "Topic": {"Type": "AWS::SNS::Topic"},
                "Parameter": {"Type": "AWS::SSM::Parameter", "Properties": {"Name": "%2$s", "Type": "String",
                  "Value": "v", "Tags": {"team": "settings"}}},
                "Handle": {"Type": "AWS::CloudFormation::WaitConditionHandle"}""");
        stack.create(template, Map.of("team", "platform", "cost", "7"));
        String topic = physicalId("Topic");

        stack.update(template, Map.of("team", "network", "zone", "a"), "UPDATE_COMPLETE");

        assertEquals(topic, physicalId("Topic"));
        assertEquals(Map.of("team", "network", "zone", "a"), topicTags());
        assertEquals(Map.of("team", "settings", "zone", "a"), parameterTags());
        assertEquals("CREATE_COMPLETE", status("Handle"), "A type without tags is not updated");

        stack.update(template, Map.of(), "UPDATE_COMPLETE");

        assertEquals(topic, physicalId("Topic"));
        assertEquals(Map.of(), topicTags());
        assertEquals(Map.of("team", "settings"), parameterTags());
    }

    @Test
    void anUpdateThatDropsATagOfTheTemplateBringsBackTheStacks() {
        String tagged = template("""
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s",
                  "Tags": [{"Key": "team", "Value": "topics"}]}}""");
        stack.create(tagged, Map.of("team", "platform"));
        assertEquals(Map.of("team", "topics"), topicTags());

        stack.update(template("""
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s"}}"""), "UPDATE_COMPLETE");

        assertEquals(Map.of("team", "platform"), topicTags());
    }

    @Test
    void aRollbackGivesTheResourcesTheTagsTheStackHadBefore() {
        String resources = """
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s"}},
                "Parameter": {"Type": "AWS::SSM::Parameter", "DependsOn": "Topic", "Properties": {"Name": "%s",
                  "Type": "String", "Value": "v"}}""";
        stack.create(template(resources), Map.of("team", "platform"));

        stack.update(template(resources + CfnStackWaits.failingResourceAfter("Parameter")),
                Map.of("team", "network", "zone", "a"), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("team", "platform"), topicTags());
        assertEquals(Map.of("team", "platform"), parameterTags());

        stack.update(template(resources), Map.of("team", "last"), "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "last"), topicTags());
    }

    /** A key pair is given tags when it is made and never after: the tags of the stack are no reason to make another. */
    @Test
    void aResourceThatCannotBeTaggedLaterGetsTheNewTagsWhenItIsReplaced() {
        String template = template("\"Pair\": {\"Type\": \"AWS::EC2::KeyPair\", \"Properties\": {\"KeyName\": \"%s\"}}");
        stack.create(template, Map.of("team", "platform"));
        String pair = physicalId("Pair");
        assertEquals("platform", pair(stack.name()).get("team"));

        String topicToo = template.replace("\"Resources\": {", "\"Resources\": {\"Topic\": {\"Type\": \"AWS::SNS::Topic\"},");
        stack.update(topicToo, Map.of("team", "network"), "UPDATE_COMPLETE");

        assertEquals(pair, physicalId("Pair"));
        assertEquals("platform", pair(stack.name()).get("team"));

        stack.update(topicToo.replace("\"KeyName\": \"", "\"KeyName\": \"new-"), "UPDATE_COMPLETE");

        assertNotEquals(pair, physicalId("Pair"));
        assertEquals("network", pair("new-" + stack.name()).get("team"));
    }

    private String template(String resources) {
        return "{\"Resources\": {" + resources.formatted(stack.name(), stack.name()) + "}}";
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private String physicalId(String logicalId) {
        return cloudFormation().describeStackResource(request -> request.stackName(stack.name())
                .logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }

    private String status(String logicalId) {
        return cloudFormation().describeStackResource(request -> request.stackName(stack.name())
                .logicalResourceId(logicalId)).stackResourceDetail().resourceStatusAsString();
    }

    private Map<String, String> topicTags() {
        return own(stack.client(SnsClient.builder()).listTagsForResource(request -> request
                .resourceArn(physicalId("Topic"))).tags().stream().collect(Collectors.toMap(tag -> tag.key(),
                tag -> tag.value())));
    }

    private Map<String, String> parameterTags() {
        return own(stack.client(SsmClient.builder()).listTagsForResource(request -> request
                .resourceType(ResourceTypeForTagging.PARAMETER).resourceId(stack.name())).tagList().stream()
                .collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value())));
    }

    private Map<String, String> pair(String name) {
        KeyPairInfo pair = stack.client(Ec2Client.builder()).describeKeyPairs(request -> request.keyNames(name))
                .keyPairs().getFirst();
        return own(pair.tags().stream().collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value())));
    }

    /** {@code tags} without those CloudFormation gives of its own. */
    private static Map<String, String> own(Map<String, String> tags) {
        return tags.entrySet().stream().filter(tag -> !tag.getKey().startsWith("aws:"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
