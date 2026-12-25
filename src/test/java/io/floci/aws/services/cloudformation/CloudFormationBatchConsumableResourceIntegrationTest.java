package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ConsumableResourceSummary;
import software.amazon.awssdk.services.batch.model.DescribeConsumableResourceResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::Batch::ConsumableResource}, whose quantity the jobs that need it lower. */
@QuarkusTest
class CloudFormationBatchConsumableResourceIntegrationTest {

    private static final String ACCOUNT = "555566668161";
    private static final String NAME = "cfn-consumable";
    private static final String ARN = "arn:aws:batch:us-east-1:" + ACCOUNT + ":consumable-resource/";

    @Test
    void anUpdateSetsTheQuantityOnlyWhereTheTemplateChangesIt() {
        try (CloudFormationClient stacks =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                BatchClient batch = AwsTestClients.create(BatchClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            Stack created = CfnStackWaits.createStack(stacks, NAME, template("tokens", 5, "a", ""),
                    "CREATE_COMPLETE");
            assertEquals(ARN + "tokens", output(created, "Ref"));
            assertEquals(ARN + "tokens", output(created, "Arn"));
            assertState(batch, "tokens", 5, "a");

            // Two are used up. New tags don't bring them back, nor does the rollback of a new quantity.
            use(batch, 2);
            assertState(batch, "tokens", 3, "a");
            CfnStackWaits.updateStack(stacks, NAME, template("tokens", 5, "b", ""), "UPDATE_COMPLETE");
            assertState(batch, "tokens", 3, "b");
            CfnStackWaits.updateStack(stacks, NAME, template("tokens", 9, "c",
                    CfnStackWaits.failingResourceAfter("Tokens")), "UPDATE_ROLLBACK_COMPLETE");
            assertState(batch, "tokens", 3, "b");
            CfnStackWaits.updateStack(stacks, NAME, template("tokens", 9, "b", ""), "UPDATE_COMPLETE");
            assertState(batch, "tokens", 9, "b");

            String second = NAME + "-second";
            CfnStackWaits.createStack(stacks, second, template("tokens", 1, "z", ""), "ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(second, auth(ACCOUNT, "cloudformation")),
                    containsString("already exists"));
            CfnStackWaits.deleteStack(stacks, second);
            assertState(batch, "tokens", 9, "b");

            Stack renamed = CfnStackWaits.updateStack(stacks, NAME, template("others", 1, "b", ""),
                    "UPDATE_COMPLETE");
            assertEquals(ARN + "others", output(renamed, "Ref"));
            assertEquals(List.of("others"), names(batch));

            CfnStackWaits.deleteStack(stacks, NAME);
            assertEquals(List.of(), names(batch));
        }
    }

    /** Another resource's properties take them, a number where they ask for one; a stack's output takes text alone. */
    @Test
    void itsQuantitiesAndTimeAreNumbers() {
        try (CloudFormationClient stacks =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                BatchClient batch = AwsTestClients.create(BatchClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String numbers = NAME + "-numbers";
            CfnStackWaits.createStack(stacks, numbers, template("read", 5, "a", """
                    , "Copy": {"Type": "AWS::Batch::ConsumableResource", "Properties": {
                        "ConsumableResourceName": "copy", "ResourceType": "REPLENISHABLE",
                        "TotalQuantity": {"Fn::GetAtt": ["Tokens", "AvailableQuantity"]},
                        "Tags": {"used": {"Fn::GetAtt": ["Tokens", "InUseQuantity"]},
                          "made": {"Fn::GetAtt": ["Tokens", "CreatedAt"]}}}}"""), "CREATE_COMPLETE");
            DescribeConsumableResourceResponse copy = describe(batch, "copy");
            assertEquals(5, copy.totalQuantity());
            assertEquals(Map.of("used", "0", "made", String.valueOf(describe(batch, "read").createdAt())),
                    StackTags.others(copy.tags()));
            CfnStackWaits.deleteStack(stacks, numbers);
        }
    }

    /** A job that needs {@code quantity} of the resource and ends at once. */
    private static void use(BatchClient batch, long quantity) {
        String environment = batch.createComputeEnvironment(request -> request.computeEnvironmentName("cfn-uses")
                .type("UNMANAGED")).computeEnvironmentArn();
        batch.createJobQueue(request -> request.jobQueueName("cfn-uses").priority(1)
                .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(environment)));
        batch.registerJobDefinition(request -> request.jobDefinitionName("cfn-uses").type("container")
                .containerProperties(container -> container.image("job:latest"))
                .consumableResourceProperties(properties -> properties.consumableResourceList(
                        need -> need.consumableResource("tokens").quantity(quantity))));
        batch.submitJob(request -> request.jobName("uses").jobQueue("cfn-uses").jobDefinition("cfn-uses"));
    }

    private static void assertState(BatchClient batch, String name, long total, String team) {
        DescribeConsumableResourceResponse resource = describe(batch, name);
        assertEquals(total, resource.totalQuantity());
        assertEquals(total, resource.availableQuantity());
        assertEquals("NON_REPLENISHABLE", resource.resourceType());
        assertEquals(Map.of("team", team, "kept", "1"), StackTags.others(resource.tags()));
    }

    private static DescribeConsumableResourceResponse describe(BatchClient batch, String name) {
        return batch.describeConsumableResource(request -> request.consumableResource(name));
    }

    private static List<String> names(BatchClient batch) {
        return batch.listConsumableResources(all -> { }).consumableResources().stream()
                .map(ConsumableResourceSummary::consumableResourceName).toList();
    }

    private static String template(String name, long total, String team, String more) {
        return """
                {"Resources": {
                  "Tokens": {"Type": "AWS::Batch::ConsumableResource", "Properties": {
                    "ConsumableResourceName": "%s", "ResourceType": "NON_REPLENISHABLE", "TotalQuantity": %d,
                    "Tags": {"team": "%s", "kept": "1"}}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Tokens"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Tokens", "ConsumableResourceArn"]}}}}"""
                .formatted(name, total, team, more);
    }
}
