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
import software.amazon.awssdk.services.ec2.model.AttributeBooleanValue;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ram.RamClient;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Subnets, and the VPCs they are in, that an account shares with the members of its organization through AWS RAM: a
 * member describes them as the owner's, without the owner's tags, and changes none of them.
 */
@QuarkusTest
class Ec2RamSharedSubnetIntegrationTest {

    /** Its own management account, so no other class meets this organization. */
    private static final String OWNER = "646464646464";
    private static final String OUTSIDER = "575757575757";
    private static final String SECRET = "owners-secret";
    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String member;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ownerEc2;
    private Ec2Client memberEc2;
    private Ec2Client outsiderEc2;
    private RamClient ownerRam;
    private RamClient outsiderRam;

    /**
     * An organization of its own, and the clients that outlive the test body: what the test created is deleted
     * through them after it, and the organization last.
     */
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
        outsiderRam = AwsTestClients.create(RamClient.builder(), OUTSIDER, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            memberEc2.close();
            outsiderEc2.close();
            ownerRam.close();
            outsiderRam.close();
        });
    }

    @Test
    void aMemberSeesASharedSubnetAsItsOwnersAndChangesNothingOfIt() {
        Network network = network("10.90");
        assertTrue(memberEc2.describeSubnets().subnets().stream()
                .noneMatch(subnet -> network.shared().equals(subnet.subnetId())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.describeSubnets(request -> request
                .subnetIds(network.shared())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> memberEc2.describeVpcs(request -> request
                .vpcIds(network.vpc())));

        share(member, network.sharedArn(), false);

        Subnet seen = memberEc2.describeSubnets(request -> request.subnetIds(network.shared())).subnets()
                .getFirst();
        assertEquals(OWNER, seen.ownerId());
        assertEquals(network.vpc(), seen.vpcId());
        assertEquals("10.90.1.0/24", seen.cidrBlock());
        assertEquals(network.sharedArn(), seen.subnetArn());
        assertEquals(251, seen.availableIpAddressCount());
        assertTrue(seen.tags().isEmpty());
        Vpc vpc = memberEc2.describeVpcs(request -> request.vpcIds(network.vpc())).vpcs().getFirst();
        assertEquals(OWNER, vpc.ownerId());
        assertEquals("10.90.0.0/16", vpc.cidrBlock());
        assertTrue(vpc.tags().isEmpty());

        List<String> listed = memberEc2.describeSubnets().subnets().stream().map(Subnet::subnetId).toList();
        assertTrue(listed.contains(network.shared()));
        assertFalse(listed.contains(network.kept()));
        assertEquals(List.of(network.shared()), memberEc2.describeSubnets(request -> request
                .filters(Filter.builder().name("owner-id").values(OWNER).build())).subnets().stream()
                .map(Subnet::subnetId).toList());
        assertTrue(memberEc2.describeVpcs().vpcs().stream().anyMatch(candidate -> network.vpc()
                .equals(candidate.vpcId())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.describeSubnets(request -> request
                .subnetIds(network.kept())));

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.deleteSubnet(request -> request
                .subnetId(network.shared())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.modifySubnetAttribute(request -> request
                .subnetId(network.shared()).mapPublicIpOnLaunch(AttributeBooleanValue.builder().value(true)
                        .build())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> memberEc2.createSubnet(request -> request
                .vpcId(network.vpc()).cidrBlock("10.90.9.0/24")));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> memberEc2.deleteVpc(request -> request
                .vpcId(network.vpc())));

        Subnet owners = ownerEc2.describeSubnets(request -> request.subnetIds(network.shared())).subnets()
                .getFirst();
        assertEquals(OWNER, owners.ownerId());
        assertEquals(List.of(SECRET), owners.tags().stream().map(Tag::value).toList());
        assertFalse(owners.mapPublicIpOnLaunch());
    }

    @Test
    void aSubnetIsSeenOnlyWhileItsShareLasts() {
        Network network = network("10.91");
        String share = share(member, network.sharedArn(), false);
        assertEquals(network.shared(), memberEc2.describeSubnets(request -> request.subnetIds(network.shared()))
                .subnets().getFirst().subnetId());

        ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.describeSubnets(request -> request
                .subnetIds(network.shared())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> memberEc2.describeVpcs(request -> request
                .vpcIds(network.vpc())));
    }

    /** AWS shares the subnets of a VPC with the accounts of its owner's organization only, whatever RAM accepted. */
    @Test
    void anAccountOutsideTheOrganizationDoesNotSeeASharedSubnet() {
        Network network = network("10.92");
        String share = share(OUTSIDER, network.sharedArn(), true);
        String invitation = outsiderRam.getResourceShareInvitations(request -> request.resourceShareArns(share))
                .resourceShareInvitations().getFirst().resourceShareInvitationArn();
        outsiderRam.acceptResourceShareInvitation(request -> request.resourceShareInvitationArn(invitation)
                .clientToken(UUID.randomUUID().toString()));

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> outsiderEc2.describeSubnets(request -> request
                .subnetIds(network.shared())));
        assertTrue(outsiderEc2.describeSubnets().subnets().stream()
                .noneMatch(subnet -> network.shared().equals(subnet.subnetId())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> outsiderEc2.describeVpcs(request -> request
                .vpcIds(network.vpc())));
    }

    /** A VPC of the owner's with a subnet it shares, and one it keeps; all of it deleted after the test. */
    private Network network(String prefix) {
        String vpc = ownerEc2.createVpc(request -> request.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
        cleanup.register(() -> ownerEc2.deleteVpc(request -> request.vpcId(vpc)));
        String shared = subnet(vpc, prefix + ".1.0/24");
        String kept = subnet(vpc, prefix + ".2.0/24");
        ownerEc2.createTags(request -> request.resources(vpc, shared, kept)
                .tags(Tag.builder().key("Name").value(SECRET).build()));
        return new Network(vpc, shared, kept, "arn:aws:ec2:us-east-1:" + OWNER + ":subnet/" + shared);
    }

    private String subnet(String vpc, String cidr) {
        String subnet = ownerEc2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)
                .availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.register(() -> ownerEc2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    private String share(String principal, String arn, boolean external) {
        String share = ownerRam.createResourceShare(request -> request.name("subnet-" + UUID.randomUUID())
                .principals(principal).resourceArns(arn).allowExternalPrincipals(external))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
        return share;
    }

    private record Network(String vpc, String shared, String kept, String sharedArn) {
    }
}
