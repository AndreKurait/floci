package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.ClusterStatus;
import software.amazon.awssdk.services.eks.model.NodegroupStatus;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A stack with a real k3s cluster and a node group whose instance type replaces the cluster's first node. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksStackDockerNightlyIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Cluster": {"Type": "AWS::EKS::Cluster", "Properties": {"Name": "%s",
                "RoleArn": "arn:aws:iam::000000000000:role/eks-cluster-role"}},
              "Nodes": {"Type": "AWS::EKS::Nodegroup", "Properties": {"ClusterName": {"Ref": "Cluster"},
                "NodegroupName": "nodes", "NodeRole": "arn:aws:iam::000000000000:role/eks-node-role",
                "Subnets": ["subnet-aaaa1111"], "InstanceTypes": ["t3.medium"]}}},
             "Outputs": {"Authority": {"Value": {"Fn::GetAtt": ["Cluster", "CertificateAuthorityData"]}}}}""";

    @Inject
    DockerClient dockerClient;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available");
    }

    // Catches: a stack complete while its cluster still starts, whose outputs give no certificate authority.
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void theStackIsCompleteOnceItsClusterAndNodeGroupAreActive() {
        String name = "eks-stack-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1);
             EksClient eks = AwsTestClients.create(EksClient.builder(), "test", Region.US_EAST_1)) {
            try {
                cloudFormation.createStack(request -> request.stackName(name).templateBody(TEMPLATE.formatted(name)));
                CfnStackWaits.awaitStatusWithin(name, "CREATE_COMPLETE", Duration.ofMinutes(8));

                assertEquals(ClusterStatus.ACTIVE, eks.describeCluster(request -> request.name(name)).cluster()
                        .status());
                assertEquals(NodegroupStatus.ACTIVE, eks.describeNodegroup(request -> request.clusterName(name)
                        .nodegroupName("nodes")).nodegroup().status());
                Stack stack = cloudFormation.describeStacks(request -> request.stackName(name)).stacks().getFirst();
                assertFalse(CfnStackWaits.output(stack, "Authority").isBlank());
            } finally {
                CfnStackWaits.deleteStack(name, null, Duration.ofMinutes(3));
            }
        }
    }
}
