package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Ipv6Fixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.EnablePrefixForIpv6SourceNatEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.IpAddressType;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.SetSubnetsResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The {@code IpAddressType} and {@code EnablePrefixForIpv6SourceNat} that
 * <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_SetSubnets.html">SetSubnets</a>
 * can carry, and the IPv6 block that every subnet of a dualstack load balancer needs.
 */
@QuarkusTest
class ElbV2SetSubnetsIpSettingsIntegrationTest {

    private final String name = "settings-" + Long.toString(System.nanoTime(), 36);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private ElasticLoadBalancingV2Client elb;
    private Ec2Client ec2;
    private String vpc;
    private String vpcBlock;
    private String first;
    private String second;
    private String arn;

    @BeforeEach
    void create() {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(elb::close);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(ec2::close);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.94.0.0/16").amazonProvidedIpv6CidrBlock(true)).vpc()
                .vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        vpcBlock = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst().ipv6CidrBlockAssociationSet()
                .getFirst().ipv6CidrBlock();
        first = subnet("a", 0, block(0));
        second = subnet("b", 1, block(1));
        arn = elb.createLoadBalancer(request -> request.name(name).type(LoadBalancerTypeEnum.NETWORK).subnets(first))
                .loadBalancers().getFirst().loadBalancerArn();
        cleanup.register(() -> elb.deleteLoadBalancer(request -> request.loadBalancerArn(arn)));
    }

    private String subnet(String zone, int number, String ipv6Block) {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).availabilityZone("us-east-1" + zone)
                .cidrBlock("10.94." + number + ".0/24").ipv6CidrBlock(ipv6Block)).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    /** A /64 of the VPC's /56, another one for each number. */
    private String block(int number) {
        return Ec2Ipv6Fixtures.subnetBlock(vpcBlock, number + 1);
    }

    @Test
    void theSettingsChangeWithTheSubnets() {
        SetSubnetsResponse changed = elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, second)
                .ipAddressType(IpAddressType.DUALSTACK)
                .enablePrefixForIpv6SourceNat(EnablePrefixForIpv6SourceNatEnum.ON));

        assertEquals(IpAddressType.DUALSTACK, changed.ipAddressType());
        assertEquals(EnablePrefixForIpv6SourceNatEnum.ON, changed.enablePrefixForIpv6SourceNat());
        assertHas(IpAddressType.DUALSTACK, EnablePrefixForIpv6SourceNatEnum.ON, first, second);

        elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(second));
        assertHas(IpAddressType.DUALSTACK, EnablePrefixForIpv6SourceNatEnum.ON, second);
    }

    @Test
    void aRefusedRequestChangesNeitherTheSettingsNorTheSubnets() {
        refused("InvalidConfigurationRequest", "The specified IP address type is not supported on load balancers"
                        + " with type 'network'.",
                () -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, second)
                        .ipAddressType(IpAddressType.DUALSTACK_WITHOUT_PUBLIC_IPV4)));
        refused("InvalidConfigurationRequest", "The specified IP address type is not supported on load balancers"
                        + " with type 'network'.",
                () -> elb.setIpAddressType(request -> request.loadBalancerArn(arn)
                        .ipAddressType(IpAddressType.DUALSTACK_WITHOUT_PUBLIC_IPV4)));
        refused("InvalidConfigurationRequest", "The IP address type must be dualstack to use an IPv6 prefix for"
                        + " source NAT.",
                () -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, second)
                        .enablePrefixForIpv6SourceNat(EnablePrefixForIpv6SourceNatEnum.ON)));
        assertEquals("SubnetNotFound", assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, "subnet-0123456789abcdef0")
                        .ipAddressType(IpAddressType.DUALSTACK))).awsErrorDetails().errorCode());

        assertHas(IpAddressType.IPV4, null, first);
    }

    /** As recorded for SetIpAddressType, which takes the same request once every subnet has a block. */
    @ParameterizedTest
    @EnumSource(value = LoadBalancerTypeEnum.class, names = {"APPLICATION", "NETWORK"})
    void aDualstackLoadBalancerNeedsAnIpv6BlockInEverySubnet(LoadBalancerTypeEnum type) {
        String ipv4Only = subnet("c", 2, null);
        refusedWithoutBlock(() -> elb.createLoadBalancer(request -> request.name(name + "-2").type(type)
                .ipAddressType(IpAddressType.DUALSTACK).subnets(first, ipv4Only)));
        assertThrows(LoadBalancerNotFoundException.class,
                () -> elb.describeLoadBalancers(request -> request.names(name + "-2")));
        arn = elb.createLoadBalancer(request -> request.name(name + "-2").type(type).subnets(first, second))
                .loadBalancers().getFirst().loadBalancerArn();
        String created = arn;
        cleanup.register(() -> elb.deleteLoadBalancer(request -> request.loadBalancerArn(created)));

        refusedWithoutBlock(() -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, ipv4Only)
                .ipAddressType(IpAddressType.DUALSTACK)));
        assertHas(IpAddressType.IPV4, null, first, second);
        elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, ipv4Only));
        refusedWithoutBlock(() -> elb.setIpAddressType(request -> request.loadBalancerArn(arn)
                .ipAddressType(IpAddressType.DUALSTACK)));
        assertHas(IpAddressType.IPV4, null, first, ipv4Only);

        elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, second)
                .ipAddressType(IpAddressType.DUALSTACK));
        refusedWithoutBlock(() -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, ipv4Only)));
        assertHas(IpAddressType.DUALSTACK, null, first, second);

        ec2.associateSubnetCidrBlock(request -> request.subnetId(ipv4Only).ipv6CidrBlock(block(2)));
        elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(first, ipv4Only));
        elb.setIpAddressType(request -> request.loadBalancerArn(arn).ipAddressType(IpAddressType.IPV4));
        elb.setIpAddressType(request -> request.loadBalancerArn(arn).ipAddressType(IpAddressType.DUALSTACK));
        assertHas(IpAddressType.DUALSTACK, null, first, ipv4Only);
    }

    @Test
    void dualstackWithoutPublicIpv4NeedsTheBlocksToo() {
        String ipv4Only = subnet("c", 2, null);
        refusedWithoutBlock(() -> elb.createLoadBalancer(request -> request.name(name + "-2")
                .type(LoadBalancerTypeEnum.APPLICATION).ipAddressType(IpAddressType.DUALSTACK_WITHOUT_PUBLIC_IPV4)
                .subnets(first, ipv4Only)));
    }

    private static void refusedWithoutBlock(Executable request) {
        refused("ValidationError", "You must specify subnets with an associated IPv6 CIDR block.", request);
    }

    private static void refused(String code, String message, Executable request) {
        ElasticLoadBalancingV2Exception refusal = assertThrows(ElasticLoadBalancingV2Exception.class, request);
        assertEquals(code, refusal.awsErrorDetails().errorCode());
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
    }

    private void assertHas(IpAddressType type, EnablePrefixForIpv6SourceNatEnum prefix, String... subnets) {
        LoadBalancer balancer = elb.describeLoadBalancers(request -> request.loadBalancerArns(arn)).loadBalancers()
                .getFirst();
        assertEquals(type, balancer.ipAddressType());
        assertEquals(prefix, balancer.enablePrefixForIpv6SourceNat());
        assertEquals(List.of(subnets), balancer.availabilityZones().stream().map(AvailabilityZone::subnetId).toList());
    }
}
