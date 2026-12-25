package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceStatus;
import software.amazon.awssdk.services.ec2.model.ShutdownBehavior;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** What a group's instances get from the primary interface of its launch template. */
@QuarkusTest
class AutoScalingLaunchTemplateInterfaceIntegrationTest {
    private static final String ACCOUNT = "555566668174";
    private static final Region REGION = Region.US_WEST_2;
    private static final String GROUP = "template-interface";

    @Inject
    AutoScalingReconciler reconciler;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anInstanceGetsTheAddressesAndTheSettingsOfTheTemplatesInterface() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        AutoScalingClient groups = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION);
        cleanup.register(groups::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.175.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String block = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock().replace("/56", "/64");
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.175.0.0/24").ipv6CidrBlock(block))
                .subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        String back = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.175.1.0/24")
                .availabilityZoneId(ec2.describeSubnets(described -> described.subnetIds(subnet)).subnets().getFirst()
                        .availabilityZoneId())).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(back)));
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName(GROUP)
                .launchTemplateData(data -> data.imageId("ami-12345678").instanceType(InstanceType.T3_SMALL)
                        .instanceInitiatedShutdownBehavior(ShutdownBehavior.TERMINATE)
                        .networkInterfaces(specification -> specification.deviceIndex(0).ipv6AddressCount(1)
                                .secondaryPrivateIpAddressCount(2).deleteOnTermination(false),
                                second -> second.deviceIndex(1).subnetId(back)))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        groups.createAutoScalingGroup(request -> request.autoScalingGroupName(GROUP).minSize(1).maxSize(1)
                .vpcZoneIdentifier(subnet).launchTemplate(launch -> launch.launchTemplateId(template).version("1")));
        reconciler.reconcileAll();

        Instance launched = await().atMost(Duration.ofSeconds(30)).until(() -> ec2.describeInstances(request -> request
                .filters(filter -> filter.name("subnet-id").values(subnet))).reservations().stream()
                .flatMap(each -> each.instances().stream()).toList(), each -> each.size() == 1).getFirst();
        InstanceNetworkInterface held = launched.networkInterfaces().getFirst();
        assertEquals(1, held.ipv6Addresses().size());
        assertEquals(3, held.privateIpAddresses().size());
        assertFalse(held.attachment().deleteOnTermination());
        assertEquals(List.of(subnet, back), launched.networkInterfaces().stream()
                .map(InstanceNetworkInterface::subnetId).toList());
        assertEquals("terminate", ec2.describeInstanceAttribute(request -> request.instanceId(launched.instanceId())
                .attribute(InstanceAttributeName.INSTANCE_INITIATED_SHUTDOWN_BEHAVIOR))
                .instanceInitiatedShutdownBehavior().value());

        groups.deleteAutoScalingGroup(request -> request.autoScalingGroupName(GROUP).forceDelete(true));
        await().atMost(Duration.ofSeconds(30)).until(() -> ec2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(List.of(held.networkInterfaceId()))).networkInterfaces().getFirst().status()
                == NetworkInterfaceStatus.AVAILABLE);
        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(held.networkInterfaceId()));
    }
}
