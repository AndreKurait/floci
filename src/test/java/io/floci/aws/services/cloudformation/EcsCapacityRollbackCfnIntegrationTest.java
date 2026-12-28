package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.CapacityProvider;
import software.amazon.awssdk.services.ecs.model.CapacityProviderStrategyItem;
import software.amazon.awssdk.services.ecs.model.Cluster;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::ECS::CapacityProvider} and of an
 * {@code AWS::ECS::ClusterCapacityProviderAssociations} leaves behind, read back through the AWS SDK: a
 * later resource fails the update after the provider took other scaling settings and a tag and the
 * cluster took another default strategy, and the rollback gives back what the previous template declared.
 */
@QuarkusTest
class EcsCapacityRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ecs-capacity-rollback");

    // Catches: a capacity provider whose update changed its managed scaling target, its termination
    // protection and a tag kept the new values after the rollback.
    @Test
    void aLaterFailureGivesTheCapacityProviderItsPreviousSettingsAndTags() {
        Stack created = stack.create(template("ENABLED", 80, "blue", "FARGATE", 1, ""));
        String name = output(created, "ProviderName");

        stack.update(template("DISABLED", 40, "green", "FARGATE", 1, CfnStackWaits.failingResourceAfter("Provider")),
                "UPDATE_ROLLBACK_COMPLETE");

        CapacityProvider restored = ecs().describeCapacityProviders(
                request -> request.capacityProviders(name).includeWithStrings("TAGS")).capacityProviders().getFirst();
        assertEquals("ENABLED", restored.autoScalingGroupProvider().managedTerminationProtectionAsString());
        assertEquals(80, restored.autoScalingGroupProvider().managedScaling().targetCapacity());
        assertEquals(List.of("blue"), restored.tags().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .map(tag -> tag.value()).toList());
    }

    // Catches: a cluster whose association update changed the default capacity provider strategy kept the
    // new strategy after the rollback, so tasks the cluster starts without a strategy ran on other capacity.
    @Test
    void aLaterFailureGivesTheClusterItsPreviousDefaultCapacityProviderStrategy() {
        Stack created = stack.create(template("ENABLED", 80, "blue", "FARGATE", 1, ""));
        String cluster = output(created, "ClusterName");

        stack.update(template("ENABLED", 80, "blue", "FARGATE_SPOT", 3, CfnStackWaits.failingResourceAfter("Assoc")),
                "UPDATE_ROLLBACK_COMPLETE");

        Cluster restored = ecs().describeClusters(request -> request.clusters(cluster)).clusters().getFirst();
        assertEquals(List.of("FARGATE", "FARGATE_SPOT"), restored.capacityProviders());
        List<CapacityProviderStrategyItem> strategy = restored.defaultCapacityProviderStrategy();
        assertEquals(1, strategy.size());
        assertEquals("FARGATE", strategy.getFirst().capacityProvider());
        assertEquals(1, strategy.getFirst().weight());
    }

    private EcsClient ecs() {
        return stack.client(EcsClient.builder());
    }

    private static String template(String protection, int target, String tag, String defaultProvider, int weight,
                                   String failing) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::ECS::Cluster"},
                  "Provider": {"Type": "AWS::ECS::CapacityProvider", "Properties": {
                    "AutoScalingGroupProvider": {
                      "AutoScalingGroupArn": "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x",
                      "ManagedTerminationProtection": "%s",
                      "ManagedScaling": {"Status": "ENABLED", "TargetCapacity": %d}},
                    "Tags": [{"Key": "env", "Value": "%s"}]}},
                  "Assoc": {"Type": "AWS::ECS::ClusterCapacityProviderAssociations", "Properties": {
                    "Cluster": {"Ref": "Cluster"},
                    "CapacityProviders": ["FARGATE", "FARGATE_SPOT"],
                    "DefaultCapacityProviderStrategy": [{"CapacityProvider": "%s", "Weight": %d}]}}%s
                }, "Outputs": {
                  "ClusterName": {"Value": {"Ref": "Cluster"}},
                  "ProviderName": {"Value": {"Ref": "Provider"}}
                }}
                """.formatted(protection, target, tag, defaultProvider, weight, failing);
    }
}
