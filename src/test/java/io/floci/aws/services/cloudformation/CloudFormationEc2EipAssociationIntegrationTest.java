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
