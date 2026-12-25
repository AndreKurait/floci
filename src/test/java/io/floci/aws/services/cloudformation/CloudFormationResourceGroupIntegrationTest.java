package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.resourcegroups.ResourceGroupsClient;
import software.amazon.awssdk.services.resourcegroups.model.Group;
import software.amazon.awssdk.services.resourcegroups.model.NotFoundException;
import software.amazon.awssdk.services.resourcegroups.model.ResourceIdentifier;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Resource groups that stacks make: of the stack's own resources, of tagged ones, and of capacity reservations. */
@QuarkusTest
class CloudFormationResourceGroupIntegrationTest {

    private static final String ACCOUNT = "639485271609";
    private static final String QUEUE = "AWS::SQS::Queue";
    private static final String TOPIC = "AWS::SNS::Topic";
    private static final String OWN = """
            {"Resources": {
              "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s"}},
              "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s"}},
              "Group": {"Type": "AWS::ResourceGroups::Group", "DependsOn": ["Queue", "Topic"], "Properties": {
                "Name": "%2$s", "Description": "%3$s", "Tags": [{"Key": "step", "Value": "%3$s"}]%4$s}}%5$s},
             "Outputs": {"Ref": {"Value": {"Ref": "Group"}}, "Arn": {"Value": {"Fn::GetAtt": ["Group", "Arn"]}}}}""";
    private static final String POOL = """
            {"Resources": {
              "One": {"Type": "AWS::EC2::CapacityReservation", "Properties": {"InstanceType": "t3.micro",
                "InstancePlatform": "Linux/UNIX", "AvailabilityZone": "us-east-1a", "InstanceCount": 1}},
              "Two": {"Type": "AWS::EC2::CapacityReservation", "Properties": {"InstanceType": "t3.micro",
                "InstancePlatform": "Linux/UNIX", "AvailabilityZone": "us-east-1a", "InstanceCount": 1}},
              "Group": {"Type": "AWS::ResourceGroups::Group", "Properties": {"Name": "%s", "Resources": [%s],
                "Configuration": [{"Type": "AWS::EC2::CapacityReservationPool"},
                  {"Type": "AWS::ResourceGroups::Generic", "Parameters": [{"Name": "allowed-resource-types",
                    "Values": ["AWS::EC2::CapacityReservation"]}]}]}}%s},
             "Outputs": {"One": {"Value": {"Fn::GetAtt": ["One", "CapacityReservationArn"]}},
              "Two": {"Value": {"Fn::GetAtt": ["Two", "CapacityReservationArn"]}}}}""";

    private final String stack = "group-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cfn;
    private ResourceGroupsClient groups;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        groups = AwsTestClients.create(ResourceGroupsClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        cfn.close();
        groups.close();
    }

    @Test
    void aGroupWithoutAQueryIsTheStacksOwnResources() {
        String queues = ", \"ResourceQuery\": {\"Query\": {\"ResourceTypeFilters\": [\"AWS::SQS::Queue\"]}}";
        try {
            Stack created = CfnStackWaits.createStack(cfn, stack, OWN.formatted(stack, stack, "one", "", ""),
                    "CREATE_COMPLETE");
            assertEquals(stack, output(created, "Ref"));
            assertGroup(output(created, "Arn"), "one", QUEUE, TOPIC, "AWS::ResourceGroups::Group");

            CfnStackWaits.updateStack(cfn, stack, OWN.formatted(stack, stack, "two", queues,
                    failingResourceAfter("Group")), "UPDATE_ROLLBACK_COMPLETE");
            assertGroup(output(created, "Arn"), "one", QUEUE, TOPIC, "AWS::ResourceGroups::Group");

            CfnStackWaits.updateStack(cfn, stack, OWN.formatted(stack, stack, "two", queues, ""), "UPDATE_COMPLETE");
            assertGroup(output(created, "Arn"), "two", QUEUE);
            assertEquals("arn:aws:sqs:us-east-1:" + ACCOUNT + ":" + stack, members(stack).getFirst().resourceArn());

            CfnStackWaits.createStack(cfn, stack + "-2", OWN.formatted(stack + "-2", stack, "other", "", ""),
                    "ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(cfn, stack + "-2");
            assertGroup(output(created, "Arn"), "two", QUEUE);

            Stack renamed = CfnStackWaits.updateStack(cfn, stack,
                    OWN.formatted(stack, stack + "-new", "two", queues, ""), "UPDATE_COMPLETE");
            assertEquals(stack + "-new", output(renamed, "Ref"));
            assertThrows(NotFoundException.class, () -> members(stack));
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
        assertThrows(NotFoundException.class, () -> members(stack + "-new"));
    }

    private void assertGroup(String arn, String step, String... types) {
        Group group = groups.getGroup(request -> request.group(stack)).group();
        assertEquals(arn, group.groupArn());
        assertEquals(step, group.description());
        assertEquals(Map.of("step", step), StackTags.others(groups.getTags(request -> request.arn(arn)).tags()));
        assertEquals(List.of(types), members(stack).stream().map(ResourceIdentifier::resourceType).toList());
    }

    private List<ResourceIdentifier> members(String group) {
        return groups.listGroupResources(request -> request.group(group)).resourceIdentifiers();
    }

    @Test
    void aPoolHasTheReservationsTheTemplateNames() {
        String one = "{\"Fn::GetAtt\": [\"One\", \"CapacityReservationArn\"]}";
        String two = "{\"Fn::GetAtt\": [\"Two\", \"CapacityReservationArn\"]}";
        try {
            Stack created = CfnStackWaits.createStack(cfn, stack, POOL.formatted(stack, one, ""), "CREATE_COMPLETE");
            assertEquals(List.of(output(created, "One")), arns());

            CfnStackWaits.updateStack(cfn, stack, POOL.formatted(stack, two, failingResourceAfter("Group")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(output(created, "One")), arns());

            CfnStackWaits.updateStack(cfn, stack, POOL.formatted(stack, two, ""), "UPDATE_COMPLETE");
            assertEquals(List.of(output(created, "Two")), arns());

            String missing = "\"" + output(created, "One").replaceAll("cr-.*", "cr-00000000000000009") + "\"";
            CfnStackWaits.updateStack(cfn, stack, POOL.formatted(stack, two + ", " + missing, ""),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(output(created, "Two")), arns());
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    private List<String> arns() {
        return members(stack).stream().map(ResourceIdentifier::resourceArn).toList();
    }
}
