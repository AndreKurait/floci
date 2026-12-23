package io.floci.aws.services.ecs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ContainerInstance;
import software.amazon.awssdk.services.iam.IamClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With IAM enforcement on, an EC2 instance joins the cluster its user data names if its role may register it there. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcsEc2ContainerInstanceRoleIntegrationTest {

    private static final String ACCOUNT = "444455556666";
    private static final String OTHER_ACCOUNT = "777788889999";
    private static final String EC2_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    private static final String JOIN = "{\"Effect\":\"%s\",\"Action\":\"ecs:RegisterContainerInstance\",\"Resource\":\"%s\"}";

    /** Three others stay out: one whose role is denied, one without a role and one that names another account's cluster. */
    @Test
    void anInstanceJoinsItsClusterOnceItsRoleAllowsIt() {
        String name = "hosts-" + UUID.randomUUID();
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1);
             EcsClient otherEcs = AwsTestClients.create(EcsClient.builder(), OTHER_ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL)) {
            String cluster = ecs.createCluster(b -> b.clusterName(name)).cluster().clusterArn();
            String otherCluster = otherEcs.createCluster(b -> b.clusterName(name)).cluster().clusterArn();
            profile(iam, name);
            profile(iam, name + "-denied");
            allow(iam, name + "-denied", JOIN.formatted("Allow", "*") + "," + JOIN.formatted("Deny", cluster));
            profile(iam, name + "-anywhere");
            allow(iam, name + "-anywhere", JOIN.formatted("Allow", "*"));
            List<String> launched = List.of(launch(ec2, name, name + "-denied"), launch(ec2, name, null),
                    launch(ec2, otherCluster, name + "-anywhere"), launch(ec2, name, name));
            assertEquals(List.of(), ecs.listContainerInstances(b -> b.cluster(name)).containerInstanceArns());

            allow(iam, name, JOIN.formatted("Allow", cluster));

            List<String> hosts = await().atMost(Duration.ofSeconds(30)).until(() -> ecs.listContainerInstances(b -> b.cluster(name))
                    .containerInstanceArns(), arns -> !arns.isEmpty());
            assertEquals(List.of(launched.getLast()), ecs.describeContainerInstances(b -> b.cluster(name).containerInstances(hosts))
                    .containerInstances().stream().map(ContainerInstance::ec2InstanceId).toList());
            assertEquals(List.of(), otherEcs.listContainerInstances(b -> b.cluster(name)).containerInstanceArns());
            ec2.terminateInstances(b -> b.instanceIds(launched));
        }
    }

    private static void profile(IamClient iam, String name) {
        iam.createRole(b -> b.roleName(name).assumeRolePolicyDocument(EC2_TRUST));
        iam.createInstanceProfile(b -> b.instanceProfileName(name));
        iam.addRoleToInstanceProfile(b -> b.instanceProfileName(name).roleName(name));
    }

    private static void allow(IamClient iam, String role, String statements) {
        iam.putRolePolicy(b -> b.roleName(role).policyName("join")
                .policyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}"));
    }

    /** An instance whose user data names the cluster, with the instance profile or with none. */
    private static String launch(Ec2Client ec2, String cluster, String profile) {
        String userData = "#!/bin/sh\necho ECS_CLUSTER=" + cluster + " >> /etc/ecs/ecs.config\n";
        return ec2.runInstances(b -> {
            b.imageId("ami-amazonlinux2023").instanceType("t3.micro").minCount(1).maxCount(1)
                    .userData(Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8)));
            if (profile != null) {
                b.iamInstanceProfile(p -> p.name(profile));
            }
        }).instances().getFirst().instanceId();
    }
}
