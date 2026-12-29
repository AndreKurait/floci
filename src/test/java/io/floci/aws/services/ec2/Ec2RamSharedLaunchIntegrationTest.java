package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member of an organization that runs instances in a subnet another member shares with it through AWS RAM: it needs
 * a security group of its own in the shared VPC, the instances are its own alone, and the owner can delete neither
 * the subnet nor the VPC while they are there.
 */
@QuarkusTest
class Ec2RamSharedLaunchIntegrationTest extends RamSharedSubnetFixture {

    private static final String OUTSIDER = "585858585858";

    @Test
    void aMemberRunsInstancesInASharedSubnetAndTheOwnerCannotDeleteItWhileTheyRun() {
        Network network = network("10.93");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());

        Instance first = launch(network.shared(), group);
        Instance second = launch(network.shared(), group);

        assertEquals(network.shared(), first.subnetId());
        assertEquals(network.vpc(), first.vpcId());
        assertEquals("us-east-1a", first.placement().availabilityZone());
        assertTrue(first.privateIpAddress().startsWith("10.93.1."), first.privateIpAddress());
        assertTrue(second.privateIpAddress().startsWith("10.93.1."), second.privateIpAddress());
        assertEquals(List.of(group), first.securityGroups().stream().map(GroupIdentifier::groupId).toList());
        assertEquals(List.of(), ownerEc2.describeInstances().reservations().stream()
                .flatMap(reservation -> reservation.instances().stream()).map(Instance::instanceId)
                .filter(List.of(first.instanceId(), second.instanceId())::contains).toList());
        assertEquals(249, ownerEc2.describeSubnets(request -> request.subnetIds(network.shared())).subnets()
                .getFirst().availableIpAddressCount());
        assertKept(network.shared());
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteVpc(request -> request
                .vpcId(network.vpc())));
        assertAwsError("InvalidInstanceID.NotFound", 400, () -> ownerEc2.terminateInstances(request -> request
                .instanceIds(first.instanceId())));
    }

    @Test
    void aLaunchNeedsAGroupOfTheMembersOwnInTheSharedVpc() {
        Network network = network("10.94");
        share(member, false, network.sharedArn());
        String owners = group(ownerEc2, network.vpc());

        assertAwsError("InvalidGroup.NotFound", 400, () -> memberEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .subnetId(network.shared())));
        assertAwsError("InvalidGroup.NotFound", 400, () -> memberEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .subnetId(network.shared()).securityGroupIds(owners)));
        assertEquals(0, memberInstanceCount());
    }

    @Test
    void anAccountWithNoShareNeitherLaunchesNorMakesAGroupInTheSubnet() {
        Network network = network("10.95");
        share(member, false, network.sharedArn());
        Ec2Client outsiderEc2 = client(Ec2Client.builder(), OUTSIDER);

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> outsiderEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .subnetId(network.shared())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> outsiderEc2.createSecurityGroup(request -> request
                .groupName("outsider-" + UUID.randomUUID()).description("outsider").vpcId(network.vpc())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .subnetId(network.unshared())));
    }

    /** A launch lists the primary interface, with an address of its own or a second interface: none is made. */
    @Test
    void aSharedSubnetHoldsTheOnePrimaryInterfaceOfALaunchAndNothingBesideIt() {
        Network network = network("10.96");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());
        Consumer<InstanceNetworkInterfaceSpecification.Builder> primary = specification -> specification
                .deviceIndex(0).subnetId(network.shared()).groups(group);

        refusedInterfaces(primary, second -> second.deviceIndex(1).groups(group));
        refusedInterfaces(primary, second -> second.deviceIndex(1).subnetId(network.shared()).groups(group));
        refusedInterfaces(specification -> primary.accept(specification.secondaryPrivateIpAddressCount(1)));

        assertEquals(0, memberInstanceCount());
        assertEquals(251, freeAddressesOf(network.shared()));
        Instance launched = memberEc2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t2.micro").minCount(1).maxCount(1).networkInterfaces(primary)).instances().getFirst();
        cleanup.register(() -> memberEc2.terminateInstances(request -> request
                .instanceIds(launched.instanceId())));
        assertEquals(network.shared(), launched.subnetId());
        assertEquals(250, freeAddressesOf(network.shared()));
    }

    @SafeVarargs
    private void refusedInterfaces(Consumer<InstanceNetworkInterfaceSpecification.Builder>... interfaces) {
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .networkInterfaces(interfaces)));
    }

    private int freeAddressesOf(String subnet) {
        return ownerEc2.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .availableIpAddressCount();
    }

    private int memberInstanceCount() {
        return memberEc2.describeInstances().reservations().stream()
                .mapToInt(reservation -> reservation.instances().size()).sum();
    }

    private Instance launch(String subnet, String group) {
        Instance instance = memberEc2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t2.micro").minCount(1).maxCount(1).subnetId(subnet).securityGroupIds(group))
                .instances().getFirst();
        cleanup.register(() -> memberEc2.terminateInstances(request -> request.instanceIds(instance.instanceId())));
        return instance;
    }
}
