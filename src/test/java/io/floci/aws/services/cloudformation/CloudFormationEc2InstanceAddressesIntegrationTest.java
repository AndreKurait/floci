package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceIpv6Address;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstancePrivateIpAddress;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceStatus;

import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The network interfaces of a stack's {@code AWS::EC2::Instance} and the addresses of its primary one. */
@QuarkusTest
class CloudFormationEc2InstanceAddressesIntegrationTest {
    private static final String ACCOUNT = "555566668173";
    private static final Region REGION = Region.US_WEST_2;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private CloudFormationClient cfn;
    private String subnet;
    /** The network part of the subnet's IPv6 block. */
    private String ipv6;

    @BeforeEach
    void network() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
        cleanup.register(cfn::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.174.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String vpcBlock = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        ipv6 = vpcBlock.substring(0, vpcBlock.indexOf("::/56"));
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.174.0.0/24")
                .ipv6CidrBlock(ipv6 + "::/64")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
    }

    @Test
    void theDeclaredInterfaceGetsItsAddressesAndAChangeReplacesTheInstance() {
        String name = "cfn-instance-addresses";
        Stack created = create(name, """
                "NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "%s", "Ipv6AddressCount": 2,
                  "DeleteOnTermination": false, "PrivateIpAddresses": [
                    {"PrivateIpAddress": "10.174.0.21", "Primary": false},
                    {"PrivateIpAddress": "10.174.0.20", "Primary": true}]}]
                """.formatted(subnet));
        String first = CfnStackWaits.output(created, "InstanceId");
        InstanceNetworkInterface kept = primaryInterface(first);
        assertEquals("10.174.0.20", kept.privateIpAddress());
        assertEquals("10.174.0.20", CfnStackWaits.output(created, "PrivateIp"));
        assertEquals(List.of("10.174.0.20", "10.174.0.21"), ipv4(kept));
        assertEquals(2, ipv6(kept).size());
        assertFalse(kept.attachment().deleteOnTermination());
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request
                .networkInterfaceId(kept.networkInterfaceId())));

        String second = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name, template("""
                "NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "%s", "PrivateIpAddress": "10.174.0.30",
                  "SecondaryPrivateIpAddressCount": 2, "Ipv6Addresses": [{"Ipv6Address": "%s::30"}]}]
                """.formatted(subnet, ipv6)), "UPDATE_COMPLETE"), "InstanceId");
        assertNotEquals(first, second);
        InstanceNetworkInterface held = primaryInterface(second);
        assertEquals("10.174.0.30", held.privateIpAddress());
        assertEquals(3, ipv4(held).size());
        assertEquals(List.of(ipv6 + "::30"), ipv6(held));
        assertTrue(held.attachment().deleteOnTermination());
        // DeleteOnTermination false: the interface outlives the instance that was replaced.
        assertEquals(NetworkInterfaceStatus.AVAILABLE, ec2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(kept.networkInterfaceId())).networkInterfaces().getFirst().status());
    }

    @Test
    void everyDeclaredInterfaceIsAttachedAndAChangeOfOneReplacesTheInstance() {
        String name = "cfn-instance-interfaces";
        String existing = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(existing)));
        String interfaces = """
                "NetworkInterfaces": [
                  {"DeviceIndex": "1", "NetworkInterfaceId": "%s"},
                  {"DeviceIndex": "0", "SubnetId": "%s"},
                  {"DeviceIndex": "2", "SubnetId": "%s", "SecondaryPrivateIpAddressCount": %%d}]
                """.formatted(existing, subnet, subnet);
        String first = CfnStackWaits.output(create(name, interfaces.formatted(1)), "InstanceId");
        List<InstanceNetworkInterface> held = interfaces(first);
        assertEquals(List.of(0, 1, 2), held.stream().map(each -> each.attachment().deviceIndex()).toList());
        assertEquals(existing, held.get(1).networkInterfaceId());
        assertEquals(2, ipv4(held.get(2)).size());

        // The interface the new instance would take is still the old one's, so the update cannot replace it.
        CfnStackWaits.updateStack(cfn, name, template(interfaces.formatted(2)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(held.toString(), interfaces(first).toString());
        String second = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name, template("""
                "NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "%s"}, {"DeviceIndex": "2", "SubnetId": "%s"}]
                """.formatted(subnet, subnet)), "UPDATE_COMPLETE"), "InstanceId");
        assertNotEquals(first, second);
        assertEquals(2, interfaces(second).size());
        assertEquals(NetworkInterfaceStatus.AVAILABLE, ec2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(existing)).networkInterfaces().getFirst().status());
        String third = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name, template("""
                "NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "%s"}]
                """.formatted(subnet)), "UPDATE_COMPLETE"), "InstanceId");
        assertNotEquals(second, third);
        assertEquals(1, interfaces(third).size());
    }

    @Test
    void theInstancesOwnIpv6PropertiesReplaceTheSubnetsAutomaticAddress() {
        ec2.modifySubnetAttribute(request -> request.subnetId(subnet)
                .assignIpv6AddressOnCreation(value -> value.value(true)));

        assertEquals(1, ipv6(launched("cfn-instance-automatic", "\"SubnetId\": \"" + subnet + "\"")).size());
        assertEquals(2, ipv6(launched("cfn-instance-counted", "\"Ipv6AddressCount\": 2, \"SubnetId\": \"" + subnet
                + "\"")).size());
        assertEquals(List.of(ipv6 + "::40"), ipv6(launched("cfn-instance-named", """
                "SubnetId": "%s", "Ipv6Addresses": [{"Ipv6Address": "%s::40"}]
                """.formatted(subnet, ipv6))));
    }

    @Test
    void theNumbersOfItsLaunchTemplateApply() {
        String launchTemplate = ec2.createLaunchTemplate(request -> request.launchTemplateName("cfn-addresses")
                .launchTemplateData(data -> data.imageId("ami-12345678").instanceType(InstanceType.T3_SMALL)
                        .networkInterfaces(specification -> specification.deviceIndex(0).subnetId(subnet)
                                .secondaryPrivateIpAddressCount(1).ipv6AddressCount(1)))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(launchTemplate)));
        String template = "\"LaunchTemplate\": {\"LaunchTemplateId\": \"" + launchTemplate + "\", \"Version\": \"1\"}";

        InstanceNetworkInterface held = launched("cfn-instance-template", template);
        assertEquals(2, ipv4(held).size());
        assertEquals(1, ipv6(held).size());
        createRefused("cfn-instance-beside", template + ", \"Ipv6AddressCount\": 1",
                "Network interfaces and instance-level IPv6 addresses may not be specified on the same request");
    }

    @Test
    void theAddressesOfAStacksOwnLaunchTemplateApply() {
        String name = "cfn-template-addresses";
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        InstanceNetworkInterface held = primaryInterface(CfnStackWaits.output(CfnStackWaits.createStack(cfn, name, """
                {"Resources": {
                  "Template": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"LaunchTemplateData": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.small", "NetworkInterfaces": [
                      {"DeviceIndex": 0, "SubnetId": "%s", "Ipv6Addresses": [{"Ipv6Address": "%s::50"}],
                       "PrivateIpAddresses": [{"PrivateIpAddress": "10.174.0.50", "Primary": true},
                         {"PrivateIpAddress": "10.174.0.51", "Primary": false}]}]}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {"LaunchTemplate": {
                    "LaunchTemplateId": {"Ref": "Template"},
                    "Version": {"Fn::GetAtt": ["Template", "LatestVersionNumber"]}}}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """.formatted(subnet, ipv6), "CREATE_COMPLETE"), "InstanceId"));
        assertEquals("10.174.0.50", held.privateIpAddress());
        assertEquals(List.of("10.174.0.50", "10.174.0.51"), ipv4(held));
        assertEquals(List.of(ipv6 + "::50"), ipv6(held));
    }

    @Test
    void addressesTheInterfaceCannotHaveFailTheInstance() {
        createRefused("cfn-instance-both", """
                "PrivateIpAddress": "10.174.0.20", "NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "%s"}]
                """.formatted(subnet),
                "Network interfaces and an instance-level private IP address may not be specified on the same request");
        createRefused("cfn-instance-outside", """
                "NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "%s", "PrivateIpAddresses": [
                  {"PrivateIpAddress": "10.175.0.20", "Primary": false}]}]
                """.formatted(subnet), "10.175.0.20");
        assertTrue(ec2.describeNetworkInterfaces(request -> request.filters(filter -> filter.name("subnet-id")
                .values(subnet))).networkInterfaces().isEmpty());
    }

    private void createRefused(String name, String properties, String reason) {
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        CfnStackWaits.createStack(cfn, name, template(properties), "ROLLBACK_COMPLETE");
        String given = cfn.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .filter(event -> "CREATE_FAILED".equals(event.resourceStatusAsString())
                        && "Server".equals(event.logicalResourceId())).findFirst().orElseThrow().resourceStatusReason();
        assertTrue(given.contains(reason), given);
    }

    private Stack create(String name, String properties) {
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        return CfnStackWaits.createStack(cfn, name, template(properties), "CREATE_COMPLETE");
    }

    private InstanceNetworkInterface launched(String name, String properties) {
        return primaryInterface(CfnStackWaits.output(create(name, properties), "InstanceId"));
    }

    private static String template(String properties) {
        return """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                  "ImageId": "ami-12345678", "InstanceType": "t3.small", %s}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}},
                  "PrivateIp": {"Value": {"Fn::GetAtt": ["Server", "PrivateIp"]}}}}
                """.formatted(properties);
    }

    private InstanceNetworkInterface primaryInterface(String instance) {
        return interfaces(instance).getFirst();
    }

    private List<InstanceNetworkInterface> interfaces(String instance) {
        return ec2.describeInstances(request -> request.instanceIds(instance)).reservations().getFirst().instances()
                .getFirst().networkInterfaces().stream()
                .sorted(Comparator.comparing(each -> each.attachment().deviceIndex())).toList();
    }

    private static List<String> ipv4(InstanceNetworkInterface held) {
        return held.privateIpAddresses().stream().map(InstancePrivateIpAddress::privateIpAddress).toList();
    }

    private static List<String> ipv6(InstanceNetworkInterface held) {
        return held.ipv6Addresses().stream().map(InstanceIpv6Address::ipv6Address).toList();
    }
}
