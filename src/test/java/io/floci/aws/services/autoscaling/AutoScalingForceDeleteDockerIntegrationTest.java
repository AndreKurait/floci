package io.floci.aws.services.autoscaling;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.ResolvedAmiImage;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.Instance;
import software.amazon.awssdk.services.autoscaling.model.LifecycleState;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceStatus;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/**
 * With their settings, an updated group has its instances in service, and no instance of a force-deleted group uses a
 * network interface any more, once the request has its answer.
 */
@QuarkusTest
@TestProfile(AutoScalingForceDeleteDockerIntegrationTest.Profile.class)
class AutoScalingForceDeleteDockerIntegrationTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.autoscaling.force-delete-awaits-instances", "true",
                    "floci.services.autoscaling.update-awaits-instances", "true",
                    "floci.services.ec2.mock", "false",
                    "floci.services.ec2.privileged", "false",
                    "floci.services.ec2.volume-block-devices", "false",
                    "floci.services.ec2.vpc-networks.enabled", "false");
        }
    }

    @Inject
    DockerClient docker;

    @InjectMock
    AmiImageResolver images;

    @Test
    void noInstanceUsesAnInterfaceAnyMoreWithTheAnswer() {
        try {
            docker.pingCmd().exec();
        } catch (RuntimeException unavailable) {
            Assumptions.abort("Docker daemon is unavailable: " + unavailable.getMessage());
        }
        when(images.resolveImage("ami-force-delete")).thenReturn(
                ResolvedAmiImage.minimal(TestImages.DEBIAN));
        String name = "force-" + UUID.randomUUID();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1);
             AutoScalingClient groups = AwsTestClients.create(AutoScalingClient.builder(), "test", "test", Region.US_EAST_1)) {
            String vpc = ec2.describeVpcs().vpcs().getFirst().vpcId();
            String security = ec2.createSecurityGroup(b -> b.groupName(name).description(name).vpcId(vpc)).groupId();
            groups.createLaunchConfiguration(b -> b.launchConfigurationName(name).imageId("ami-force-delete")
                    .instanceType("t3.micro").securityGroups(security));
            groups.createAutoScalingGroup(b -> b.autoScalingGroupName(name).launchConfigurationName(name)
                    .minSize(2).maxSize(2).availabilityZones("us-east-1a"));
            List<String> ids = await().atMost(Duration.ofSeconds(60)).until(() -> groups.describeAutoScalingGroups(
                            b -> b.autoScalingGroupNames(name)).autoScalingGroups().getFirst().instances().stream()
                    .filter(member -> member.lifecycleState() == LifecycleState.IN_SERVICE)
                    .map(Instance::instanceId).toList(), found -> found.size() == 2);
            Filter ofTheGroup = Filter.builder().name("group-id").values(security).build();
            assertEquals(2, ec2.describeNetworkInterfaces(b -> b.filters(ofTheGroup)).networkInterfaces().size());

            groups.updateAutoScalingGroup(b -> b.autoScalingGroupName(name).minSize(1).maxSize(3).desiredCapacity(3));
            assertEquals(List.of(LifecycleState.IN_SERVICE, LifecycleState.IN_SERVICE, LifecycleState.IN_SERVICE),
                    groups.describeAutoScalingGroups(b -> b.autoScalingGroupNames(name)).autoScalingGroups().getFirst()
                            .instances().stream().map(Instance::lifecycleState).toList());

            groups.deleteAutoScalingGroup(b -> b.autoScalingGroupName(name).forceDelete(true));

            assertEquals(List.of(), ec2.describeNetworkInterfaces(b -> b.filters(ofTheGroup)).networkInterfaces()
                    .stream().filter(eni -> eni.status() == NetworkInterfaceStatus.IN_USE).toList());
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                assertEquals(List.of(), docker.listContainersCmd().withShowAll(true).exec().stream()
                        .flatMap(container -> List.of(container.getNames()).stream())
                        .filter(container -> ids.stream().anyMatch(container::contains)).toList());
                assertEquals(List.of(), ec2.describeNetworkInterfaces(b -> b.filters(ofTheGroup)).networkInterfaces());
                assertEquals(List.of("terminated", "terminated"), ec2.describeInstances(b -> b.instanceIds(ids))
                        .reservations().stream().flatMap(reservation -> reservation.instances().stream())
                        .map(instance -> instance.state().nameAsString()).toList());
            });
            ec2.deleteSecurityGroup(b -> b.groupId(security));
            DeletedGroups.onceGone(() -> groups.deleteLaunchConfiguration(b -> b.launchConfigurationName(name)));
        }
    }
}
