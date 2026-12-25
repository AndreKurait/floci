package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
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
import software.amazon.awssdk.services.ram.RamClient;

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
class Ec2RamSharedInterfaceIntegrationTest {

    /** Its own management account, so no other class meets this organization. */
    private static final String OWNER = "535353535353";
    private static final String OUTSIDER = "545454545454";
    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String member;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ownerEc2;
    private Ec2Client memberEc2;
    private Ec2Client outsiderEc2;
    private RamClient ownerRam;
    private EcsClient memberEcs;

    /** An organization of its own, and the clients that outlive the test body; the organization is deleted last. */
    @BeforeEach
    void anOrganizationWithAMember() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        organizations.request(OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        member = organizations.createAccount(OWNER, "member@example.com", "member");
        try (RamClient management = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1)) {
            management.enableSharingWithAwsOrganization();
        }
        ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
        memberEc2 = AwsTestClients.create(Ec2Client.builder(), member, Region.US_EAST_1);
        outsiderEc2 = AwsTestClients.create(Ec2Client.builder(), OUTSIDER, Region.US_EAST_1);
        ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
        memberEcs = AwsTestClients.create(EcsClient.builder(), member, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            memberEc2.close();
            outsiderEc2.close();
            ownerRam.close();
            memberEcs.close();
        });
    }

    @Test
    void aMemberMakesAnInterfaceInASharedSubnetAndTheOwnerCannotDeleteItWhileItExists() {
        Network network = network("10.98");
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");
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
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteSubnet(request -> request
                .subnetId(network.shared())));
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteVpc(request -> request
                .vpcId(network.vpc())));
    }

    @Test
    void anAddressAnotherAccountsInterfaceHoldsIsNotGivenOutAgain() {
        Network network = network("10.99");
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");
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
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");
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
        share(network.sharedArn());
        String owners = ownerEc2.createSecurityGroup(request -> request.groupName("owners-" + UUID.randomUUID())
                .description("owner").vpcId(network.vpc())).groupId();
        cleanup.register(() -> ownerEc2.deleteSecurityGroup(request -> request.groupId(owners)));
        String group = memberGroup(network.vpc(), "mine");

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
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> outsiderEc2.createNetworkInterface(request -> request
                .subnetId(network.shared())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.createNetworkInterface(request -> request
                .subnetId(network.kept()).groups(group)));
    }

    @Test
    void aMembersInterfaceKeepsWorkingAfterTheShareOfItsSubnetEnded() {
        Network network = network("10.103");
        String share = share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");
        NetworkInterface mine = anInterface(network.shared(), group);
        ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));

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
        Network network = network("10.104");
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "task");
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
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteSubnet(request -> request
                .subnetId(network.shared())));
    }

    private NetworkInterface anInterface(String subnet, String group) {
        NetworkInterface made = memberEc2.createNetworkInterface(request -> request.subnetId(subnet).groups(group))
                .networkInterface();
        cleanup.register(() -> memberEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(made.networkInterfaceId())));
        return made;
    }

    private String memberGroup(String vpc, String name) {
        String group = memberEc2.createSecurityGroup(request -> request.groupName(name + "-" + UUID.randomUUID())
                .description("member").vpcId(vpc)).groupId();
        cleanup.register(() -> memberEc2.deleteSecurityGroup(request -> request.groupId(group)));
        return group;
    }

    /** A VPC of the owner's with a subnet it shares, and one it keeps; all of it deleted after the test. */
    private Network network(String prefix) {
        String vpc = ownerEc2.createVpc(request -> request.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
        cleanup.register(() -> ownerEc2.deleteVpc(request -> request.vpcId(vpc)));
        String shared = subnet(vpc, prefix + ".1.0/24");
        String kept = subnet(vpc, prefix + ".2.0/24");
        return new Network(vpc, shared, kept, "arn:aws:ec2:us-east-1:" + OWNER + ":subnet/" + shared);
    }

    private String subnet(String vpc, String cidr) {
        String subnet = ownerEc2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)
                .availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.register(() -> ownerEc2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    private String share(String arn) {
        String share = ownerRam.createResourceShare(request -> request.name("subnet-" + UUID.randomUUID())
                .principals(member).resourceArns(arn).allowExternalPrincipals(false))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        return share;
    }

    private record Network(String vpc, String shared, String kept, String sharedArn) {
    }
}
