package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.EnablePrefixForIpv6SourceNatEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.IpAddressType;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.SetSubnetsResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The {@code IpAddressType} and {@code EnablePrefixForIpv6SourceNat} that
 * <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_SetSubnets.html">SetSubnets</a>
 * can carry.
 */
@QuarkusTest
class ElbV2SetSubnetsIpSettingsIntegrationTest {

    private static final String A = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");
    private static final String B = Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000");

    private ElasticLoadBalancingV2Client elb;
    private String arn;

    @BeforeEach
    void create() {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1);
        arn = elb.createLoadBalancer(request -> request.name("settings-" + Long.toString(System.nanoTime(), 36))
                .type(LoadBalancerTypeEnum.NETWORK).subnets(A)).loadBalancers().getFirst().loadBalancerArn();
    }

    @AfterEach
    void delete() {
        try {
            elb.deleteLoadBalancer(request -> request.loadBalancerArn(arn));
        } finally {
            elb.close();
        }
    }

    @Test
    void theSettingsChangeWithTheSubnets() {
        SetSubnetsResponse changed = elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(A, B)
                .ipAddressType(IpAddressType.DUALSTACK)
                .enablePrefixForIpv6SourceNat(EnablePrefixForIpv6SourceNatEnum.ON));

        assertEquals(IpAddressType.DUALSTACK, changed.ipAddressType());
        assertEquals(EnablePrefixForIpv6SourceNatEnum.ON, changed.enablePrefixForIpv6SourceNat());
        assertHas(IpAddressType.DUALSTACK, EnablePrefixForIpv6SourceNatEnum.ON, A, B);

        elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(B));
        assertHas(IpAddressType.DUALSTACK, EnablePrefixForIpv6SourceNatEnum.ON, B);
    }

    @Test
    void aRefusedRequestChangesNeitherTheSettingsNorTheSubnets() {
        refused("InvalidConfigurationRequest", "The specified IP address type is not supported on load balancers"
                        + " with type 'network'.",
                () -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(A, B)
                        .ipAddressType(IpAddressType.DUALSTACK_WITHOUT_PUBLIC_IPV4)));
        refused("InvalidConfigurationRequest", "The specified IP address type is not supported on load balancers"
                        + " with type 'network'.",
                () -> elb.setIpAddressType(request -> request.loadBalancerArn(arn)
                        .ipAddressType(IpAddressType.DUALSTACK_WITHOUT_PUBLIC_IPV4)));
        refused("InvalidConfigurationRequest", "The IP address type must be dualstack to use an IPv6 prefix for"
                        + " source NAT.",
                () -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(A, B)
                        .enablePrefixForIpv6SourceNat(EnablePrefixForIpv6SourceNatEnum.ON)));
        assertEquals("SubnetNotFound", assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(A, "subnet-0123456789abcdef0")
                        .ipAddressType(IpAddressType.DUALSTACK))).awsErrorDetails().errorCode());

        assertHas(IpAddressType.IPV4, null, A);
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
