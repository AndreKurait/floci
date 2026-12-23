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
import software.amazon.awssdk.services.ec2.model.NetworkAclEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** What a failed update of an {@code AWS::EC2::NetworkAclEntry} leaves in the network ACL once the stack rolls back. */
@QuarkusTest
class CloudFormationNetworkAclEntryRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.82.0.0/16"}},
              "Acl": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}},
              "Entry": {"Type": "AWS::EC2::NetworkAclEntry", "Properties": {
                "NetworkAclId": {"Ref": "Acl"}, "RuleNumber": 100, "Protocol": 6,
                "RuleAction": "%1$s", "CidrBlock": "%2$s", "PortRange": {"From": %3$d, "To": %3$d}
              }}%4$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-acl-entry-rollback");

    @Test
    void failedUpdateRestoresTheEntryTheStackHadBefore() {
        stack.create(TEMPLATE.formatted("deny", "10.82.1.0/24", 22, ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        String aclId = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Acl")).stackResourceDetail().physicalResourceId();

        stack.update(TEMPLATE.formatted("allow", "0.0.0.0/0", 443, CfnStackWaits.failingResourceAfter("Entry")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a network ACL entry rolled back to UPDATE_ROLLBACK_FAILED, or rolled back
        // while the ACL kept the rule the update wrote, so a port the stack had denied stayed open to everyone.
        StackResourceDetail resource = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Entry")).stackResourceDetail();
        assertEquals("UPDATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
        NetworkAcl acl = ec2.describeNetworkAcls(request -> request.networkAclIds(aclId)).networkAcls().getFirst();
        NetworkAclEntry entry = acl.entries().stream()
                .filter(candidate -> !candidate.egress() && candidate.ruleNumber() == 100)
                .findFirst().orElse(null);
        assertNotNull(entry, "the entry the stack created is gone: " + acl.entries());
        assertEquals("deny", entry.ruleActionAsString());
        assertEquals("10.82.1.0/24", entry.cidrBlock());
        assertEquals(22, entry.portRange().from());
        assertEquals(22, entry.portRange().to());
    }
}
