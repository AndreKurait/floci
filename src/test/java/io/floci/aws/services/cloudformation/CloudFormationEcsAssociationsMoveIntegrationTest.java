package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ecs.EcsClient;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that points an {@code AWS::ECS::ClusterCapacityProviderAssociations} at another cluster creates
 * the associations on the new cluster and leaves the old cluster's to the update's cleanup: cleared once the
 * update commits, kept under {@code UpdateReplacePolicy: Retain}, and left standing when a later resource
 * fails the update and it rolls back (the new cluster's are cleared instead).
 */
@QuarkusTest
class CloudFormationEcsAssociationsMoveIntegrationTest {

    private static final List<String> BOTH = List.of("FARGATE", "FARGATE_SPOT");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ecs-assoc-move");

    // Catches: the old cluster keeping its capacity providers and default strategy after the stack moved
    // them to another cluster, so tasks it starts keep running on capacity the stack no longer manages.
    @Test
    void movingTheAssociationsClearsTheOldClusterOnceTheUpdateCommits() {
        Stack created = stack.create(template("ClusterA", "", ""));
        String clusterA = output(created, "ClusterA");
        String clusterB = output(created, "ClusterB");
        assertEquals(BOTH, capacityProviders(clusterA));
        assertEquals(List.of(), capacityProviders(clusterB));

        stack.update(template("ClusterB", "", ""), "UPDATE_COMPLETE");

        assertEquals(List.of(), capacityProviders(clusterA));
        assertEquals(List.of(), defaultStrategy(clusterA));
        assertEquals(BOTH, capacityProviders(clusterB));
        assertEquals(List.of("FARGATE"), defaultStrategy(clusterB));
    }

    // Catches: a rolled-back move ending UPDATE_ROLLBACK_FAILED, or leaving the new cluster associated
    // while the old one has lost its capacity providers.
    @Test
    void aRolledBackMoveClearsTheNewClusterAndKeepsTheOldOne() {
        Stack created = stack.create(template("ClusterA", "", ""));
        String clusterA = output(created, "ClusterA");
        String clusterB = output(created, "ClusterB");

        stack.update(template("ClusterB", "", CfnStackWaits.failingResourceAfter("Assoc")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(BOTH, capacityProviders(clusterA));
        assertEquals(List.of("FARGATE"), defaultStrategy(clusterA));
        assertEquals(List.of(), capacityProviders(clusterB));
        assertEquals(List.of(), defaultStrategy(clusterB));
    }

    // Catches: UpdateReplacePolicy: Retain being ignored for a moved association, which cleared the old
    // cluster anyway.
    @Test
    void movingTheAssociationsUnderRetainKeepsTheOldClustersAssociations() {
        String retain = "\"UpdateReplacePolicy\": \"Retain\",";
        Stack created = stack.create(template("ClusterA", retain, ""));
        String clusterA = output(created, "ClusterA");
        String clusterB = output(created, "ClusterB");

        stack.update(template("ClusterB", retain, ""), "UPDATE_COMPLETE");

        assertEquals(BOTH, capacityProviders(clusterA));
        assertEquals(BOTH, capacityProviders(clusterB));
    }

    private List<String> capacityProviders(String cluster) {
        return ecs().describeClusters(request -> request.clusters(cluster)).clusters().getFirst().capacityProviders();
    }

    private List<String> defaultStrategy(String cluster) {
        return ecs().describeClusters(request -> request.clusters(cluster)).clusters().getFirst()
                .defaultCapacityProviderStrategy().stream()
                .map(item -> item.capacityProvider())
                .toList();
    }

    private EcsClient ecs() {
        return stack.client(EcsClient.builder());
    }

    private static String template(String cluster, String policy, String failing) {
        return """
                {"Resources": {
                  "ClusterA": {"Type": "AWS::ECS::Cluster"},
                  "ClusterB": {"Type": "AWS::ECS::Cluster"},
                  "Assoc": {"Type": "AWS::ECS::ClusterCapacityProviderAssociations", %s
                    "Properties": {
                      "Cluster": {"Ref": "%s"},
                      "CapacityProviders": ["FARGATE", "FARGATE_SPOT"],
                      "DefaultCapacityProviderStrategy": [{"CapacityProvider": "FARGATE", "Weight": 1}]}}%s
                }, "Outputs": {
                  "ClusterA": {"Value": {"Ref": "ClusterA"}},
                  "ClusterB": {"Value": {"Ref": "ClusterB"}}
                }}
                """.formatted(policy, cluster, failing);
    }
}
