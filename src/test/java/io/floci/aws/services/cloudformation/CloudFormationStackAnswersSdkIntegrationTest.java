package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackDriftStatus;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDriftStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSummary;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What DescribeStacks and the listings tell of nested stacks and of drift, read by the AWS SDK. */
@QuarkusTest
class CloudFormationStackAnswersSdkIntegrationTest {

    private static final String ACCOUNT = "444444444411";

    private final String name = "answers-" + UUID.randomUUID().toString().substring(0, 12);
    private CloudFormationClient cfn;
    private S3Client s3;
    private SnsClient sns;

    @BeforeEach
    void open() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        sns = AwsTestClients.create(SnsClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        CfnStackWaits.deleteStack(cfn, name);
        cfn.close();
        s3.close();
        sns.close();
    }

    @Test
    void aNestedStackNamesItsParentAndTheRoot() {
        s3.createBucket(request -> request.bucket(name));
        put("leaf.yaml", "{Description: Leaf, Resources: {Topic: {Type: AWS::SNS::Topic}}}");
        put("middle.yaml", nesting("leaf.yaml"));

        Stack root = CfnStackWaits.createStack(cfn, name, nesting("middle.yaml"), "CREATE_COMPLETE");
        Stack middle = nested(root);
        Stack leaf = nested(middle);

        assertNull(root.parentId());
        assertNull(root.rootId());
        assertEquals(root.stackId(), middle.parentId());
        assertEquals(root.stackId(), middle.rootId());
        assertEquals(middle.stackId(), leaf.parentId());
        assertEquals(root.stackId(), leaf.rootId());
        StackSummary listed = cfn.listStacksPaginator().stackSummaries().stream()
                .filter(summary -> leaf.stackId().equals(summary.stackId())).findFirst().orElseThrow();
        assertEquals(middle.stackId(), listed.parentId());
        assertEquals(root.stackId(), listed.rootId());
        assertEquals("Leaf", listed.templateDescription());
        assertNull(listed.lastUpdatedTime());

        s3.deleteObject(request -> request.bucket(name).key("leaf.yaml"));
        s3.deleteObject(request -> request.bucket(name).key("middle.yaml"));
        s3.deleteBucket(request -> request.bucket(name));
    }

    @Test
    void theDriftFoundIsToldOfTheStackAndItsResources() {
        Stack created = CfnStackWaits.createStack(cfn, name, """
                {Resources: {Steady: {Type: AWS::SNS::Topic, Properties: {TopicName: %1$s-s, DisplayName: same}},
                             Moved: {Type: AWS::SNS::Topic, Properties: {TopicName: %1$s-m, DisplayName: before}}}}
                """.formatted(name), "CREATE_COMPLETE");
        assertEquals(StackDriftStatus.NOT_CHECKED, created.driftInformation().stackDriftStatus());

        detect("Steady");
        Stack checked = described();
        assertEquals(StackDriftStatus.IN_SYNC, checked.driftInformation().stackDriftStatus());
        assertNotNull(checked.driftInformation().lastCheckTimestamp());
        assertEquals(StackResourceDriftStatus.IN_SYNC, resourceDrift("Steady"));
        assertEquals(StackResourceDriftStatus.NOT_CHECKED, resourceDrift("Moved"));

        String topic = cfn.describeStackResource(request -> request.stackName(name).logicalResourceId("Moved"))
                .stackResourceDetail().physicalResourceId();
        sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("DisplayName")
                .attributeValue("after"));
        detect("Moved");
        Stack drifted = described();
        assertEquals(StackDriftStatus.DRIFTED, drifted.driftInformation().stackDriftStatus());
        assertTrue(drifted.driftInformation().lastCheckTimestamp()
                .isAfter(checked.driftInformation().lastCheckTimestamp()));
        assertEquals(StackResourceDriftStatus.MODIFIED, resourceDrift("Moved"));
        assertEquals(StackResourceDriftStatus.MODIFIED, cfn.listStackResources(request -> request.stackName(name))
                .stackResourceSummaries().stream().filter(resource -> "Moved".equals(resource.logicalResourceId()))
                .findFirst().orElseThrow().driftInformation().stackResourceDriftStatus());
    }

    private void detect(String logicalId) {
        cfn.detectStackResourceDrift(request -> request.stackName(name).logicalResourceId(logicalId));
    }

    private StackResourceDriftStatus resourceDrift(String logicalId) {
        StackResourceDriftStatus single = cfn.describeStackResource(request -> request.stackName(name)
                .logicalResourceId(logicalId)).stackResourceDetail().driftInformation().stackResourceDriftStatus();
        assertEquals(single, cfn.describeStackResources(request -> request.stackName(name)
                .logicalResourceId(logicalId)).stackResources().getFirst().driftInformation()
                .stackResourceDriftStatus());
        return single;
    }

    private Stack described() {
        return cfn.describeStacks(request -> request.stackName(name)).stacks().getFirst();
    }

    private Stack nested(Stack parent) {
        String id = cfn.describeStackResource(request -> request.stackName(parent.stackId())
                .logicalResourceId("Nested")).stackResourceDetail().physicalResourceId();
        return cfn.describeStacks(request -> request.stackName(id)).stacks().getFirst();
    }

    private void put(String key, String template) {
        s3.putObject(request -> request.bucket(name).key(key), RequestBody.fromString(template));
    }

    private String nesting(String key) {
        return "{Resources: {Nested: {Type: AWS::CloudFormation::Stack, Properties: {TemplateURL: 'http://localhost/"
                + name + "/" + key + "'}}}}";
    }
}
