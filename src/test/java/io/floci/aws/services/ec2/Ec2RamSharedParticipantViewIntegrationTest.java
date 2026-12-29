package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DhcpOptions;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InternetGateway;
import software.amazon.awssdk.services.ec2.model.NetworkAcl;
import software.amazon.awssdk.services.ec2.model.NewDhcpConfiguration;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a member sees of the owner's network in a VPC shared with it: the route tables, network ACLs, the internet
 * gateway attached to the VPC and the DHCP options the VPC uses, each with the owner as owner and no tags. It is read
 * only, it stops with the share, and nothing of the owner's outside the shared VPC shows.
 */
@QuarkusTest
class Ec2RamSharedParticipantViewIntegrationTest extends RamSharedSubnetFixture {

    private static final Tag HIDDEN = Tag.builder().key("owners-own").value("secret").build();

    @Test
    void aMemberListsTheOwnersRouteTablesAclsGatewayAndDhcpOptionsOfASharedVpcWithTheOwnerAsOwnerAndNoTags() {
        String dhcp = dhcpOptions();
        Network network = network("10.88", false);
        share(network);
        Gear gear = gear(network.vpc(), dhcp);
        String own = memberEc2.createVpc(request -> request.cidrBlock("10.88.0.0/16")).vpc().vpcId();
        cleanup.register(() -> memberEc2.deleteVpc(request -> request.vpcId(own)));

        List<RouteTable> tables = memberEc2.describeRouteTables(request -> request
                .filters(Filter.builder().name("vpc-id").values(network.vpc()).build())).routeTables();
        assertTrue(tables.size() >= 2, "the main table and the owner's own");
        for (RouteTable table : tables) {
            assertEquals(OWNER, table.ownerId());
            assertEquals(network.vpc(), table.vpcId());
            assertTrue(table.tags().isEmpty(), table.routeTableId());
        }
        RouteTable shared = tables.stream().filter(table -> table.routeTableId().equals(gear.route()))
                .findFirst().orElseThrow();
        assertEquals(Set.of(gear.igw()), shared.routes().stream().map(Route::gatewayId)
                .filter(id -> id != null && id.startsWith("igw-")).collect(Collectors.toSet()));
        assertEquals(1, memberEc2.describeRouteTables(request -> request.routeTableIds(gear.route()))
                .routeTables().size());
        assertTrue(memberEc2.describeRouteTables(request -> request.filters(
                Filter.builder().name("tag-key").values(HIDDEN.key()).build())).routeTables().isEmpty());
        List<RouteTable> memberOwn = memberEc2.describeRouteTables(request -> request
                .filters(Filter.builder().name("vpc-id").values(own).build())).routeTables();
        assertFalse(memberOwn.isEmpty());
        assertTrue(memberOwn.stream().allMatch(table -> member.equals(table.ownerId())));

        List<NetworkAcl> acls = memberEc2.describeNetworkAcls(request -> request
                .filters(Filter.builder().name("vpc-id").values(network.vpc()).build())).networkAcls();
        assertEquals(Set.of(gear.acl()), acls.stream().filter(acl -> !Boolean.TRUE.equals(acl.isDefault()))
                .map(NetworkAcl::networkAclId).collect(Collectors.toSet()));
        assertTrue(acls.stream().anyMatch(acl -> Boolean.TRUE.equals(acl.isDefault())), "the VPC's default ACL");
        for (NetworkAcl acl : acls) {
            assertEquals(OWNER, acl.ownerId());
            assertTrue(acl.tags().isEmpty(), acl.networkAclId());
        }
        assertEquals(1, memberEc2.describeNetworkAcls(request -> request.networkAclIds(gear.acl()))
                .networkAcls().size());

        InternetGateway igw = memberEc2.describeInternetGateways(request -> request.internetGatewayIds(gear.igw()))
                .internetGateways().getFirst();
        assertEquals(OWNER, igw.ownerId());
        assertEquals(network.vpc(), igw.attachments().getFirst().vpcId());
        assertTrue(igw.tags().isEmpty());
        assertTrue(memberEc2.describeInternetGateways().internetGateways().stream()
                .anyMatch(listed -> listed.internetGatewayId().equals(gear.igw())));
        assertTrue(memberEc2.describeInternetGateways(request -> request.filters(
                Filter.builder().name("tag-key").values(HIDDEN.key()).build())).internetGateways().isEmpty());

        DhcpOptions options = memberEc2.describeDhcpOptions(request -> request.dhcpOptionsIds(dhcp))
                .dhcpOptions().getFirst();
        assertEquals(OWNER, options.ownerId());
        assertTrue(options.tags().isEmpty());
        assertEquals(Set.of("domain-name"), options.dhcpConfigurations().stream()
                .map(configuration -> configuration.key()).collect(Collectors.toSet()));
        assertTrue(memberEc2.describeDhcpOptions().dhcpOptions().stream()
                .anyMatch(listed -> listed.dhcpOptionsId().equals(dhcp)));

        assertEquals(Set.of(HIDDEN.key()), tagKeys(ownerEc2.describeRouteTables(request -> request
                .routeTableIds(gear.route())).routeTables().getFirst().tags()));
        assertEquals(Set.of(HIDDEN.key()), tagKeys(ownerEc2.describeNetworkAcls(request -> request
                .networkAclIds(gear.acl())).networkAcls().getFirst().tags()));
        assertEquals(Set.of(HIDDEN.key()), tagKeys(ownerEc2.describeInternetGateways(request -> request
                .internetGatewayIds(gear.igw())).internetGateways().getFirst().tags()));
        assertEquals(Set.of(HIDDEN.key()), tagKeys(ownerEc2.describeDhcpOptions(request -> request
                .dhcpOptionsIds(dhcp)).dhcpOptions().getFirst().tags()));
    }

    @Test
    void whatTheOwnerHasOutsideTheSharedVpcStaysTheOwners() {
        String dhcp = dhcpOptions();
        Network network = network("10.87", false);
        share(network);
        gear(network.vpc(), dhcp);
        String otherDhcp = dhcpOptions();
        Network other = network("10.86", false);
        Gear apart = gear(other.vpc(), otherDhcp);
        String loose = ownerEc2.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.register(() -> ownerEc2.deleteInternetGateway(request -> request.internetGatewayId(loose)));

        assertTrue(memberEc2.describeRouteTables(request -> request.filters(
                Filter.builder().name("vpc-id").values(other.vpc()).build())).routeTables().isEmpty());
        assertAwsError("InvalidRouteTableID.NotFound", 400, () -> memberEc2
                .describeRouteTables(request -> request.routeTableIds(apart.route())));
        assertAwsError("InvalidNetworkAclID.NotFound", 400, () -> memberEc2
                .describeNetworkAcls(request -> request.networkAclIds(apart.acl())));
        assertAwsError("InvalidInternetGatewayID.NotFound", 400, () -> memberEc2
                .describeInternetGateways(request -> request.internetGatewayIds(apart.igw())));
        assertAwsError("InvalidInternetGatewayID.NotFound", 400, () -> memberEc2
                .describeInternetGateways(request -> request.internetGatewayIds(loose)));
        assertAwsError("InvalidDhcpOptionsID.NotFound", 400, () -> memberEc2
                .describeDhcpOptions(request -> request.dhcpOptionsIds(otherDhcp)));
        Set<String> listed = memberEc2.describeInternetGateways().internetGateways().stream()
                .map(InternetGateway::internetGatewayId).collect(Collectors.toSet());
        assertFalse(listed.contains(apart.igw()) || listed.contains(loose));
    }

    @Test
    void aMemberDoesNotListThemOnceTheShareHasEnded() {
        String dhcp = dhcpOptions();
        Network network = network("10.85", false);
        String share = share(network);
        Gear gear = gear(network.vpc(), dhcp);
        assertEquals(1, memberEc2.describeRouteTables(request -> request.routeTableIds(gear.route()))
                .routeTables().size());

        unshare(share);

        assertAwsError("InvalidRouteTableID.NotFound", 400, () -> memberEc2
                .describeRouteTables(request -> request.routeTableIds(gear.route())));
        assertAwsError("InvalidNetworkAclID.NotFound", 400, () -> memberEc2
                .describeNetworkAcls(request -> request.networkAclIds(gear.acl())));
        assertAwsError("InvalidInternetGatewayID.NotFound", 400, () -> memberEc2
                .describeInternetGateways(request -> request.internetGatewayIds(gear.igw())));
        assertAwsError("InvalidDhcpOptionsID.NotFound", 400, () -> memberEc2
                .describeDhcpOptions(request -> request.dhcpOptionsIds(dhcp)));
        assertEquals(1, ownerEc2.describeRouteTables(request -> request.routeTableIds(gear.route()))
                .routeTables().size());
    }

    @Test
    void aMemberCannotChangeWhatItDescribesAndTheOwnersStayAsTheyWere() {
        String dhcp = dhcpOptions();
        Network network = network("10.84", false);
        share(network);
        Gear gear = gear(network.vpc(), dhcp);
        int routes = ownerEc2.describeRouteTables(request -> request.routeTableIds(gear.route()))
                .routeTables().getFirst().routes().size();

        assertAwsError("InvalidRouteTableID.NotFound", 400, () -> memberEc2.createRoute(request -> request
                .routeTableId(gear.route()).destinationCidrBlock("10.5.0.0/16").gatewayId(gear.igw())));
        assertAwsError("InvalidNetworkAclID.NotFound", 400, () -> memberEc2
                .deleteNetworkAcl(request -> request.networkAclId(gear.acl())));
        assertAwsError("InvalidInternetGatewayID.NotFound", 400, () -> memberEc2
                .deleteInternetGateway(request -> request.internetGatewayId(gear.igw())));
        assertAwsError("InvalidDhcpOptionsID.NotFound", 400, () -> memberEc2
                .deleteDhcpOptions(request -> request.dhcpOptionsId(dhcp)));

        assertEquals(routes, ownerEc2.describeRouteTables(request -> request.routeTableIds(gear.route()))
                .routeTables().getFirst().routes().size());
        assertEquals(1, ownerEc2.describeNetworkAcls(request -> request.networkAclIds(gear.acl()))
                .networkAcls().size());
        assertEquals(network.vpc(), ownerEc2.describeInternetGateways(request -> request
                .internetGatewayIds(gear.igw())).internetGateways().getFirst().attachments().getFirst().vpcId());
        assertEquals(1, ownerEc2.describeDhcpOptions(request -> request.dhcpOptionsIds(dhcp)).dhcpOptions().size());
    }

    /** A DHCP option set of the owner's, made first so that it is deleted after the VPC that uses it. */
    private String dhcpOptions() {
        String dhcp = ownerEc2.createDhcpOptions(request -> request.dhcpConfigurations(NewDhcpConfiguration.builder()
                .key("domain-name").values("shared.example.com").build())).dhcpOptions().dhcpOptionsId();
        cleanup.register(() -> ownerEc2.deleteDhcpOptions(request -> request.dhcpOptionsId(dhcp)));
        return dhcp;
    }

    /** What the owner adds to a VPC: an internet gateway attached to it, a route table, a network ACL, all tagged. */
    private Gear gear(String vpc, String dhcp) {
        ownerEc2.associateDhcpOptions(request -> request.dhcpOptionsId(dhcp).vpcId(vpc));
        String igw = ownerEc2.createInternetGateway().internetGateway().internetGatewayId();
        ownerEc2.attachInternetGateway(request -> request.internetGatewayId(igw).vpcId(vpc));
        cleanup.register(() -> detachAndDelete(ownerEc2, igw, vpc));
        String route = ownerEc2.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        cleanup.register(() -> ownerEc2.deleteRouteTable(request -> request.routeTableId(route)));
        ownerEc2.createRoute(request -> request.routeTableId(route).destinationCidrBlock("0.0.0.0/0").gatewayId(igw));
        String acl = ownerEc2.createNetworkAcl(request -> request.vpcId(vpc)).networkAcl().networkAclId();
        cleanup.register(() -> ownerEc2.deleteNetworkAcl(request -> request.networkAclId(acl)));
        ownerEc2.createTags(request -> request.resources(dhcp, igw, route, acl).tags(HIDDEN));
        return new Gear(igw, route, acl);
    }

    private static void detachAndDelete(Ec2Client client, String igw, String vpc) {
        try {
            client.detachInternetGateway(request -> request.internetGatewayId(igw).vpcId(vpc));
        } catch (AwsServiceException ignored) {
            // A gateway the test already detached has nothing to detach.
        }
        client.deleteInternetGateway(request -> request.internetGatewayId(igw));
    }

    private static Set<String> tagKeys(List<Tag> tags) {
        return tags.stream().map(Tag::key).collect(Collectors.toSet());
    }

    record Gear(String igw, String route, String acl) {
    }
}
