package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AutoAcceptSharedAttachmentsValue;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ec2.model.ManagedPrefixList;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.ServiceConfiguration;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.TransitGateway;
import software.amazon.awssdk.services.ec2.model.VpcAttributeName;
import software.amazon.awssdk.services.ec2.model.VpcEndpoint;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;

import java.util.List;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * As {@link CloudFormationUnchangedSettingsIamIntegrationTest}, for the types of Amazon EC2: an update asks for what it
 * changes, and leaves the rest as it finds it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUnchangedNetworkSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TAGS = ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]";

    private Ec2Client ec2;
    private String vpc;
    private String subnet;

    @BeforeEach
    void aNetworkOutsideTheStack() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId();
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.9.1.0/24")
                .availabilityZone("us-east-1a")).subnet().subnetId();
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void anInstanceKeepsTheSettingsThatAnUpdateLeaves() {
        String inside = group("inside");
        String outside = group("outside");
        String template = resource("AWS::EC2::Instance", """
                "ImageId":"ami-12345678","InstanceType":"t3.micro","SubnetId":"%s","SecurityGroupIds":["%s"],
                "DisableApiTermination":true,"SourceDestCheck":true,"Monitoring":false,
                "MetadataOptions":{"HttpTokens":"optional"},"UserData":"Zmlyc3Q="%s"""
                .formatted(subnet, inside, TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String id = instance().instanceId();
        ec2.modifyInstanceAttribute(request -> request.instanceId(id).groups(outside));
        ec2.modifyInstanceAttribute(request -> request.instanceId(id).disableApiTermination(value ->
                value.value(false)));
        ec2.modifyInstanceAttribute(request -> request.instanceId(id).sourceDestCheck(value -> value.value(false)));
        ec2.modifyInstanceMetadataOptions(request -> request.instanceId(id).httpTokens("required"));
        ec2.stopInstances(request -> request.instanceIds(id));
        ec2.waiter().waitUntilInstanceStopped(request -> request.instanceIds(id));
        ec2.modifyInstanceAttribute(request -> request.instanceId(id).userData(value ->
                value.value(SdkBytes.fromUtf8String("outside"))));

        assertKept(template, () -> List.of(instance().securityGroups(), instance().sourceDestCheck(),
                instance().metadataOptions().httpTokensAsString(),
                ec2.describeInstanceAttribute(request -> request.instanceId(id)
                        .attribute(InstanceAttributeName.DISABLE_API_TERMINATION)).disableApiTermination(),
                ec2.describeInstanceAttribute(request -> request.instanceId(id)
                        .attribute(InstanceAttributeName.USER_DATA)).userData()),
                "\"Monitoring\":false", "\"Monitoring\":true", "ec2:MonitorInstances");
        assertEquals("enabled", instance().monitoring().stateAsString());
    }

    @Test
    void aVpcKeepsTheAttributeThatAnUpdateLeaves() {
        String template = resource("AWS::EC2::VPC",
                "\"CidrBlock\":\"10.77.0.0/16\",\"EnableDnsSupport\":true,\"EnableDnsHostnames\":false" + TAGS);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String id = ec2.describeVpcs(request -> request.filters(filter -> filter.name("cidr")
                .values("10.77.0.0/16"))).vpcs().getFirst().vpcId();
        ec2.modifyVpcAttribute(request -> request.vpcId(id).enableDnsHostnames(value -> value.value(true)));

        assertTagsAlone(template, () -> List.of(ec2.describeVpcAttribute(request -> request.vpcId(id)
                .attribute(VpcAttributeName.ENABLE_DNS_HOSTNAMES)).enableDnsHostnames()));
    }

    @Test
    void aSubnetKeepsTheSettingsThatAnUpdateLeaves() {
        String template = resource("AWS::EC2::Subnet", """
                "VpcId":"%s","CidrBlock":"10.9.7.0/24","MapPublicIpOnLaunch":false,"EnableDns64":false,
                "PrivateDnsNameOptionsOnLaunch":{"HostnameType":"ip-name"}%s""".formatted(vpc, TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<Subnet> made = () -> ec2.describeSubnets(request -> request.filters(filter ->
                filter.name("cidr-block").values("10.9.7.0/24"), filter -> filter.name("vpc-id").values(vpc)))
                .subnets().getFirst();
        String id = made.get().subnetId();
        ec2.modifySubnetAttribute(request -> request.subnetId(id).mapPublicIpOnLaunch(value -> value.value(true)));
        ec2.modifySubnetAttribute(request -> request.subnetId(id)
                .privateDnsHostnameTypeOnLaunch("resource-name"));

        assertKept(template, () -> List.of(made.get().mapPublicIpOnLaunch(),
                made.get().privateDnsNameOptionsOnLaunch().hostnameTypeAsString()),
                "\"EnableDns64\":false", "\"EnableDns64\":true", "ec2:ModifySubnetAttribute");
        assertEquals(true, made.get().enableDns64());
    }

    @Test
    void anEndpointKeepsThePolicyThatAnUpdateLeaves() {
        String template = resource("AWS::EC2::VPCEndpoint", """
                "VpcId":"%s","ServiceName":"com.amazonaws.us-east-1.s3","VpcEndpointType":"Gateway",
                "RouteTableIds":[],"PolicyDocument":%s%s""".formatted(vpc, policy("s3:*"), TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<VpcEndpoint> made = () -> ec2.describeVpcEndpoints(request -> request.filters(filter ->
                filter.name("vpc-id").values(vpc))).vpcEndpoints().getFirst();
        String id = made.get().vpcEndpointId();
        ec2.modifyVpcEndpoint(request -> request.vpcEndpointId(id).policyDocument(policy("s3:GetObject")));
        String table = ec2.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();

        assertKept(template, () -> List.of(made.get().policyDocument()),
                "\"RouteTableIds\":[]", "\"RouteTableIds\":[\"" + table + "\"]", "ec2:ModifyVpcEndpoint");
        assertEquals(List.of(table), made.get().routeTableIds());
    }

    @Test
    void anEndpointServiceKeepsTheSettingsThatAnUpdateLeaves() {
        String balancer;
        try (ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account,
                Region.US_EAST_1, baseUri)) {
            balancer = elb.createLoadBalancer(request -> request.name("kept-" + suffix)
                    .type(LoadBalancerTypeEnum.NETWORK).scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnet))
                    .loadBalancers().getFirst().loadBalancerArn();
        }
        String template = resource("AWS::EC2::VPCEndpointService", """
                "NetworkLoadBalancerArns":["%s"],"AcceptanceRequired":false,"SupportedIpAddressTypes":["ipv4"]%s"""
                .formatted(balancer, TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<ServiceConfiguration> made = () -> ec2.describeVpcEndpointServiceConfigurations()
                .serviceConfigurations().getFirst();
        ec2.modifyVpcEndpointServiceConfiguration(request -> request.serviceId(made.get().serviceId())
                .acceptanceRequired(true));

        assertTagsAlone(template, () -> List.of(made.get().acceptanceRequired()));
    }

    @Test
    void anInterfaceKeepsTheSettingsThatAnUpdateLeaves() {
        String template = resource("AWS::EC2::NetworkInterface", """
                "SubnetId":"%s","GroupSet":["%s"],"Description":"first","SourceDestCheck":true,
                "SecondaryPrivateIpAddressCount":1%s"""
                .formatted(subnet, group("inside"), TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<NetworkInterface> made = () -> ec2.describeNetworkInterfaces(request -> request.filters(filter ->
                filter.name("subnet-id").values(subnet))).networkInterfaces().getFirst();
        String id = made.get().networkInterfaceId();
        String outside = group("outside");
        ec2.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(id).groups(outside));
        ec2.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(id).sourceDestCheck(value ->
                value.value(false)));
        ec2.assignPrivateIpAddresses(request -> request.networkInterfaceId(id).secondaryPrivateIpAddressCount(1));

        assertKept(template, () -> List.of(made.get().groups(), made.get().sourceDestCheck(),
                        made.get().privateIpAddresses()),
                "\"first\"", "\"second\"", "ec2:ModifyNetworkInterfaceAttribute");
        assertEquals("second", made.get().description());
    }

    /** Checked against the whole template: the addresses it named before are no part of what the update changes. */
    @Test
    void anInterfaceNamesItsAddressesOrTheirNumber() {
        String dual = ec2.createVpc(request -> request.cidrBlock("10.8.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        String prefix = ec2.describeVpcs(request -> request.vpcIds(dual)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock().replace("::/56", "::");
        String place = ec2.createSubnet(request -> request.vpcId(dual).cidrBlock("10.8.1.0/24")
                .ipv6CidrBlock(prefix + "/64")).subnet().subnetId();
        String template = resource("AWS::EC2::NetworkInterface", """
                "SubnetId":"%s","Ipv6Addresses":[{"Ipv6Address":"%s10"}]""".formatted(place, prefix));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");

        deploy("UpdateStack", root, template.replace("\"Ipv6Addresses\"", "\"Ipv6AddressCount\":2,\"Ipv6Addresses\""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("Specify either Ipv6Addresses or Ipv6AddressCount, not both"));
        assertEquals(1, ec2.describeNetworkInterfaces(request -> request.filters(filter -> filter.name("subnet-id")
                .values(place))).networkInterfaces().getFirst().ipv6Addresses().size());
    }

    @Test
    void aPrefixListKeepsTheEntriesThatAnUpdateLeaves() {
        String template = resource("AWS::EC2::PrefixList", """
                "PrefixListName":"first-%1$s","AddressFamily":"IPv4","MaxEntries":5,
                "Entries":[{"Cidr":"10.1.0.0/16"}]%2$s""".formatted(suffix, TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<ManagedPrefixList> made = () -> ec2.describeManagedPrefixLists(request -> request.filters(filter ->
                filter.name("owner-id").values(account))).prefixLists().getFirst();
        String id = made.get().prefixListId();
        ec2.modifyManagedPrefixList(request -> request.prefixListId(id).currentVersion(1L)
                .addEntries(entry -> entry.cidr("10.2.0.0/16")).removeEntries(entry -> entry.cidr("10.1.0.0/16")));

        assertKept(template, () -> List.of(ec2.getManagedPrefixListEntries(request -> request.prefixListId(id))
                .entries()), "first-", "second-", "ec2:ModifyManagedPrefixList");
        assertEquals("second-" + suffix, made.get().prefixListName());
    }

    @Test
    void aTransitGatewayKeepsTheOptionsThatAnUpdateLeaves() {
        String template = resource("AWS::EC2::TransitGateway", """
                "Description":"first","AutoAcceptSharedAttachments":"enable"%s""".formatted(TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<TransitGateway> made = () -> ec2.describeTransitGateways().transitGateways().getFirst();
        ec2.modifyTransitGateway(request -> request.transitGatewayId(made.get().transitGatewayId())
                .options(options -> options.autoAcceptSharedAttachments(AutoAcceptSharedAttachmentsValue.DISABLE)));

        assertKept(template, () -> List.of(made.get().options().autoAcceptSharedAttachmentsAsString()),
                "\"first\"", "\"second\"", "ec2:ModifyTransitGateway");
        assertEquals("second", made.get().description());
    }

    @Test
    void anIpamPoolKeepsTheRulesThatAnUpdateLeaves() {
        String scope = ec2.createIpam(request -> request.operatingRegions(region -> region.regionName("us-east-1")))
                .ipam().privateDefaultScopeId();
        String template = resource("AWS::EC2::IPAMPool", """
                "IpamScopeId":"%s","AddressFamily":"ipv4","Description":"first","AllocationMinNetmaskLength":20%s"""
                .formatted(scope, TAGS));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Supplier<IpamPool> made = () -> ec2.describeIpamPools(request -> { }).ipamPools().getFirst();
        ec2.modifyIpamPool(request -> request.ipamPoolId(made.get().ipamPoolId()).allocationMinNetmaskLength(24));

        assertKept(template, () -> List.of(made.get().allocationMinNetmaskLength()),
                "\"first\"", "\"second\"", "ec2:ModifyIpamPool");
        assertEquals("second", made.get().description());
    }

    /** An update of the tags, then one that puts {@code changed} for {@code given}, by who may do just that. */
    private void assertKept(String template, Supplier<List<Object>> settings, String given, String changed,
                            String action) {
        List<Object> outside = assertTagsAlone(template, settings);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(action)),
                template.replace("\"red\"", "\"blue\"").replace(given, changed), "UPDATE_COMPLETE");
        assertEquals(outside, settings.get());
    }

    private List<Object> assertTagsAlone(String template, Supplier<List<Object>> settings) {
        List<Object> outside = settings.get();
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ec2:CreateTags", "ec2:DeleteTags")),
                template.replace("\"red\"", "\"blue\""), "UPDATE_COMPLETE");
        assertEquals(outside, settings.get());
        return outside;
    }

    private Instance instance() {
        return ec2.describeInstances().reservations().stream().flatMap(each -> each.instances().stream())
                .findFirst().orElseThrow();
    }

    private String group(String name) {
        return ec2.createSecurityGroup(request -> request.groupName(name + "-" + suffix).description(name).vpcId(vpc))
                .groupId();
    }

    private static String policy(String action) {
        return ("{'Version':'2012-10-17','Statement':[{'Effect':'Allow','Principal':'*','Resource':'*','Action':'"
                + action + "'}]}").replace('\'', '"');
    }
}
