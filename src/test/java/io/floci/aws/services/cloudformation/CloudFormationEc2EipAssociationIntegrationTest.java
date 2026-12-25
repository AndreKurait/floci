package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code InstanceId}, {@code PublicIpv4Pool} and {@code NetworkBorderGroup} of an
 * {@code AWS::EC2::EIP} through the AWS SDK: the address is allocated from the pool the template
 * names, associated with the instance, moved to another instance by an update, and released with
 * the stack even though it is still associated. And the same with an {@code AWS::EC2::EIPAssociation}.
 */
@QuarkusTest
class CloudFormationEc2EipAssociationIntegrationTest {

    private static final String POOL = "ipv4pool-ec2-0123456789abcdef0";

    private final String stackName = "cfn-ec2-eip-association-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private boolean stackLive;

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
    void anElasticIpFollowsTheInstanceTheTemplateNamesAndIsReleasedWithTheStack() {
        stackLive = true;
        Stack created = CfnStackWaits.createStack(cfn, stackName, template("Server"), "CREATE_COMPLETE");
        String allocationId = CfnStackWaits.output(created, "AllocationId");

        Address address = address(allocationId);
        assertEquals(CfnStackWaits.output(created, "ServerId"), address.instanceId());
        assertEquals(POOL, address.publicIpv4Pool());
        assertEquals("us-east-1", address.networkBorderGroup());

        Stack moved = CfnStackWaits.updateStack(cfn, stackName, template("OtherServer"), "UPDATE_COMPLETE");

        assertEquals(allocationId, CfnStackWaits.output(moved, "AllocationId"), "the address is kept");
        assertEquals(CfnStackWaits.output(moved, "OtherServerId"), address(allocationId).instanceId());

        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;

        assertTrue(ec2.describeAddresses().addresses().stream()
                .noneMatch(candidate -> allocationId.equals(candidate.allocationId())));
    }

    @Test
    void anotherAddressTakesTheInstanceAndARollbackGivesItBack() {
        String free = ec2.allocateAddress(request -> request.domain("vpc")).publicIp();
        ec2.releaseAddress(request -> request.allocationId(ec2.describeAddresses(asked -> asked.publicIps(free))
                .addresses().getFirst().allocationId()));
        stackLive = true;
        Stack created = CfnStackWaits.createStack(cfn, stackName, addressed("", ""), "CREATE_COMPLETE");
        String first = CfnStackWaits.output(created, "AllocationId");
        String server = CfnStackWaits.output(created, "ServerId");
        assertEquals(server, address(first).instanceId());

        String named = "\"Address\": \"" + free + "\", ";
        CfnStackWaits.updateStack(cfn, stackName, addressed(named, CfnStackWaits.failingResourceAfter("Address")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(first), addressesOn(server));

        Stack replaced = CfnStackWaits.updateStack(cfn, stackName, addressed(named, ""), "UPDATE_COMPLETE");
        String second = CfnStackWaits.output(replaced, "AllocationId");
        assertEquals(free, address(second).publicIp());
        assertEquals(List.of(second), addressesOn(server));
        assertTrue(ec2.describeAddresses().addresses().stream()
                .noneMatch(candidate -> first.equals(candidate.allocationId())), "the first address is released");
    }

    private List<String> addressesOn(String instance) {
        return ec2.describeAddresses(request -> request.filters(filter -> filter.name("instance-id")
                .values(instance))).addresses().stream().map(Address::allocationId).toList();
    }

    private static String addressed(String address, String more) {
        return """
                {"Resources": {
                    "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                    "Address": {"Type": "AWS::EC2::EIP", "Properties": {%s"InstanceId": {"Ref": "Server"}}}%s},
                 "Outputs": {
                    "AllocationId": {"Value": {"Fn::GetAtt": ["Address", "AllocationId"]}},
                    "ServerId": {"Value": {"Ref": "Server"}}}}""".formatted(address, more);
    }

    @Test
    void anAssociationMovesTheAddressAndARollbackPutsItBack() {
        stackLive = true;
        Stack created = CfnStackWaits.createStack(cfn, stackName, association("Server", ""), "CREATE_COMPLETE");
        String allocationId = CfnStackWaits.output(created, "AllocationId");
        String server = CfnStackWaits.output(created, "ServerId");
        Address address = address(allocationId);
        assertEquals(server, address.instanceId());
        assertEquals(address.associationId(), CfnStackWaits.output(created, "AssociationId"));

        CfnStackWaits.updateStack(cfn, stackName,
                association("OtherServer", CfnStackWaits.failingResourceAfter("Association")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(server, address(allocationId).instanceId());

        Stack moved = CfnStackWaits.updateStack(cfn, stackName, association("OtherServer", ""), "UPDATE_COMPLETE");

        address = address(allocationId);
        assertEquals(CfnStackWaits.output(moved, "OtherServerId"), address.instanceId());
        assertEquals(address.associationId(), CfnStackWaits.output(moved, "AssociationId"));

        CfnStackWaits.updateStack(cfn, stackName, association(null, ""), "UPDATE_COMPLETE");

        assertNull(address(allocationId).associationId());
    }

    @Test
    void anAssociationWithAnInterfaceBesideThePrimaryOneComesBackWithARollback() {
        stackLive = true;
        String onInterface = "\"NetworkInterfaceId\": {\"Ref\": \"Further\"}";
        Stack created = CfnStackWaits.createStack(cfn, stackName, further(onInterface, ""), "CREATE_COMPLETE");
        String allocationId = CfnStackWaits.output(created, "AllocationId");
        String further = CfnStackWaits.output(created, "FurtherId");
        String server = CfnStackWaits.output(created, "ServerId");
        assertEquals(further, address(allocationId).networkInterfaceId());
        assertEquals(server, address(allocationId).instanceId());

        String moved = "\"InstanceId\": {\"Ref\": \"OtherServer\"}";
        CfnStackWaits.updateStack(cfn, stackName, further(moved, CfnStackWaits.failingResourceAfter("Association")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(further, address(allocationId).networkInterfaceId());

        Stack updated = CfnStackWaits.updateStack(cfn, stackName, further(moved, ""), "UPDATE_COMPLETE");
        assertEquals(CfnStackWaits.output(updated, "OtherServerId"), address(allocationId).instanceId());
    }

    private static String further(String target, String more) {
        return """
                {"Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.77.0.0/16"}},
                    "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                        "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.77.0.0/24"}},
                    "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro", "SubnetId": {"Ref": "Subnet"}}},
                    "OtherServer": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro", "SubnetId": {"Ref": "Subnet"}}},
                    "Further": {"Type": "AWS::EC2::NetworkInterface", "Properties": {"SubnetId": {"Ref": "Subnet"}}},
                    "Attachment": {"Type": "AWS::EC2::NetworkInterfaceAttachment", "Properties": {"DeviceIndex": "1",
                        "InstanceId": {"Ref": "Server"}, "NetworkInterfaceId": {"Ref": "Further"}}},
                    "Address": {"Type": "AWS::EC2::EIP"},
                    "Association": {"Type": "AWS::EC2::EIPAssociation", "DependsOn": "Attachment", "Properties": {
                        "AllocationId": {"Fn::GetAtt": ["Address", "AllocationId"]}, %s}}%s},
                 "Outputs": {
                    "AllocationId": {"Value": {"Fn::GetAtt": ["Address", "AllocationId"]}},
                    "FurtherId": {"Value": {"Ref": "Further"}},
                    "ServerId": {"Value": {"Ref": "Server"}},
                    "OtherServerId": {"Value": {"Ref": "OtherServer"}}}}""".formatted(target, more);
    }

    @Test
    void anAssociationFindsTheAddressByItsPublicIp() {
        stackLive = true;
        Stack created = CfnStackWaits.createStack(cfn, stackName, """
                {"Resources": {
                    "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                    "Address": {"Type": "AWS::EC2::EIP"},
                    "Association": {"Type": "AWS::EC2::EIPAssociation", "Properties": {
                        "EIP": {"Ref": "Address"}, "InstanceId": {"Ref": "Server"}}}},
                 "Outputs": {
                    "AllocationId": {"Value": {"Fn::GetAtt": ["Address", "AllocationId"]}},
                    "ServerId": {"Value": {"Ref": "Server"}}}}""", "CREATE_COMPLETE");

        assertEquals(CfnStackWaits.output(created, "ServerId"),
                address(CfnStackWaits.output(created, "AllocationId")).instanceId());
    }

    private static String association(String instanceLogicalId, String more) {
        String association = instanceLogicalId == null ? "" : """
                ,"Association": {"Type": "AWS::EC2::EIPAssociation", "Properties": {
                    "AllocationId": {"Fn::GetAtt": ["Address", "AllocationId"]},
                    "InstanceId": {"Ref": "%s"}}}""".formatted(instanceLogicalId);
        String output = instanceLogicalId == null ? "" : """
                ,"AssociationId": {"Value": {"Fn::GetAtt": ["Association", "Id"]}}""";
        return """
                {"Resources": {
                    "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                    "OtherServer": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                    "Address": {"Type": "AWS::EC2::EIP"}%s%s},
                 "Outputs": {
                    "AllocationId": {"Value": {"Fn::GetAtt": ["Address", "AllocationId"]}},
                    "ServerId": {"Value": {"Ref": "Server"}},
                    "OtherServerId": {"Value": {"Ref": "OtherServer"}}%s}}""".formatted(association, more, output);
    }

    private Address address(String allocationId) {
        return ec2.describeAddresses(request -> request.allocationIds(allocationId)).addresses().getFirst();
    }

    private static String template(String instanceLogicalId) {
        return """
                {
                  "Resources": {
                    "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                    "OtherServer": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                    "Address": {"Type": "AWS::EC2::EIP", "Properties": {
                        "Domain": "vpc",
                        "InstanceId": {"Ref": "%1$s"},
                        "PublicIpv4Pool": "%2$s",
                        "NetworkBorderGroup": "us-east-1"}}
                  },
                  "Outputs": {
                    "AllocationId": {"Value": {"Fn::GetAtt": ["Address", "AllocationId"]}},
                    "ServerId": {"Value": {"Ref": "Server"}},
                    "OtherServerId": {"Value": {"Ref": "OtherServer"}}
                  }
                }
                """.formatted(instanceLogicalId, POOL);
    }
}
