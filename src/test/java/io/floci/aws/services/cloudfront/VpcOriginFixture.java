package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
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

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

/**
 * A VPC with two subnets and a security group that admits TCP from everywhere, so CloudFront too, and the internal load
 * balancers of it that VPC origins name.
 */
final class VpcOriginFixture {

    static final Region REGION = Region.US_WEST_2;

    private final String account;
    private final URI endpoint;
    private final PartitionCleanup cleanup;
    final String vpcId;
    final String securityGroupId;
    private final List<String> subnetIds;
    private String internetGatewayId;

    VpcOriginFixture(String account, URI endpoint, PartitionCleanup cleanup) {
        this.account = account;
        this.endpoint = endpoint;
        this.cleanup = cleanup;
        try (Ec2Client ec2 = ec2()) {
            vpcId = ec2.createVpc(request -> request.cidrBlock("10.77.0.0/16")).vpc().vpcId();
            cleaned(each -> each.deleteVpc(request -> request.vpcId(vpcId)));
            subnetIds = List.of(subnet(ec2, "a", "10.77.1.0/24"), subnet(ec2, "b", "10.77.2.0/24"));
            securityGroupId = ec2.createSecurityGroup(request -> request.vpcId(vpcId).groupName("internal")
                    .description("internal")).groupId();
            cleaned(each -> each.deleteSecurityGroup(request -> request.groupId(securityGroupId)));
            ec2.authorizeSecurityGroupIngress(request -> request.groupId(securityGroupId).ipPermissions(
                    IpPermission.builder().ipProtocol("tcp").fromPort(0).toPort(65535)
                            .ipRanges(range -> range.cidrIp("0.0.0.0/0")).build()));
        }
    }

    private String subnet(Ec2Client ec2, String zone, String cidrBlock) {
        String id = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock(cidrBlock)
                .availabilityZone(REGION.id() + zone)).subnet().subnetId();
        cleaned(each -> each.deleteSubnet(request -> request.subnetId(id)));
        return id;
    }

    VpcOriginFixture withInternetGateway() {
        try (Ec2Client ec2 = ec2()) {
            internetGatewayId = ec2.createInternetGateway(request -> { }).internetGateway().internetGatewayId();
            cleaned(each -> each.deleteInternetGateway(request -> request.internetGatewayId(internetGatewayId)));
            ec2.attachInternetGateway(request -> request.internetGatewayId(internetGatewayId).vpcId(vpcId));
            cleaned(each -> each.detachInternetGateway(request -> request.internetGatewayId(internetGatewayId)
                    .vpcId(vpcId)));
        }
        return this;
    }

    LoadBalancer loadBalancer(String name, LoadBalancerTypeEnum type, String... groups) {
        try (ElasticLoadBalancingV2Client balancers = loadBalancers()) {
            LoadBalancer balancer = balancers.createLoadBalancer(request -> request.name(name).type(type)
                    .scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnetIds)
                    .securityGroups(groups)).loadBalancers().getFirst();
            cleanup.register(() -> {
                try (ElasticLoadBalancingV2Client each = loadBalancers()) {
                    each.deleteLoadBalancer(request -> request.loadBalancerArn(balancer.loadBalancerArn()));
                }
            });
            return balancer;
        }
    }

    LoadBalancer loadBalancer(String name) {
        return loadBalancer(name, LoadBalancerTypeEnum.APPLICATION, securityGroupId);
    }

    /** The security groups of the VPC by the name CloudFront gives its own. */
    List<SecurityGroup> serviceGroups() {
        try (Ec2Client ec2 = ec2()) {
            return ec2.describeSecurityGroups(request -> request.filters(
                    Filter.builder().name("vpc-id").values(vpcId).build(),
                    Filter.builder().name("group-name").values("CloudFront-VPCOrigins-Service-SG").build()))
                    .securityGroups();
        }
    }

    static VpcOriginEndpointConfig endpointConfig(String name, String arn) {
        return VpcOriginEndpointConfig.builder().name(name).arn(arn).httpPort(80).httpsPort(443)
                .originProtocolPolicy("http-only").build();
    }

    Ec2Client ec2() {
        return AwsTestClients.create(Ec2Client.builder(), account, REGION, endpoint);
    }

    ElasticLoadBalancingV2Client loadBalancers() {
        return AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account, REGION, endpoint);
    }

    private void cleaned(Consumer<Ec2Client> removal) {
        cleanup.register(() -> {
            try (Ec2Client ec2 = ec2()) {
                removal.accept(ec2);
            }
        });
    }
}
