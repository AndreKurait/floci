package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.Task;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member of an organization that makes network interfaces in a subnet another member shares with it through AWS RAM:
 * each is its own, with a security group of its own in the shared VPC, an address of the subnet that no other
 * account's interface holds, and the owner can delete neither the subnet nor the VPC while it exists.
 */
@QuarkusTest
class Ec2RamSharedInterfaceIntegrationTest extends RamSharedSubnetFixture {

    private static final String OUTSIDER = "545454545454";

    @Test
    void aMemberMakesAnInterfaceInASharedSubnetAndTheOwnerCannotDeleteItWhileItExists() {
        Network network = network("10.98");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());
        NetworkInterface owners = ownerEc2.createNetworkInterface(request -> request.subnetId(network.shared()))
                .networkInterface();
        cleanup.register(() -> ownerEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(owners.networkInterfaceId())));

        NetworkInterface mine = anInterface(network.shared(), group);

        assertEquals(member, mine.ownerId());
        assertEquals(network.shared(), mine.subnetId());
        assertEquals(network.vpc(), mine.vpcId());
        assertEquals(List.of(group), mine.groups().stream().map(GroupIdentifier::groupId).toList());
        assertTrue(mine.privateIpAddress().startsWith("10.98.1."), mine.privateIpAddress());
        assertNotEquals(owners.privateIpAddress(), mine.privateIpAddress());
        assertEquals(List.of(mine.networkInterfaceId()), memberEc2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(mine.networkInterfaceId())).networkInterfaces().stream()
                .map(NetworkInterface::networkInterfaceId).toList());
        assertKept(network.shared());
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteVpc(request -> request
                .vpcId(network.vpc())));
    }

    @Test
    void anAddressAnotherAccountsInterfaceHoldsIsNotGivenOutAgain() {
        Network network = network("10.99");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());
        NetworkInterface owners = ownerEc2.createNetworkInterface(request -> request.subnetId(network.shared()))
                .networkInterface();
        cleanup.register(() -> ownerEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(owners.networkInterfaceId())));

        assertAwsError("InvalidIPAddress.InUse", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.shared()).groups(group).privateIpAddress(owners.privateIpAddress())));
        NetworkInterface mine = anInterface(network.shared(), group);
        assertNotEquals(owners.privateIpAddress(), mine.privateIpAddress());
    }

    @Test
    void aMemberAddsAddressesToItsInterfaceAndLaunchesOnIt() {
        Network network = network("10.100");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());
        NetworkInterface mine = anInterface(network.shared(), group);

        List<String> added = memberEc2.assignPrivateIpAddresses(request -> request
                .networkInterfaceId(mine.networkInterfaceId()).secondaryPrivateIpAddressCount(1))
                .assignedPrivateIpAddresses().stream().map(address -> address.privateIpAddress()).toList();
        assertEquals(1, added.size());
        assertTrue(added.getFirst().startsWith("10.100.1."), added.getFirst());

        Instance launched = memberEc2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t2.micro").minCount(1).maxCount(1).networkInterfaces(specification -> specification
                        .deviceIndex(0).networkInterfaceId(mine.networkInterfaceId()))).instances().getFirst();
        cleanup.register(() -> memberEc2.terminateInstances(request -> request.instanceIds(launched.instanceId())));
        assertEquals(network.shared(), launched.subnetId());
        assertEquals(mine.privateIpAddress(), launched.privateIpAddress());
    }

    @Test
    void anInterfaceNeedsAGroupOfTheMembersOwnAndGetsNoIpv6Address() {
        Network network = network("10.101");
        share(member, false, network.sharedArn());
        String owners = group(ownerEc2, network.vpc());
        String group = group(memberEc2, network.vpc());

        assertAwsError("InvalidGroup.NotFound", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.shared())));
        assertAwsError("InvalidSecurityGroupID.NotFound", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.shared()).groups(owners)));
        assertAwsError("InvalidParameterValue", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.shared()).groups(group).ipv6AddressCount(1)));
        assertEquals(0, memberEc2.describeNetworkInterfaces().networkInterfaces().size());
    }

    @Test
    void anAccountWithNoShareMakesNoInterfaceInTheSubnet() {
        Network network = network("10.102");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());

        Ec2Client outsiderEc2 = client(Ec2Client.builder(), OUTSIDER);
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> outsiderEc2.createNetworkInterface(request -> request
                .subnetId(network.shared())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.unshared()).groups(group)));
    }

    @Test
    void aMembersInterfaceKeepsWorkingAfterTheShareOfItsSubnetEnded() {
        Network network = network("10.103");
        String share = share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());
        NetworkInterface mine = anInterface(network.shared(), group);
        unshare(share);

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.shared()).groups(group)));
        List<String> added = memberEc2.assignPrivateIpAddresses(request -> request
                .networkInterfaceId(mine.networkInterfaceId()).secondaryPrivateIpAddressCount(1))
                .assignedPrivateIpAddresses().stream().map(address -> address.privateIpAddress()).toList();
        assertEquals(1, added.size());
        assertTrue(added.getFirst().startsWith("10.103.1."), added.getFirst());
        memberEc2.unassignPrivateIpAddresses(request -> request.networkInterfaceId(mine.networkInterfaceId())
                .privateIpAddresses(added));
        memberEc2.deleteNetworkInterface(request -> request.networkInterfaceId(mine.networkInterfaceId()));
        assertEquals(0, memberEc2.describeNetworkInterfaces().networkInterfaces().size());
    }

    @Test
    void anEcsTaskOfAMemberGetsItsInterfaceInASharedSubnetWithGroupsOfTheMember() {
        EcsClient memberEcs = client(EcsClient.builder(), member);
        Network network = network("10.104");
        share(member, false, network.sharedArn());
        String group = group(memberEc2, network.vpc());
        String family = "shared-" + UUID.randomUUID();
        String cluster = memberEcs.createCluster(request -> request.clusterName(family)).cluster().clusterArn();
        cleanup.register(() -> memberEcs.deleteCluster(request -> request.cluster(cluster)));
        String definition = memberEcs.registerTaskDefinition(request -> request.family(family)
                .requiresCompatibilities(Compatibility.FARGATE).networkMode(NetworkMode.AWSVPC).cpu("256")
                .memory("512").containerDefinitions(ContainerDefinition.builder().name("app").image("nginx:latest")
                        .build()))
                .taskDefinition().taskDefinitionArn();
        cleanup.register(() -> memberEcs.deregisterTaskDefinition(request -> request.taskDefinition(definition)));

        assertAwsError("InvalidParameterException", 400, () -> memberEcs.runTask(request -> request.cluster(cluster)
                .taskDefinition(definition).launchType(LaunchType.FARGATE).networkConfiguration(configuration ->
                        configuration.awsvpcConfiguration(awsvpc -> awsvpc.subnets(network.shared())))));
        Task task = memberEcs.runTask(request -> request.cluster(cluster).taskDefinition(definition)
                .launchType(LaunchType.FARGATE).networkConfiguration(configuration -> configuration
                        .awsvpcConfiguration(awsvpc -> awsvpc.subnets(network.shared()).securityGroups(group))))
                .tasks().getFirst();
        cleanup.register(() -> memberEcs.stopTask(request -> request.cluster(cluster).task(task.taskArn())));

        String interfaceId = task.attachments().getFirst().details().stream()
                .filter(detail -> "networkInterfaceId".equals(detail.name())).findFirst().orElseThrow().value();
        NetworkInterface made = memberEc2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(interfaceId)).networkInterfaces().getFirst();
        assertEquals(member, made.ownerId());
        assertEquals(network.shared(), made.subnetId());
        assertEquals(List.of(group), made.groups().stream().map(GroupIdentifier::groupId).toList());
        assertTrue(made.privateIpAddress().startsWith("10.104.1."), made.privateIpAddress());
        assertKept(network.shared());
    }

    private NetworkInterface anInterface(String subnet, String group) {
        NetworkInterface made = memberEc2.createNetworkInterface(request -> request.subnetId(subnet).groups(group))
                .networkInterface();
        cleanup.register(() -> memberEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(made.networkInterfaceId())));
        return made;
    }
}
