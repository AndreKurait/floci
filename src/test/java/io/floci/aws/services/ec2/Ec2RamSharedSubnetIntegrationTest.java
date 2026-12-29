package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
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
class Ec2RamSharedSubnetIntegrationTest extends RamSharedSubnetFixture {

    private static final String OUTSIDER = "575757575757";
    private static final String SECRET = "owners-secret";

    @Test
    void aMemberSeesASharedSubnetAsItsOwnersAndChangesNothingOfIt() {
        Network network = network("10.90");
        ownerEc2.createTags(request -> request.resources(network.vpc(), network.shared(), network.unshared())
                .tags(Tag.builder().key("Name").value(SECRET).build()));
        assertTrue(memberEc2.describeSubnets().subnets().stream()
                .noneMatch(subnet -> network.shared().equals(subnet.subnetId())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.describeSubnets(request -> request
                .subnetIds(network.shared())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> memberEc2.describeVpcs(request -> request
                .vpcIds(network.vpc())));

        share(member, false, network.sharedArn());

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
        assertFalse(listed.contains(network.unshared()));
        assertEquals(List.of(network.shared()), memberEc2.describeSubnets(request -> request
                .filters(Filter.builder().name("owner-id").values(OWNER).build())).subnets().stream()
                .map(Subnet::subnetId).toList());
        assertTrue(memberEc2.describeVpcs().vpcs().stream().anyMatch(candidate -> network.vpc()
                .equals(candidate.vpcId())));
        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.describeSubnets(request -> request
                .subnetIds(network.unshared())));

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
        String share = share(member, false, network.sharedArn());
        assertEquals(network.shared(), memberEc2.describeSubnets(request -> request.subnetIds(network.shared()))
                .subnets().getFirst().subnetId());

        unshare(share);

        assertAwsError("InvalidSubnetID.NotFound", 400, () -> memberEc2.describeSubnets(request -> request
                .subnetIds(network.shared())));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> memberEc2.describeVpcs(request -> request
                .vpcIds(network.vpc())));
    }

    /** AWS shares the subnets of a VPC with the accounts of its owner's organization only, whatever RAM accepted. */
    @Test
    void anAccountOutsideTheOrganizationDoesNotSeeASharedSubnet() {
        Ec2Client outsiderEc2 = client(Ec2Client.builder(), OUTSIDER);
        RamClient outsiderRam = client(RamClient.builder(), OUTSIDER);
        Network network = network("10.92");
        String share = share(OUTSIDER, true, network.sharedArn());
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
}
