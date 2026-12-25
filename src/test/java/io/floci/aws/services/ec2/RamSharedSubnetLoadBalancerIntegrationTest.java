package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.IpAddressType;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.SubnetMapping;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A load balancer that a member of the organization makes in subnets that another member shares with it through AWS
 * RAM. It goes in the owner's subnets and VPC, takes the member's own security groups of that VPC and not the owner's,
 * and pins the subnets against the owner's DeleteSubnet while it exists, also once the share has ended. A subnet that
 * is not shared, and a subnet whose share has ended, take no new load balancer.
 */
@QuarkusTest
class RamSharedSubnetLoadBalancerIntegrationTest extends RamSharedSubnetFixture {

    private ElasticLoadBalancingV2Client memberElb;
    private ElasticLoadBalancingV2Client ownerElb;

    @BeforeEach
    void loadBalancerClients() {
        memberElb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), member, Region.US_EAST_1);
        ownerElb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(() -> {
            memberElb.close();
            ownerElb.close();
        });
    }

    @Test
    void aMemberPutsALoadBalancerInSubnetsSharedWithItAndNamesItsOwnGroupOfTheVpc() {
        Network network = network("10.98", false);
        share(network);
        String group = group(memberEc2, network.vpc());
        String ownersGroup = group(ownerEc2, network.vpc());

        String arn = createLoadBalancer(memberElb, group, network.shared(), network.other());

        LoadBalancer balancer = memberElb.describeLoadBalancers(request -> request.loadBalancerArns(arn))
                .loadBalancers().getFirst();
        assertEquals(network.vpc(), balancer.vpcId());
        assertEquals(Set.of(network.shared(), network.other()), balancer.availabilityZones().stream()
                .map(zone -> zone.subnetId()).collect(Collectors.toSet()));
        assertEquals(List.of(group), balancer.securityGroups());
        assertEquals(0, ownerElb.describeLoadBalancers().loadBalancers().size());

        assertAwsError("InvalidConfigurationRequest", 400,
                () -> createLoadBalancer(memberElb, ownersGroup, network.shared(), network.other()));
        assertEquals(1, memberElb.describeLoadBalancers().loadBalancers().size());
    }

    @Test
    void aSubnetThatIsNotSharedTakesNoLoadBalancerOfAMember() {
        Network network = network("10.96", false);
        share(network);
        String group = group(memberEc2, network.vpc());

        assertAwsError("SubnetNotFound", 400,
                () -> createLoadBalancer(memberElb, group, network.shared(), network.unshared()));

        assertEquals(0, memberElb.describeLoadBalancers().loadBalancers().size());
    }

    @Test
    void theOwnerKeepsASubnetWhileALoadBalancerOfAMemberIsInItAlsoAfterTheShareEnds() {
        Network network = network("10.95", false);
        String share = share(network);
        String group = group(memberEc2, network.vpc());
        String balancer = createLoadBalancer(memberElb, group, network.other(), network.shared());

        assertKept(network.shared());
        assertKept(network.other());
        unshare(share);
        assertKept(network.shared());
        assertKept(network.other());

        memberElb.deleteLoadBalancer(request -> request.loadBalancerArn(balancer));
        ownerEc2.deleteSubnet(request -> request.subnetId(network.shared()));
        ownerEc2.deleteSubnet(request -> request.subnetId(network.other()));
    }

    @Test
    void aLoadBalancerOfAMemberKeepsWorkingWhenTheShareEndsAndNothingNewGoesIn() {
        Network network = network("10.92", false);
        String share = share(network);
        String group = group(memberEc2, network.vpc());
        String balancer = createLoadBalancer(memberElb, group, network.shared(), network.other());

        unshare(share);

        LoadBalancer kept = memberElb.describeLoadBalancers(request -> request.loadBalancerArns(balancer))
                .loadBalancers().getFirst();
        assertEquals(network.vpc(), kept.vpcId());
        assertEquals(Set.of(network.shared(), network.other()), kept.availabilityZones().stream()
                .map(zone -> zone.subnetId()).collect(Collectors.toSet()));
        memberElb.setSecurityGroups(request -> request.loadBalancerArn(balancer).securityGroups(group));
        assertAwsError("SubnetNotFound", 400,
                () -> createLoadBalancer(memberElb, group, network.shared(), network.other()));
        assertEquals(1, memberElb.describeLoadBalancers().loadBalancers().size());
    }

    @Test
    void aLoadBalancerOfAMemberInASharedSubnetTakesNeitherIpv6NorANamedPrivateAddress() {
        Network network = network("10.94", true);
        share(network);
        String group = group(memberEc2, network.vpc());

        AwsServiceException dualstack = assertAwsError("InvalidConfigurationRequest", 400,
                () -> memberElb.createLoadBalancer(request -> request.name(name()).scheme(
                        LoadBalancerSchemeEnum.INTERNAL).ipAddressType(IpAddressType.DUALSTACK)
                        .securityGroups(group).subnets(network.shared(), network.other())));
        assertTrue(dualstack.getMessage().contains("shared by another account"), dualstack.getMessage());
        AwsServiceException named = assertAwsError("InvalidConfigurationRequest", 400,
                () -> memberElb.createLoadBalancer(request -> request.name(name()).type(LoadBalancerTypeEnum.NETWORK)
                        .scheme(LoadBalancerSchemeEnum.INTERNAL).subnetMappings(SubnetMapping.builder()
                                .subnetId(network.shared()).privateIPv4Address("10.94.1.10").build())));
        assertTrue(named.getMessage().contains("shared by another account"), named.getMessage());
        assertEquals(0, memberElb.describeLoadBalancers().loadBalancers().size());

        String own = ownerElb.createLoadBalancer(request -> request.name(name()).scheme(
                LoadBalancerSchemeEnum.INTERNAL).ipAddressType(IpAddressType.DUALSTACK)
                .subnets(network.shared(), network.other())).loadBalancers().getFirst().loadBalancerArn();
        cleanup.register(() -> ownerElb.deleteLoadBalancer(request -> request.loadBalancerArn(own)));
        String ownNetwork = ownerElb.createLoadBalancer(request -> request.name(name())
                .type(LoadBalancerTypeEnum.NETWORK).scheme(LoadBalancerSchemeEnum.INTERNAL).subnetMappings(
                        SubnetMapping.builder().subnetId(network.shared()).privateIPv4Address("10.94.1.10").build()))
                .loadBalancers().getFirst().loadBalancerArn();
        cleanup.register(() -> ownerElb.deleteLoadBalancer(request -> request.loadBalancerArn(ownNetwork)));
    }

    private String createLoadBalancer(ElasticLoadBalancingV2Client client, String group, String first, String second) {
        String arn = client.createLoadBalancer(request -> request.name(name()).scheme(LoadBalancerSchemeEnum.INTERNAL)
                .securityGroups(group).subnets(first, second)).loadBalancers().getFirst().loadBalancerArn();
        cleanup.register(() -> {
            try {
                client.deleteLoadBalancer(request -> request.loadBalancerArn(arn));
            } catch (AwsServiceException ignored) {
                // A load balancer the test deleted is not there to delete.
            }
        });
        return arn;
    }
}
