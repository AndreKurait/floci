package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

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
class Ec2SecurityGroupReferenceExistenceIntegrationTest {

    private static final String MISSING = "sg-0000000000000dead";
    private final String name = "reference-existence-" + UUID.randomUUID();
    private String account;
    private Ec2Client ec2;
    private String vpc;
    private String group;
    private String peerGroup;

    @BeforeEach
    void createGroups() {
        account = String.format(Locale.ROOT, "%012d", ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.97.0.0/16")).vpc().vpcId();
        group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name)
                .description("Reference target")).groupId();
        peerGroup = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name + "-peer")
                .description("Existing peer")).groupId();
    }

    @AfterEach
    void cleanup() {
        try {
            ec2.deleteSecurityGroup(request -> request.groupId(group));
            ec2.deleteSecurityGroup(request -> request.groupId(peerGroup));
            ec2.deleteVpc(request -> request.vpcId(vpc));
        } finally {
            ec2.close();
        }
    }

    @Test
    void aMissingGroupIsRefusedOnIngressAndNothingIsAuthorized() {
        int before = rules().size();

        Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(reference(MISSING, null))));

        assertEquals("InvalidGroup.NotFound", error.awsErrorDetails().errorCode());
        assertEquals("The security group '" + MISSING + "' does not exist", error.awsErrorDetails().errorMessage());
        assertEquals(400, error.statusCode());
        assertEquals(before, rules().size());
    }

    @Test
    void aMissingGroupIsRefusedOnEgress() {
        Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupEgress(request -> request
                .groupId(group).ipPermissions(reference(MISSING, null))));

        assertEquals("InvalidGroup.NotFound", error.awsErrorDetails().errorCode());
        assertEquals("The security group '" + MISSING + "' does not exist", error.awsErrorDetails().errorMessage());
    }

    @Test
    void aMissingGroupNamedWithTheCallersOwnAccountIsRefused() {
        Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(reference(MISSING, account))));

        assertEquals("InvalidGroup.NotFound", error.awsErrorDetails().errorCode());
    }

    @Test
    void oneMissingGroupRefusesTheWholeRequest() {
        int before = rules().size();

        assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(reference(peerGroup, null), reference(MISSING, null))));

        assertEquals(before, rules().size());
    }

    @Test
    void anExistingGroupIsAccepted() {
        SecurityGroupRule rule = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(reference(peerGroup, null))).securityGroupRules().getFirst();

        assertEquals(peerGroup, rule.referencedGroupInfo().groupId());
    }

    @Test
    void aGroupOfAnotherAccountThatHoldsNoSuchGroupIsRefused() {
        Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(reference(MISSING, "999999999999"))));

        assertEquals("InvalidGroup.NotFound", error.awsErrorDetails().errorCode());
        assertEquals("The security group '" + MISSING + "' does not exist", error.awsErrorDetails().errorMessage());
    }

    @Test
    void aGroupOfTheCallersOwnClaimedUnderAnotherAccountIsRefused() {
        Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(reference(peerGroup, "999999999999"))));

        assertEquals("InvalidGroup.NotFound", error.awsErrorDetails().errorCode());
        assertEquals("The security group '" + peerGroup + "' does not exist", error.awsErrorDetails().errorMessage());
    }

    @Test
    void aGroupTheNamedAccountHoldsIsAccepted() {
        String otherAccount = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        try (Ec2Client other = AwsTestClients.create(Ec2Client.builder(), otherAccount, Region.US_EAST_1)) {
            String otherGroup = other.createSecurityGroup(request -> request.groupName(name + "-foreign")
                    .description("Group of another account")).groupId();
            try {
                SecurityGroupRule rule = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                        .ipPermissions(reference(otherGroup, otherAccount))).securityGroupRules().getFirst();

                assertEquals(otherGroup, rule.referencedGroupInfo().groupId());
                assertEquals(otherAccount, rule.referencedGroupInfo().userId());
            } finally {
                ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                        .ipPermissions(reference(otherGroup, otherAccount)));
                other.deleteSecurityGroup(request -> request.groupId(otherGroup));
            }
        }
    }

    @Test
    void aGroupOfAnotherVpcIsAnotherNetwork() {
        String otherVpc = ec2.createVpc(request -> request.cidrBlock("10.98.0.0/16")).vpc().vpcId();
        String otherGroup = ec2.createSecurityGroup(request -> request.vpcId(otherVpc).groupName(name + "-other")
                .description("Group of another VPC")).groupId();
        try {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(
                    request -> request.groupId(group).ipPermissions(reference(otherGroup, null))));

            assertEquals("InvalidGroup.NotFound", error.awsErrorDetails().errorCode());
            assertEquals("You have specified two resources that belong to different networks.",
                    error.awsErrorDetails().errorMessage());
        } finally {
            ec2.deleteSecurityGroup(request -> request.groupId(otherGroup));
            ec2.deleteVpc(request -> request.vpcId(otherVpc));
        }
    }

    @Test
    void anActivePeeringMakesTwoVpcsOneNetworkForReferences() {
        String otherVpc = ec2.createVpc(request -> request.cidrBlock("10.99.0.0/16")).vpc().vpcId();
        String otherGroup = ec2.createSecurityGroup(request -> request.vpcId(otherVpc).groupName(name + "-peered")
                .description("Group of a peered VPC")).groupId();
        String peering = ec2.createVpcPeeringConnection(request -> request.vpcId(vpc).peerVpcId(otherVpc))
                .vpcPeeringConnection().vpcPeeringConnectionId();
        ec2.acceptVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering));
        try {
            SecurityGroupRule rule = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                    .ipPermissions(reference(otherGroup, null))).securityGroupRules().getFirst();

            assertEquals(otherGroup, rule.referencedGroupInfo().groupId());
        } finally {
            ec2.deleteVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering));
            ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(reference(otherGroup, null)));
            ec2.deleteSecurityGroup(request -> request.groupId(otherGroup));
            ec2.deleteVpc(request -> request.vpcId(otherVpc));
        }
    }

    private static IpPermission reference(String groupId, String userId) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .userIdGroupPairs(UserIdGroupPair.builder().groupId(groupId).userId(userId).build()).build();
    }

    private List<SecurityGroupRule> rules() {
        return ec2.describeSecurityGroupRules(request -> request.filters(
                filter -> filter.name("group-id").values(group))).securityGroupRules();
    }
}
