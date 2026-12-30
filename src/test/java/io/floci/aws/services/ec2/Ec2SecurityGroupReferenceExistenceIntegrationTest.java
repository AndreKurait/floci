package io.floci.aws.services.ec2;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Authorizing a rule that names a security group of the caller's own account that does not exist is refused with
 * {@code 400 InvalidGroup.NotFound}, "The security group 'sg-...' does not exist", and nothing is authorized (measured
 * in us-east-1, ingress). The group is looked up in the account the reference
 * names (measured on AWS): another account's id, or one of the caller's own groups claimed under another account,
 * is refused the same way. A group of the caller's own account in a different VPC with no active peering between the
 * two is "two resources that belong to different networks".
 */
@QuarkusTest
class Ec2SecurityGroupReferenceExistenceIntegrationTest extends Ec2SecurityGroupFixture {

    private static final String MISSING = "sg-0000000000000dead";

    @RegisterExtension
    final TestAccount other = new TestAccount();

    @Test
    void aMissingGroupIsRefusedOnIngressAndNothingIsAuthorized() {
        int before = rules(group).size();

        assertAwsError("InvalidGroup.NotFound", 400, "The security group '" + MISSING + "' does not exist",
                () -> authorize(false, tcp(443, MISSING)));
        assertEquals(before, rules(group).size());
    }

    @Test
    void aMissingGroupIsRefusedOnEgress() {
        assertAwsError("InvalidGroup.NotFound", 400, "The security group '" + MISSING + "' does not exist",
                () -> authorize(true, tcp(443, MISSING)));
    }

    @Test
    void aMissingGroupNamedWithTheCallersOwnAccountIsRefused() {
        assertAwsError("InvalidGroup.NotFound", 400, () -> authorize(false, reference(MISSING, account.id())));
    }

    @Test
    void oneMissingGroupRefusesTheWholeRequest() {
        int before = rules(group).size();

        assertThrows(Ec2Exception.class, () -> authorize(false, tcp(443, peerGroup), tcp(443, MISSING)));

        assertEquals(before, rules(group).size());
    }

    @Test
    void anExistingGroupIsAccepted() {
        SecurityGroupRule rule = authorize(false, tcp(443, peerGroup)).getFirst();

        assertEquals(peerGroup, rule.referencedGroupInfo().groupId());
    }

    @Test
    void aGroupOfAnotherAccountThatHoldsNoSuchGroupIsRefused() {
        assertAwsError("InvalidGroup.NotFound", 400, "The security group '" + MISSING + "' does not exist",
                () -> authorize(false, reference(MISSING, "999999999999")));
    }

    @Test
    void aGroupOfTheCallersOwnClaimedUnderAnotherAccountIsRefused() {
        assertAwsError("InvalidGroup.NotFound", 400, "The security group '" + peerGroup + "' does not exist",
                () -> authorize(false, reference(peerGroup, "999999999999")));
    }

    @Test
    void aGroupTheNamedAccountHoldsIsAccepted() {
        Ec2Client otherEc2 = other.client(Ec2Client.builder());
        String otherGroup = otherEc2.createSecurityGroup(request -> request.groupName("foreign")
                .description("Group of another account")).groupId();

        SecurityGroupRule rule = authorize(false, reference(otherGroup, other.id())).getFirst();

        assertEquals(otherGroup, rule.referencedGroupInfo().groupId());
        assertEquals(other.id(), rule.referencedGroupInfo().userId());
        ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(reference(otherGroup, other.id())));
        otherEc2.deleteSecurityGroup(request -> request.groupId(otherGroup));
    }

    @Test
    void aGroupOfAnotherVpcIsAnotherNetwork() {
        String otherGroup = newGroup(newVpc("10.98.0.0/16"), "other");
        assertAwsError("InvalidGroup.NotFound", 400,
                "You have specified two resources that belong to different networks.",
                () -> authorize(false, tcp(443, otherGroup)));
    }

    @Test
    void anActivePeeringMakesTwoVpcsOneNetworkForReferences() {
        String otherVpc = newVpc("10.99.0.0/16");
        String otherGroup = newGroup(otherVpc, "peered");
        String peering = ec2.createVpcPeeringConnection(request -> request.vpcId(vpc).peerVpcId(otherVpc))
                .vpcPeeringConnection().vpcPeeringConnectionId();
        ec2.acceptVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering));

        SecurityGroupRule rule = authorize(false, tcp(443, otherGroup)).getFirst();
        assertEquals(otherGroup, rule.referencedGroupInfo().groupId());

        ec2.deleteVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering));
        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(tcp(443, otherGroup)));
    }

    private static IpPermission reference(String groupId, String userId) {
        return tcp(443, groupId).toBuilder().userIdGroupPairs(pair -> pair.groupId(groupId).userId(userId)).build();
    }
}
