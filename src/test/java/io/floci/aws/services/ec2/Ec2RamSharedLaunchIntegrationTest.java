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
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ram.RamClient;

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
class Ec2RamSharedLaunchIntegrationTest {

    /** Its own management account, so no other class meets this organization. */
    private static final String OWNER = "656565656565";
    private static final String OUTSIDER = "585858585858";
    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String member;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ownerEc2;
    private Ec2Client memberEc2;
    private Ec2Client outsiderEc2;
    private RamClient ownerRam;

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
        cleanup.register(() -> {
            ownerEc2.close();
            memberEc2.close();
            outsiderEc2.close();
            ownerRam.close();
        });
    }

    @Test
    void aMemberRunsInstancesInASharedSubnetAndTheOwnerCannotDeleteItWhileTheyRun() {
        Network network = network("10.93");
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");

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
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteSubnet(request -> request
                .subnetId(network.shared())));
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteVpc(request -> request
                .vpcId(network.vpc())));
        assertAwsError("InvalidInstanceID.NotFound", 400, () -> ownerEc2.terminateInstances(request -> request
                .instanceIds(first.instanceId())));
    }

    @Test
    void aLaunchNeedsAGroupOfTheMembersOwnInTheSharedVpc() {
        Network network = network("10.94");
        share(network.sharedArn());
        String owners = ownerEc2.createSecurityGroup(request -> request.groupName("owners-" + UUID.randomUUID())
                .description("owner").vpcId(network.vpc())).groupId();
        cleanup.register(() -> ownerEc2.deleteSecurityGroup(request -> request.groupId(owners)));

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
        share(network.sharedArn());

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> outsiderEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .subnetId(network.shared())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> outsiderEc2.createSecurityGroup(request -> request
                .groupName("outsider-" + UUID.randomUUID()).description("outsider").vpcId(network.vpc())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t2.micro").minCount(1).maxCount(1)
                .subnetId(network.kept())));
    }

    /** A launch lists the primary interface, with an address of its own or a second interface: none is made. */
    @Test
    void aSharedSubnetHoldsTheOnePrimaryInterfaceOfALaunchAndNothingBesideIt() {
        Network network = network("10.96");
        share(network.sharedArn());
        String group = memberGroup(network.vpc(), "mine");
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

    private String memberGroup(String vpc, String name) {
        String group = memberEc2.createSecurityGroup(request -> request.groupName(name + "-" + UUID.randomUUID())
                .description("member").vpcId(vpc)).groupId();
        cleanup.register(() -> memberEc2.deleteSecurityGroup(request -> request.groupId(group)));
        return group;
    }

    private Instance launch(String subnet, String group) {
        Instance instance = memberEc2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t2.micro").minCount(1).maxCount(1).subnetId(subnet).securityGroupIds(group))
                .instances().getFirst();
        cleanup.register(() -> memberEc2.terminateInstances(request -> request.instanceIds(instance.instanceId())));
        return instance;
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

    private void share(String arn) {
        String share = ownerRam.createResourceShare(request -> request.name("subnet-" + UUID.randomUUID())
                .principals(member).resourceArns(arn).allowExternalPrincipals(false))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
    }

    private record Network(String vpc, String shared, String kept, String sharedArn) {
    }
}
