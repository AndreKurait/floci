package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.NetworkAcl;
import software.amazon.awssdk.services.ec2.model.NetworkAclAssociation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which network ACL a subnet is on once a failed update of its association has rolled back. */
@QuarkusTest
class CloudFormationSubnetAclAssociationRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.85.0.0/16"}},
              "S1": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.85.1.0/24"}},
              "S2": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.85.2.0/24"}},
              "AclA": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}},
              "AclB": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}},
              "Assoc": {"Type": "AWS::EC2::SubnetNetworkAclAssociation", "Properties": {
                "SubnetId": {"Ref": "%1$s"}, "NetworkAclId": {"Ref": "%2$s"}
              }}%3$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-subnet-acl-rollback");

    @Test
    void failedUpdateKeepsTheSubnetOnTheAclItWasOn() {
        stack.create(TEMPLATE.formatted("S1", "AclA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        Ec2Client ec2 = stack.client(Ec2Client.builder());

        stack.update(TEMPLATE.formatted("S1", "AclB", CfnStackWaits.failingResourceAfter("Assoc")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a subnet association that rolled back with the subnet on the VPC's default
        // ACL, which allows all traffic, or on the ACL the update chose, or that left the stack in
        // UPDATE_ROLLBACK_FAILED.
        NetworkAcl acl = aclOf(ec2, physicalId(cfn, "S1"));
        assertEquals(physicalId(cfn, "AclA"), acl.networkAclId());
        assertFalse(acl.isDefault(), "the subnet is on the default ACL");
        StackResourceDetail assoc = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Assoc")).stackResourceDetail();
        assertEquals("CREATE_COMPLETE", assoc.resourceStatusAsString(), assoc.resourceStatusReason());
        assertEquals(associationOf(acl, physicalId(cfn, "S1")).networkAclAssociationId(),
                assoc.physicalResourceId());
    }

    @Test
    void failedUpdateGivesTheNewSubnetBackItsAclAndLeavesTheFirstOnTheStacksAcl() {
        stack.create(TEMPLATE.formatted("S1", "AclA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        Ec2Client ec2 = stack.client(Ec2Client.builder());

        stack.update(TEMPLATE.formatted("S2", "AclA", CfnStackWaits.failingResourceAfter("Assoc")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the subnet the update chose on the stack's ACL, or took the first subnet
        // off it, or named an association that is not the first subnet's.
        NetworkAcl first = aclOf(ec2, physicalId(cfn, "S1"));
        assertEquals(physicalId(cfn, "AclA"), first.networkAclId());
        NetworkAcl second = aclOf(ec2, physicalId(cfn, "S2"));
        assertTrue(second.isDefault(), "the new subnet stayed on " + second.networkAclId());
        assertEquals(associationOf(first, physicalId(cfn, "S1")).networkAclAssociationId(),
                physicalId(cfn, "Assoc"));
    }

    private String physicalId(CloudFormationClient cfn, String logicalId) {
        return cfn.describeStackResource(request -> request.stackName(stack.name()).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private static NetworkAcl aclOf(Ec2Client ec2, String subnetId) {
        return ec2.describeNetworkAcls(request -> request.filters(filter -> filter
                .name("association.subnet-id").values(subnetId))).networkAcls().getFirst();
    }

    private static NetworkAclAssociation associationOf(NetworkAcl acl, String subnetId) {
        return acl.associations().stream().filter(candidate -> subnetId.equals(candidate.subnetId()))
                .findFirst().orElseThrow(() -> new AssertionError("no association for " + subnetId));
    }
}
