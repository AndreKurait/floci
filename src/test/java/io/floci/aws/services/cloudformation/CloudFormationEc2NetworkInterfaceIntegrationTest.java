package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Change;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Ipv4PrefixSpecification;
import software.amazon.awssdk.services.ec2.model.Ipv6PrefixSpecification;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceIpv6Address;
import software.amazon.awssdk.services.ec2.model.NetworkInterfacePrivateIpAddress;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::EC2::NetworkInterface} and its attachment to an instance through the AWS SDK. */
@QuarkusTest
class CloudFormationEc2NetworkInterfaceIntegrationTest {

    private static final String BEFORE = privateAddresses("10.0.1.21", "10.0.1.22") + "\"Description\":\"before\",\"SourceDestCheck\":false,"
            + "\"GroupSet\":[{\"Ref\":\"One\"}],\"Ipv6Addresses\":[" + ipv6("::10") + "," + ipv6("::11")
            + "],\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"},"
            + "{\"Key\":\"dropped\",\"Value\":\"x\"}]";
    private static final String AFTER = privateAddresses("10.0.1.22", "10.0.1.23") + "\"Description\":\"after\",\"GroupSet\":[{\"Ref\":\"Two\"}],"
            + "\"Ipv6Addresses\":[" + ipv6("::11") + "," + ipv6("::0:12") + "],"
            + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";

    private final String stackName = "cfn-eni-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private boolean stackLive = true;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        try {
            if (stackLive) {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void anInterfaceIsMadeChangedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template(BEFORE, ""), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Id");
        assertBefore(stack, networkInterface(id));
        assertEquals(id, CfnStackWaits.output(stack, "Attribute"));
        assertEquals(networkInterface(id).vpcId(), CfnStackWaits.output(stack, "VpcId"));
        assertEquals("10.0.1.20", CfnStackWaits.output(stack, "Primary"));
        assertEquals("10.0.1.21,10.0.1.22", CfnStackWaits.output(stack, "Secondary"));

        CfnStackWaits.updateStack(cfn, stackName, template(AFTER, CfnStackWaits.failingResourceAfter("Port")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(stack, networkInterface(id));

        Stack changed = CfnStackWaits.updateStack(cfn, stackName, template(AFTER, ""), "UPDATE_COMPLETE");
        assertEquals("10.0.1.22,10.0.1.23", CfnStackWaits.output(changed, "Secondary"));
        NetworkInterface updated = networkInterface(id);
        assertEquals(List.of("10.0.1.20", "10.0.1.22", "10.0.1.23"), ipv4(updated));
        assertEquals("after", updated.description());
        assertTrue(updated.sourceDestCheck());
        assertEquals(List.of(CfnStackWaits.output(stack, "Two")), groups(updated));
        assertEquals(List.of("::11", "::12"), ipv6(updated));
        assertEquals(Map.of("stage", "new"), tags(updated));

        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;
        assertEquals("InvalidNetworkInterfaceID.NotFound",
                assertThrows(Ec2Exception.class, () -> networkInterface(id)).awsErrorDetails().errorCode());
    }

    @Test
    void theNumberOfSecondaryAddressesChangesAndAnotherPrimaryReplacesTheInterface() {
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template(counted(1), ""),
                "CREATE_COMPLETE"), "Id");
        List<String> first = ipv4(networkInterface(id));
        assertEquals(2, first.size());

        CfnStackWaits.updateStack(cfn, stackName, template(counted(3), CfnStackWaits.failingResourceAfter("Port")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, ipv4(networkInterface(id)));
        CfnStackWaits.updateStack(cfn, stackName, template(counted(3), ""), "UPDATE_COMPLETE");
        List<String> more = ipv4(networkInterface(id));
        assertEquals(4, more.size());
        assertEquals(first, more.subList(0, 2));
        CfnStackWaits.updateStack(cfn, stackName, template(counted(2), ""), "UPDATE_COMPLETE");
        assertEquals(more.subList(0, 3), ipv4(networkInterface(id)));

        String listed = "\"PrivateIpAddresses\":[{\"PrivateIpAddress\":\"10.0.1.40\",\"Primary\":true},"
                + "{\"PrivateIpAddress\":\"10.0.1.41\",\"Primary\":false}]";
        CfnStackWaits.updateStack(cfn, stackName, template(listed, CfnStackWaits.failingResourceAfter("Port")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(more.subList(0, 3), ipv4(networkInterface(id)));
        assertEquals(1, interfacesOf(networkInterface(id).subnetId()));
        assertEquals("Conditional", replacement(template(listed, "")));
        String second = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName, template(listed, ""),
                "UPDATE_COMPLETE"), "Id");
        assertNotEquals(id, second);
        assertEquals(List.of("10.0.1.40", "10.0.1.41"), ipv4(networkInterface(second)));
        assertThrows(Ec2Exception.class, () -> networkInterface(id));
        assertEquals("True", replacement(template(listed.replace("1.40", "1.42"), "")));
        assertEquals("False", replacement(template(listed.replace("1.41", "1.43"), "")));

        String third = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName, template(
                "\"PrivateIpAddress\":\"10.0.1.30\"", ""), "UPDATE_COMPLETE"), "Id");
        assertNotEquals(second, third);
        assertEquals("10.0.1.30", networkInterface(third).privateIpAddress());
        assertThrows(Ec2Exception.class, () -> networkInterface(second));
    }

    private int interfacesOf(String subnetId) {
        return ec2.describeNetworkInterfaces(request -> request.filters(filter -> filter.name("subnet-id")
                .values(subnetId))).networkInterfaces().size();
    }

    /** What a change set to {@code template} says of the interface. */
    private String replacement(String template) {
        String id = cfn.createChangeSet(request -> request.stackName(stackName)
                .changeSetName("preview-" + UUID.randomUUID()).templateBody(template)).id();
        cfn.waiter().waitUntilChangeSetCreateComplete(request -> request.changeSetName(id));
        return cfn.describeChangeSet(request -> request.changeSetName(id)).changes().stream()
                .map(Change::resourceChange).filter(change -> "Port".equals(change.logicalResourceId()))
                .findFirst().orElseThrow().replacementAsString();
    }

    @Test
    void thePrefixesOfAnInterfaceChangeInPlace() {
        String before = ipv4Prefixes("10.0.1.64/28", "10.0.1.80/28") + ",\"Ipv6PrefixCount\":2";
        String after = ipv4Prefixes("10.0.1.80/28", "10.0.1.112/28") + ",\"Ipv6PrefixCount\":1";
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template(before, ""),
                "CREATE_COMPLETE"), "Id");
        NetworkInterface made = networkInterface(id);
        assertEquals(List.of("10.0.1.64/28", "10.0.1.80/28"), ipv4Prefixes(made));
        assertEquals(2, ipv6Prefixes(made).size());

        CfnStackWaits.updateStack(cfn, stackName, template(after, CfnStackWaits.failingResourceAfter("Port")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(ipv4Prefixes(made), ipv4Prefixes(networkInterface(id)));
        assertEquals(ipv6Prefixes(made), ipv6Prefixes(networkInterface(id)));
        CfnStackWaits.updateStack(cfn, stackName, template(after, ""), "UPDATE_COMPLETE");
        assertEquals(List.of("10.0.1.112/28", "10.0.1.80/28"), ipv4Prefixes(networkInterface(id)));
        assertEquals(ipv6Prefixes(made).subList(0, 1), ipv6Prefixes(networkInterface(id)));

        CfnStackWaits.updateStack(cfn, stackName, template("""
                "Ipv4PrefixCount": 3, "Ipv6Prefixes": [{"Ipv6Prefix": {"Fn::Select": [5, {"Fn::Cidr": [
                  {"Fn::Select": [0, {"Fn::Cidr": [{"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]},
                    4, "64"]}]}, 6, "48"]}]}}]""", ""), "UPDATE_COMPLETE");
        List<String> counted = ipv4Prefixes(networkInterface(id));
        assertEquals(3, counted.size());
        assertTrue(counted.containsAll(List.of("10.0.1.80/28", "10.0.1.112/28")));
        List<String> named = ipv6Prefixes(networkInterface(id));
        assertEquals(1, named.size());
        assertThat(named.getFirst(), containsString(":5::/80"));

        // A property the template drops leaves the prefixes.
        CfnStackWaits.updateStack(cfn, stackName, template("\"Description\":\"plain\"", ""), "UPDATE_COMPLETE");
        assertEquals(counted, ipv4Prefixes(networkInterface(id)));
        assertEquals(named, ipv6Prefixes(networkInterface(id)));
    }

    @Test
    void anInterfaceOfAStackGetsAPrimaryIpv6AddressAndKeepsIt() {
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName,
                template("\"Description\":\"plain\"", ""), "CREATE_COMPLETE"), "Id");
        String enabled = "\"Ipv6AddressCount\":2,\"EnablePrimaryIpv6\":true";
        CfnStackWaits.updateStack(cfn, stackName, template(enabled, CfnStackWaits.failingResourceAfter("Port")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(), networkInterface(id).ipv6Addresses());

        String published = "\"Outputs\": {\"PrimaryIpv6\": {\"Value\": {\"Fn::GetAtt\": [\"Port\","
                + "\"PrimaryIpv6Address\"]}},";
        Stack changed = CfnStackWaits.updateStack(cfn, stackName, template(enabled, "").replace("\"Outputs\": {",
                published), "UPDATE_COMPLETE");
        List<NetworkInterfaceIpv6Address> held = networkInterface(id).ipv6Addresses();
        assertEquals(List.of(true, false), held.stream().map(NetworkInterfaceIpv6Address::isPrimaryIpv6).toList());
        assertEquals(held.getFirst().ipv6Address(), CfnStackWaits.output(changed, "PrimaryIpv6"));

        CfnStackWaits.updateStack(cfn, stackName, template("\"Description\":\"plain\"", ""), "UPDATE_COMPLETE");
        assertEquals(held.toString(), networkInterface(id).ipv6Addresses().toString());
        String without = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                template(enabled.replace("true", "false"), ""), "UPDATE_COMPLETE"), "Id");
        assertNotEquals(id, without);
        assertEquals(List.of(false, false), networkInterface(without).ipv6Addresses().stream()
                .map(NetworkInterfaceIpv6Address::isPrimaryIpv6).toList());

        CfnStackWaits.deleteStack(cfn, stackName);
        Stack made = CfnStackWaits.createStack(cfn, stackName, template(enabled, "").replace("\"Outputs\": {",
                published), "CREATE_COMPLETE");
        assertEquals(networkInterface(CfnStackWaits.output(made, "Id")).ipv6Addresses().getFirst().ipv6Address(),
                CfnStackWaits.output(made, "PrimaryIpv6"));
    }

    @Test
    void anInterfaceIsAttachedAndItsTerminationSettingChanges() {
        String attached = template("\"Description\":\"second\"", """
                ,
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {"ImageId": "ami-12345678",
                    "InstanceType": "t3.micro", "SubnetId": {"Ref": "Subnet"}}},
                  "Plug": {"Type": "AWS::EC2::NetworkInterfaceAttachment", "Properties": {"DeviceIndex": "1",
                    "InstanceId": {"Ref": "Server"}, "NetworkInterfaceId": {"Ref": "Port"}%s}}""");
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, attached.formatted(""),
                "CREATE_COMPLETE"), "Id");
        String attachmentId = networkInterface(id).attachment().attachmentId();
        assertEquals(1, networkInterface(id).attachment().deviceIndex());
        assertTrue(networkInterface(id).attachment().deleteOnTermination());
        String kept = attached.formatted(", \"DeleteOnTermination\": false");

        CfnStackWaits.updateStack(cfn, stackName, kept.replace("},\"Outputs\"",
                CfnStackWaits.failingResourceAfter("Plug") + "},\"Outputs\""), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(networkInterface(id).attachment().deleteOnTermination());

        CfnStackWaits.updateStack(cfn, stackName, kept, "UPDATE_COMPLETE");
        assertEquals(attachmentId, networkInterface(id).attachment().attachmentId());
        assertFalse(networkInterface(id).attachment().deleteOnTermination());

        CfnStackWaits.updateStack(cfn, stackName, template("\"Description\":\"second\"", ""), "UPDATE_COMPLETE");
        assertEquals("available", networkInterface(id).statusAsString());
    }

    private static void assertBefore(Stack stack, NetworkInterface held) {
        assertEquals("before", held.description());
        assertFalse(held.sourceDestCheck());
        assertEquals(List.of(CfnStackWaits.output(stack, "One")), groups(held));
        assertEquals(List.of("10.0.1.20", "10.0.1.21", "10.0.1.22"), ipv4(held).stream().sorted().toList());
        assertEquals(List.of("::10", "::11"), ipv6(held));
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(held));
    }

    private static String template(String properties, String more) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                  "Block": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "AmazonProvidedIpv6CidrBlock": true}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "DependsOn": "Block", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.0.1.0/24", "Ipv6CidrBlock": {"Fn::Select": [0, {"Fn::Cidr": [
                      {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 4, "64"]}]}}},
                  "One": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "one"}},
                  "Two": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "two"}},
                  "Port": {"Type": "AWS::EC2::NetworkInterface", "Properties": {"SubnetId": {"Ref": "Subnet"}, """
                + properties + "}}" + more + """
                },"Outputs": {
                  "Id": {"Value": {"Ref": "Port"}},
                  "Attribute": {"Value": {"Fn::GetAtt": ["Port", "Id"]}},
                  "VpcId": {"Value": {"Fn::GetAtt": ["Port", "VpcId"]}},
                  "Primary": {"Value": {"Fn::GetAtt": ["Port", "PrimaryPrivateIpAddress"]}},
                  "Secondary": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Port", "SecondaryPrivateIpAddresses"]}]}},
                  "One": {"Value": {"Fn::GetAtt": ["One", "GroupId"]}},
                  "Two": {"Value": {"Fn::GetAtt": ["Two", "GroupId"]}}}}""";
    }

    private static String privateAddresses(String... secondaries) {
        return "\"PrivateIpAddresses\":[{\"PrivateIpAddress\":\"10.0.1.20\",\"Primary\":true}"
                + Stream.of(secondaries).map(",{\"PrivateIpAddress\":\"%s\"}"::formatted)
                        .collect(Collectors.joining()) + "],";
    }

    private static String ipv4Prefixes(String... prefixes) {
        return "\"Ipv4Prefixes\":" + Stream.of(prefixes).map("{\"Ipv4Prefix\":\"%s\"}"::formatted)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String counted(int secondaries) {
        return "\"SecondaryPrivateIpAddressCount\":" + secondaries;
    }

    private NetworkInterface networkInterface(String id) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(id)).networkInterfaces().getFirst();
    }

    private static List<String> groups(NetworkInterface held) {
        return held.groups().stream().map(GroupIdentifier::groupId).toList();
    }

    private static List<String> ipv4(NetworkInterface held) {
        return held.privateIpAddresses().stream().map(NetworkInterfacePrivateIpAddress::privateIpAddress).toList();
    }

    private static List<String> ipv4Prefixes(NetworkInterface held) {
        return held.ipv4Prefixes().stream().map(Ipv4PrefixSpecification::ipv4Prefix).sorted().toList();
    }

    private static List<String> ipv6Prefixes(NetworkInterface held) {
        return held.ipv6Prefixes().stream().map(Ipv6PrefixSpecification::ipv6Prefix).sorted().toList();
    }

    /** The address with this end in the first subnet of the VPC's IPv6 block. */
    private static String ipv6(String end) {
        return "{\"Ipv6Address\":{\"Fn::Join\":[\"\",[{\"Fn::Select\":[0,{\"Fn::Split\":[\"::/\",{\"Fn::Select\":[0,"
                + "{\"Fn::GetAtt\":[\"Vpc\",\"Ipv6CidrBlocks\"]}]}]}]},\"" + end + "\"]]}}";
    }

    private static List<String> ipv6(NetworkInterface held) {
        return held.ipv6Addresses().stream().map(NetworkInterfaceIpv6Address::ipv6Address)
                .map(address -> address.substring(address.lastIndexOf("::"))).sorted().toList();
    }

    private static Map<String, String> tags(NetworkInterface held) {
        return held.tagSet().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
