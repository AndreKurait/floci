package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Change;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDrift;
import software.amazon.awssdk.services.cloudformation.model.Tag;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.KeyPairInfo;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ResourceTypeForTagging;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The tags of a stack are on its resources and follow the stack's. CloudFormationTagUpdateTest has every type;
 * this test has what does not depend on it.
 */
@QuarkusTest
class CloudFormationStackLevelTagsTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-stack-tags");

    @Inject
    CloudFormationService service;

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

    /** "aws:cloudformation:logical-id", "stack-id" and "stack-name", on the types whose schema does not say otherwise. */
    @Test
    void theResourcesHaveTheTagsCloudFormationGivesOfItsOwn() {
        String resources = """
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s"}},
                "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}}""";
        stack.create(template(resources), Map.of());
        Map<String, String> expected = Map.of("aws:cloudformation:stack-name", stack.name(),
                "aws:cloudformation:logical-id", "Topic", "aws:cloudformation:stack-id", cloudFormation()
                        .describeStacks(request -> request.stackName(stack.name())).stacks().getFirst().stackId());

        assertEquals(expected, allTopicTags());
        assertEquals(Map.of(), stack.client(SqsClient.builder()).listQueueTags(request -> request
                .queueUrl(physicalId("Queue"))).tags());

        stack.update(template(resources + CfnStackWaits.failingResourceAfter("Topic")), Map.of("team", "a"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(expected, allTopicTags());
        stack.update(template(resources), Map.of("team", "b"), "UPDATE_COMPLETE");
        stack.update(template(resources), Map.of(), "UPDATE_COMPLETE");
        assertEquals(expected, allTopicTags());
    }

    /** "Tags with this prefix don't count toward the number of tags per resource." */
    @Test
    void theTagsOfItsOwnTakeNoneOfTheFiftyAResourceCanHave() {
        String group = """
                "Group": {"Type": "AWS::ResourceGroups::Group", "Properties": {"Name": "%%s", "Tags": [%s],
                  "ResourceQuery": {"Type": "TAG_FILTERS_1_0", "Query": {"TagFilters": [{"Key": "team"}]}}}}""";

        stack.create(template(group.formatted(tags(50))), Map.of());
        stack.update(template(group.formatted(tags(51))), "UPDATE_ROLLBACK_COMPLETE");
    }

    private static String tags(int count) {
        return IntStream.range(0, count).mapToObj("{\"Key\": \"k%1$d\", \"Value\": \"v\"}"::formatted)
                .collect(Collectors.joining(", "));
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

    @Test
    void aChangeSetNamesTheResourcesThatOtherTagsOfTheStackChange() {
        String template = template("""
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s", "DisplayName": "one"}},
                "Parameter": {"Type": "AWS::SSM::Parameter", "Properties": {"Name": "%s", "Type": "String",
                  "Value": "v"}},
                "Pair": {"Type": "AWS::EC2::KeyPair", "Properties": {"KeyName": "pair-of-the-stack"}},
                "Handle": {"Type": "AWS::CloudFormation::WaitConditionHandle"}""");
        stack.create(template, Map.of("team", "platform"));
        String own = "Tags null Never Static null null";

        assertEquals(Map.of("Topic", List.of("False", "[Tags]", own), "Parameter", List.of("False", "[Tags]", own)),
                changes("tags", template, Map.of("team", "network")));
        assertEquals(Map.of("Topic", List.of("False", "[Properties, Tags]",
                        "Properties DisplayName Never Static DirectModification null", own),
                        "Parameter", List.of("False", "[Tags]", own)),
                changes("both", template.replace("\"one\"", "\"two\""), Map.of("team", "network")));
        assertEquals(Map.of("Topic", List.of("False", "[Properties]",
                        "Properties DisplayName Never Static DirectModification null")),
                changes("same", template.replace("\"one\"", "\"two\""), Map.of("team", "platform")));
        assertEquals(Map.of("team", "platform"), topicTags());

        cloudFormation().executeChangeSet(request -> request.stackName(stack.name()).changeSetName("tags"));

        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "network"), topicTags());
        assertEquals(Map.of("team", "network"), parameterTags());
    }

    /** The tags of the stack are not the template's, and a resource that has them has not drifted from it. */
    @Test
    void neitherTheTemplateNorTheDriftOfAResourceShowsTheTagsOfTheStack() {
        String template = template("\"Topic\": {\"Type\": \"AWS::SNS::Topic\", \"Properties\": {\"TopicName\": \"%s\"}}");
        stack.create(template, Map.of("team", "platform"));
        assertEquals(Map.of("team", "platform"), topicTags());

        assertEquals(template, cloudFormation().getTemplate(request -> request.stackName(stack.name()))
                .templateBody());
        StackResourceDrift drift = cloudFormation().detectStackResourceDrift(request -> request
                .stackName(stack.name()).logicalResourceId("Topic")).stackResourceDrift();
        assertEquals("IN_SYNC", drift.stackResourceDriftStatusAsString());
        assertEquals("{\"TopicName\":\"" + stack.name() + "\"}", drift.expectedProperties());
    }

    /** The resources of a stack kept from before stacks gave their tags have none, which is no change of the stack's. */
    @Test
    void aChangeSetWithTheSameTagsNamesNoOtherResourceOfAnOlderStack() {
        String template = template("""
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s", "DisplayName": "one"}},
                "Parameter": {"Type": "AWS::SSM::Parameter", "Properties": {"Name": "%s", "Type": "String",
                  "Value": "v"}}""");
        stack.create(template, Map.of("team", "platform"));
        service.describeStacks(stack.name(), "us-east-1", "000000000000").getFirst().getResources().values()
                .forEach(resource -> assertNotNull(resource.getAttributes().remove(CfnStackTags.GIVEN_ATTR)));

        assertEquals(Map.of(), changes("none", template, Map.of("team", "platform")));
        assertEquals(Map.of("Topic", List.of("False", "[Properties]",
                        "Properties DisplayName Never Static DirectModification null")),
                changes("one", template.replace("\"one\"", "\"two\""), Map.of("team", "platform")));
    }

    /** By logical ID: the replacement, the scope and each detail of a change. */
    private Map<String, List<String>> changes(String name, String template, Map<String, String> tags) {
        cloudFormation().createChangeSet(request -> request.stackName(stack.name()).changeSetName(name)
                .templateBody(template).tags(tags.entrySet().stream().map(tag -> Tag.builder().key(tag.getKey())
                        .value(tag.getValue()).build()).toList()));
        Map<String, List<String>> changes = new TreeMap<>();
        cloudFormation().describeChangeSet(request -> request.stackName(stack.name()).changeSetName(name)).changes()
                .stream().map(Change::resourceChange).forEach(change -> changes.put(change.logicalResourceId(),
                        Stream.concat(Stream.of(change.replacementAsString(), change.scopeAsStrings().toString()),
                                change.details().stream().map(detail -> String.join(" ", Arrays.asList(
                                        detail.target().attributeAsString(), detail.target().name(),
                                        detail.target().requiresRecreationAsString(), detail.evaluationAsString(),
                                        detail.changeSourceAsString(), detail.causingEntity())))).toList()));
        return changes;
    }

    /** A key pair is given tags when it is made and never after, and those of the stack are no reason to make another. */
    @Test
    void aResourceThatCannotBeTaggedLaterGetsTheNewTagsWhenItIsReplaced() {
        String template = template("""
                "Pair": {"Type": "AWS::EC2::KeyPair", "Properties": {"KeyName": "%s"}}""");
        stack.create(template, Map.of("team", "platform"));
        String pair = physicalId("Pair");
        assertEquals("platform", pair(stack.name()).get("team"));

        String topicToo = template.replace("\"Resources\": {", """
                "Resources": {"Topic": {"Type": "AWS::SNS::Topic"},""");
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
        return own(allTopicTags());
    }

    private Map<String, String> allTopicTags() {
        return stack.client(SnsClient.builder()).listTagsForResource(request -> request
                .resourceArn(physicalId("Topic"))).tags().stream().collect(Collectors.toMap(tag -> tag.key(),
                tag -> tag.value()));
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
