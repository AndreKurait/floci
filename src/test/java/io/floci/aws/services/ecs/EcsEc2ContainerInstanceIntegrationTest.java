package io.floci.aws.services.ecs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Attribute;
import software.amazon.awssdk.services.ecs.model.ContainerInstance;
import software.amazon.awssdk.services.ecs.model.Resource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RunInstances with user data for the ECS agent, and what ECS then says of the instance until it is terminated. */
@QuarkusTest
class EcsEc2ContainerInstanceIntegrationTest {

    private static final String ACCOUNT = "111122223333";

    @Test
    void anInstanceIsAContainerInstanceOfTheClusterItsUserDataNames() {
        String cluster = "joined-" + UUID.randomUUID();
        String userData = """
                #!/bin/bash
                cat <<'EOF' >> /etc/ecs/ecs.config
                ECS_CLUSTER=%s
                ECS_INSTANCE_ATTRIBUTES={"stack":"blue"}
                EOF
                """.formatted(cluster);
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.EU_WEST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.EU_WEST_1)) {
            ecs.createCluster(b -> b.clusterName(cluster));
            String id = ec2.runInstances(b -> b.imageId("ami-amazonlinux2023").instanceType("m5.large").minCount(1).maxCount(1)
                    .userData(Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8))))
                    .instances().getFirst().instanceId();

            List<String> hosts = ecs.listContainerInstances(b -> b.cluster(cluster)).containerInstanceArns();
            assertEquals(1, hosts.size());
            ContainerInstance host = host(ecs, cluster, hosts.getFirst());
            assertEquals(id, host.ec2InstanceId());
            assertTrue(host.agentConnected());
            Map<String, String> attributes = host.attributes().stream()
                    .collect(Collectors.toMap(Attribute::name, Attribute::value));
            assertEquals(List.of("blue", "m5.large", "ami-amazonlinux2023", "linux"), List.of(attributes.get("stack"),
                    attributes.get("ecs.instance-type"), attributes.get("ecs.ami-id"), attributes.get("ecs.os-type")));
            assertTrue(attributes.get("ecs.availability-zone").startsWith("eu-west-1"));
            assertFalse(attributes.containsKey("floci.iam-instance-profile"));
            Map<String, Integer> resources = host.registeredResources().stream().filter(resource -> resource.integerValue() != null)
                    .collect(Collectors.toMap(Resource::name, Resource::integerValue));
            assertEquals(List.of(2048, 8192), List.of(resources.get("CPU"), resources.get("MEMORY")));

            ec2.stopInstances(b -> b.instanceIds(id));
            assertFalse(host(ecs, cluster, hosts.getFirst()).agentConnected());
            ec2.startInstances(b -> b.instanceIds(id));
            assertTrue(host(ecs, cluster, hosts.getFirst()).agentConnected());

            ec2.terminateInstances(b -> b.instanceIds(id));
            assertEquals("INACTIVE", host(ecs, cluster, hosts.getFirst()).status());
            assertEquals(0, ecs.describeClusters(b -> b.clusters(cluster)).clusters().getFirst().registeredContainerInstancesCount());
        }
    }

    private static ContainerInstance host(EcsClient ecs, String cluster, String arn) {
        return ecs.describeContainerInstances(b -> b.cluster(cluster).containerInstances(arn)).containerInstances().getFirst();
    }
}
