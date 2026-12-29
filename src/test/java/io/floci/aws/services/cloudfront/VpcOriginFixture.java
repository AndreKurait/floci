package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.TestAccount;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginEndpointConfig;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;

import java.util.List;

/**
 * A VPC with two subnets and a security group that admits TCP from everywhere, so CloudFront too, and the internal load
 * balancers of it that VPC origins name.
 */
final class VpcOriginFixture {

    static final Region REGION = Region.US_WEST_2;

    private final Ec2Client ec2;
    private final ElasticLoadBalancingV2Client balancers;
    final String vpcId;
    final String securityGroupId;
    private final List<String> subnetIds;

    VpcOriginFixture(TestAccount account) {
        ec2 = account.client(Ec2Client.builder(), REGION);
        balancers = account.client(ElasticLoadBalancingV2Client.builder(), REGION);
        vpcId = ec2.createVpc(request -> request.cidrBlock("10.77.0.0/16")).vpc().vpcId();
        subnetIds = List.of(subnet("a", "10.77.1.0/24"), subnet("b", "10.77.2.0/24"));
        securityGroupId = ec2.createSecurityGroup(request -> request.vpcId(vpcId).groupName("internal")
                .description("internal")).groupId();
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(securityGroupId).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(0).toPort(65535)
                        .ipRanges(range -> range.cidrIp("0.0.0.0/0")).build()));
    }

    private String subnet(String zone, String cidrBlock) {
        return ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock(cidrBlock)
                .availabilityZone(REGION.id() + zone)).subnet().subnetId();
    }

    VpcOriginFixture withInternetGateway() {
        String internetGatewayId = ec2.createInternetGateway(request -> { }).internetGateway().internetGatewayId();
        ec2.attachInternetGateway(request -> request.internetGatewayId(internetGatewayId).vpcId(vpcId));
        return this;
    }

    LoadBalancer loadBalancer(String name, LoadBalancerTypeEnum type, String... groups) {
        return balancers.createLoadBalancer(request -> request.name(name).type(type)
                .scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnetIds)
                .securityGroups(groups)).loadBalancers().getFirst();
    }

    LoadBalancer loadBalancer(String name) {
        return loadBalancer(name, LoadBalancerTypeEnum.APPLICATION, securityGroupId);
    }

    /** The security groups of the VPC by the name CloudFront gives its own. */
    List<SecurityGroup> serviceGroups() {
        return ec2.describeSecurityGroups(request -> request.filters(
                Filter.builder().name("vpc-id").values(vpcId).build(),
                Filter.builder().name("group-name").values("CloudFront-VPCOrigins-Service-SG").build()))
                .securityGroups();
    }

    static VpcOriginEndpointConfig endpointConfig(String name, String arn) {
        return VpcOriginEndpointConfig.builder().name(name).arn(arn).httpPort(80).httpsPort(443)
                .originProtocolPolicy("http-only").build();
    }

    Ec2Client ec2() {
        return ec2;
    }

    ElasticLoadBalancingV2Client loadBalancers() {
        return balancers;
    }
}
