package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfacePrivateIpAddress;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A stack's network interface, its attachment to an instance and its Elastic IP, as EC2 reports them. */
@QuarkusTest
class Ec2NetworkInterfaceCfnIntegrationTest {

    private static final String ON_SPARE = pair("\"NetworkInterfaceId\": {\"Ref\": \"Spare\"}");
    private static final String ON_SERVER = pair("\"InstanceId\": {\"Ref\": \"Server\"}");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-eni");
    private Ec2Client ec2;

    @BeforeEach
    void setUp() {
        ec2 = stack.client(Ec2Client.builder());
    }

    @Test
    void anInterfaceItsAttachmentAndItsAddressFollowTheStack() {
        Stack created = stack.create(template("before", "One", 2, plug(1) + ON_SPARE));
        String port = output(created, "Port");
        assertPort(created, port, "before", "One");
        assertEquals(List.of(port, output(created, "Vpc"), "10.0.1.20", "10.0.1.21"), List.of(output(created, "Id"),
                output(created, "VpcId"), output(created, "Primary"), output(created, "Secondary")));
        assertPlugged(port, 1);
        assertEquals(output(created, "Spare"), associated(created).networkInterfaceId());

        stack.update(template("after", "Two", 2, plug(2) + ON_SERVER
                + CfnStackWaits.failingResourceAfter("Pair")), "UPDATE_ROLLBACK_COMPLETE");
        assertPort(created, port, "before", "One");
        assertPlugged(port, 1);
        assertEquals(output(created, "Spare"), associated(created).networkInterfaceId());

        Stack updated = stack.update(template("after", "Two", 2, plug(2) + ON_SERVER),
                "UPDATE_COMPLETE");
        assertEquals(port, output(updated, "Port"));
        assertPort(updated, port, "after", "Two");
        assertPlugged(port, 2);
        assertEquals(output(updated, "Server"), associated(updated).instanceId());

        Stack replaced = stack.update(template("after", "Two", 3, plug(2)), "UPDATE_COMPLETE");
        String second = output(replaced, "Port");
        assertNotEquals(port, second);
        assertEquals(List.of("10.0.1.30", "10.0.1.31"),
                List.of(output(replaced, "Primary"), output(replaced, "Secondary")));
        assertPlugged(second, 2);
        assertGone(port);
        assertNull(address(replaced).associationId());

        stack.update(template("after", "Two", 3, ""), "UPDATE_COMPLETE");
        assertEquals("available", networkInterface(second).statusAsString());
        CfnStackWaits.deleteStack(stack.name());
        assertGone(second);
    }

    private void assertPort(Stack current, String id, String description, String group) {
        NetworkInterface held = networkInterface(id);
        assertEquals(List.of(description, List.of(output(current, group)), List.of("10.0.1.20", "10.0.1.21"),
                        List.of(description)),
                List.of(held.description(), held.groups().stream().map(GroupIdentifier::groupId).toList(),
                        held.privateIpAddresses().stream().map(NetworkInterfacePrivateIpAddress::privateIpAddress)
                                .toList(),
                        held.tagSet().stream().filter(tag -> "stage".equals(tag.key())).map(Tag::value).toList()));
    }

    /** The attachment that EC2 reports is the stack's, also after a rollback has made it again. */
    private void assertPlugged(String id, int index) {
        NetworkInterface held = networkInterface(id);
        assertEquals(List.of(physicalId("Plug"), index, false), List.of(held.attachment().attachmentId(),
                held.attachment().deviceIndex(), held.attachment().deleteOnTermination()));
    }

    private Address associated(Stack current) {
        Address address = address(current);
        assertEquals(physicalId("Pair"), address.associationId());
        return address;
    }

    private String physicalId(String logicalId) {
        return CfnStackTestSupport.physicalId(stack.client(CloudFormationClient.builder()), stack.name(), logicalId);
    }

    private Address address(Stack current) {
        return ec2.describeAddresses(request -> request.allocationIds(output(current, "Allocation"))).addresses()
                .getFirst();
    }

    private NetworkInterface networkInterface(String id) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(id)).networkInterfaces().getFirst();
    }

    private void assertGone(String id) {
        AwsSdkErrors.assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> networkInterface(id));
    }

    private static String plug(int index) {
        return """
                , "Plug": {"Type": "AWS::EC2::NetworkInterfaceAttachment", "Properties": {"DeviceIndex": "%d",
                    "InstanceId": {"Ref": "Server"}, "NetworkInterfaceId": {"Ref": "Port"},
                    "DeleteOnTermination": false}}""".formatted(index);
    }

    private static String pair(String target) {
        return """
                , "Pair": {"Type": "AWS::EC2::EIPAssociation", "DependsOn": "Plug", "Properties": {%s,
                    "AllocationId": {"Fn::GetAtt": ["Address", "AllocationId"]}}}""".formatted(target);
    }

    /** Its addresses end in the given ten: a replacement is made beside the former, which keeps its own. */
    private static String template(String description, String group, int ten, String more) {
        return """
                {"Resources": {
                   "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                   "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                     "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.0.1.0/24"}},
                   "One": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                     "VpcId": {"Ref": "Vpc"}, "GroupDescription": "one"}},
                   "Two": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                     "VpcId": {"Ref": "Vpc"}, "GroupDescription": "two"}},
                   "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                     "ImageId": "ami-12345678", "InstanceType": "t3.micro", "SubnetId": {"Ref": "Subnet"}}},
                   "Address": {"Type": "AWS::EC2::EIP"},
                   "Spare": {"Type": "AWS::EC2::NetworkInterface", "Properties": {"SubnetId": {"Ref": "Subnet"}}},
                   "Port": {"Type": "AWS::EC2::NetworkInterface", "Properties": {
                     "SubnetId": {"Ref": "Subnet"}, "Description": "%1$s", "GroupSet": [{"Ref": "%2$s"}],
                     "PrivateIpAddress": "10.0.1.%3$d0", "PrivateIpAddresses": [
                       {"PrivateIpAddress": "10.0.1.%3$d1", "Primary": false}],
                     "Tags": [{"Key": "stage", "Value": "%1$s"}]}}%4$s},
                 "Outputs": {
                   "Vpc": {"Value": {"Ref": "Vpc"}}, "Server": {"Value": {"Ref": "Server"}},
                   "One": {"Value": {"Ref": "One"}}, "Two": {"Value": {"Ref": "Two"}},
                   "Spare": {"Value": {"Ref": "Spare"}}, "Port": {"Value": {"Ref": "Port"}},
                   "Allocation": {"Value": {"Fn::GetAtt": ["Address", "AllocationId"]}},
                   "Id": {"Value": {"Fn::GetAtt": ["Port", "Id"]}},
                   "VpcId": {"Value": {"Fn::GetAtt": ["Port", "VpcId"]}},
                   "Primary": {"Value": {"Fn::GetAtt": ["Port", "PrimaryPrivateIpAddress"]}},
                   "Secondary": {"Value": {"Fn::Join": [",",
                     {"Fn::GetAtt": ["Port", "SecondaryPrivateIpAddresses"]}]}}}}"""
                .formatted(description, group, ten, more);
    }
}
