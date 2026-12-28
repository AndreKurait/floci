package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.memorydb.MemoryDbClient;
import software.amazon.awssdk.services.memorydb.model.Tag;
import software.amazon.awssdk.services.redshift.RedshiftClient;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Anybody may tag what a stack made, and take that tag away again: the tags CloudFormation gave it are neither among
 * those of the request nor in its way.
 */
@QuarkusTest
class CloudFormationTaggedByOthersIntegrationTest {

    private static final String ARN = "arn:aws:%s:us-east-1:000000000000:%s";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("tagged-by-others");

    @Test
    void aResourceOfAStackTakesOtherTags() {
        stack.create("""
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic"},
                  "Application": {"Type": "AWS::AppConfig::Application", "Properties": {"Name": "%1$s"}},
                  "Policy": {"Type": "AWS::Batch::SchedulingPolicy", "Properties": {"Name": "%1$s"}},
                  "Parameters": {"Type": "AWS::MemoryDB::ParameterGroup", "Properties": {"ParameterGroupName": "%1$s",
                    "Family": "memorydb_valkey7"}},
                  "Subscription": {"Type": "AWS::Redshift::EventSubscription", "Properties": {
                    "SubscriptionName": "%1$s", "SnsTopicArn": {"Ref": "Topic"}}}}}""".formatted(stack.name()));
        Map<String, String> owner = Map.of("owner", "me");

        AppConfigClient appConfig = stack.client(AppConfigClient.builder());
        String application = ARN.formatted("appconfig", "application/" + physicalId("Application"));
        appConfig.tagResource(request -> request.resourceArn(application).tags(owner));
        assertEquals(tags("Application", owner), appConfig.listTagsForResource(
                request -> request.resourceArn(application)).tags());
        appConfig.untagResource(request -> request.resourceArn(application).tagKeys("owner"));
        assertEquals(tags("Application", Map.of()), appConfig.listTagsForResource(
                request -> request.resourceArn(application)).tags());

        BatchClient batch = stack.client(BatchClient.builder());
        String policy = physicalId("Policy");
        batch.tagResource(request -> request.resourceArn(policy).tags(owner));
        assertEquals(tags("Policy", owner), batch.listTagsForResource(request -> request.resourceArn(policy)).tags());
        batch.untagResource(request -> request.resourceArn(policy).tagKeys("owner"));
        assertEquals(tags("Policy", Map.of()),
                batch.listTagsForResource(request -> request.resourceArn(policy)).tags());

        MemoryDbClient memoryDb = stack.client(MemoryDbClient.builder());
        String group = ARN.formatted("memorydb", "parametergroup/" + stack.name());
        assertEquals(tags("Parameters", owner), tags(memoryDb.tagResource(request -> request.resourceArn(group)
                .tags(Tag.builder().key("owner").value("me").build())).tagList()));
        assertEquals(tags("Parameters", Map.of()), tags(memoryDb.untagResource(request -> request.resourceArn(group)
                .tagKeys("owner")).tagList()), "It answers with the tags that are left");
        assertEquals(tags("Parameters", Map.of()),
                tags(memoryDb.listTags(request -> request.resourceArn(group)).tagList()));

        RedshiftClient redshift = stack.client(RedshiftClient.builder());
        String subscription = ARN.formatted("redshift", "eventsubscription:" + stack.name());
        redshift.createTags(request -> request.resourceName(subscription).tags(tag -> tag.key("owner").value("me")));
        assertEquals(tags("Subscription", owner), subscriptionTags(redshift, subscription));
        redshift.deleteTags(request -> request.resourceName(subscription).tagKeys("owner"));
        assertEquals(tags("Subscription", Map.of()), subscriptionTags(redshift, subscription));
    }

    private static Map<String, String> tags(List<Tag> tags) {
        return tags.stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static Map<String, String> subscriptionTags(RedshiftClient redshift, String subscription) {
        return redshift.describeTags(request -> request.resourceName(subscription)).taggedResources().stream()
                .map(tagged -> tagged.tag()).collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value()));
    }

    /** {@code others} and what CloudFormation gives the resource. */
    private Map<String, String> tags(String logicalId, Map<String, String> others) {
        Map<String, String> tags = new TreeMap<>(others);
        tags.put("aws:cloudformation:stack-name", stack.name());
        tags.put("aws:cloudformation:logical-id", logicalId);
        tags.put("aws:cloudformation:stack-id", cloudFormation().describeStacks(request -> request
                .stackName(stack.name())).stacks().getFirst().stackId());
        return tags;
    }

    private String physicalId(String logicalId) {
        return cloudFormation().describeStackResource(request -> request.stackName(stack.name())
                .logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }
}
