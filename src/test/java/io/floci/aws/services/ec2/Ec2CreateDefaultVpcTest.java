package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclAssociation;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CreateDefaultVpc after the Region's default VPC was deleted. */
class Ec2CreateDefaultVpcTest {

    private static final String REGION = "us-east-1";

    private final Ec2Service service = Ec2ServiceFixtures.mockModeService();

    // Catches: a default VPC made again without the default subnets, gateway and route AWS makes with it.
    @Test
    void aDefaultVpcMadeAgainHoldsWhatTheFirstOneHeld() {
        String before = service.createDefaultVpc(REGION).getVpcId();
        List<String> first = network(before);
        assertEquals(3, subnets(before).size());

        String again = Ec2ServiceFixtures.replaceDefaultVpc(service, REGION);

        assertNotEquals(before, again);
        assertEquals(first, network(again));
        assertEquals(again, service.createDefaultVpc(REGION).getVpcId());
    }

    @Test
    void aLaunchThatNamesNoSubnetIsPlacedInTheDefaultVpcMadeAgain() {
        String again = Ec2ServiceFixtures.replaceDefaultVpc(service, REGION);

        Instance instance = service.runInstances(REGION, "ami-12345678", "t3.micro", 1, 1, null, List.of(), null,
                null, List.of(), null, null).getInstances().getFirst();

        assertEquals(again, instance.getVpcId());
        assertTrue(subnets(again).stream().map(Subnet::getSubnetId).toList().contains(instance.getSubnetId()));
        assertEquals(List.of(defaultGroup(again)),
                instance.getSecurityGroups().stream().map(GroupIdentifier::getGroupId).toList());
    }

    // Catches: a service given the id of the deleted VPC's group, which nobody holds, as the default group.
    @Test
    void theDefaultSecurityGroupIsTheOneOfTheDefaultVpcMadeAgain() {
        String before = service.resolveDefaultSecurityGroupId(REGION);
        assertEquals(defaultGroup(service.resolveDefaultVpcId(REGION)), before);
        String custom = service.createVpc(REGION, "10.62.0.0/16", false).getVpcId();

        String again = Ec2ServiceFixtures.replaceDefaultVpc(service, REGION);

        String now = service.resolveDefaultSecurityGroupId(REGION);
        assertEquals(defaultGroup(again), now);
        assertNotEquals(before, now);
        assertNotEquals(defaultGroup(custom), now);
    }

    // Catches: two calls in flight together that both find no default VPC and each make one.
    @Test
    void callsAtTheSameTimeMakeOneDefaultVpc() throws Exception {
        for (int round = 0; round < 20; round++) {
            Ec2ServiceFixtures.deleteDefaultVpc(service, REGION);

            StartGate.Results<String> results = StartGate.runConcurrently(8,
                    index -> service.createDefaultVpc(REGION).getVpcId());

            assertEquals(List.of(), results.errors(), "round " + round);
            assertEquals(1, Set.copyOf(results.values()).size(), "round " + round);
            assertEquals(Set.copyOf(results.values()),
                    service.describeVpcs(REGION, List.of(), Map.of("is-default", List.of("true"))).stream()
                            .map(Vpc::getVpcId).collect(Collectors.toSet()), "round " + round);
            assertEquals(3, service.describeSubnets(REGION, List.of(), Map.of()).size(), "round " + round);
        }
    }

    /** What VPC {@code vpcId} holds, without its ids. */
    private List<String> network(String vpcId) {
        Vpc vpc = service.describeVpcs(REGION, List.of(vpcId), Map.of()).getFirst();
        List<Subnet> subnets = subnets(vpcId);
        InternetGateway gateway = service.describeInternetGateways(REGION, List.of(),
                Map.of("attachment.vpc-id", List.of(vpcId))).getFirst();
        RouteTable main = service.describeRouteTables(REGION, List.of(),
                Map.of("vpc-id", List.of(vpcId), "association.main", List.of("true"))).getFirst();
        NetworkAcl acl = service.describeNetworkAcls(REGION, List.of(),
                Map.of("vpc-id", List.of(vpcId), "default", List.of("true"))).getFirst();
        assertEquals(subnets.stream().map(Subnet::getSubnetId).collect(Collectors.toSet()),
                acl.getAssociations().stream().map(NetworkAclAssociation::getSubnetId).collect(Collectors.toSet()));
        return List.of(
                vpc.getCidrBlock() + " " + vpc.isDefault() + " " + vpc.getDhcpOptionsId() + " " + vpc.getState(),
                subnets.stream().map(subnet -> subnet.getAvailabilityZone() + " " + subnet.getCidrBlock() + " "
                        + subnet.isDefaultForAz() + " " + subnet.isMapPublicIpOnLaunch() + " "
                        + subnet.getAvailableIpAddressCount()).sorted().toList().toString(),
                main.getRoutes().stream().map(route -> route.getDestinationCidrBlock() + " "
                        + (gateway.getInternetGatewayId().equals(route.getGatewayId()) ? "gateway"
                        : route.getGatewayId())).toList().toString(),
                acl.getEntries().size() + " ACL entries",
                service.describeSecurityGroupRules(REGION, List.of(defaultGroup(vpcId)), List.of()).size()
                        + " default group rules");
    }

    private List<Subnet> subnets(String vpcId) {
        return service.describeSubnets(REGION, List.of(), Map.of("vpc-id", List.of(vpcId)));
    }

    private String defaultGroup(String vpcId) {
        return service.defaultSecurityGroupOf(REGION, vpcId).orElseThrow().getGroupId();
    }
}
