package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleRequest;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleUpdate;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How DescribeSecurityGroups groups permissions and how an all-traffic rule treats ports, as measured on real AWS in
 * us-east-1: permissions are grouped by protocol and ports into
 * one item holding every source of that key, however the sources were authorized, and {@code IpProtocol -1} ignores
 * the ports a request names (the rule is -1/-1 and the permission carries no ports). The order of the items is
 * unspecified, so no test here depends on it.
 */
@QuarkusTest
class Ec2SecurityGroupPermissionMergeIntegrationTest {

    private final String name = "permission-merge-" + UUID.randomUUID();
    private Ec2Client ec2;
    private String vpc;
    private String group;
    private String peerGroup;

    @BeforeEach
    void createGroups() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.95.0.0/16")).vpc().vpcId();
        group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name)
                .description("Permission merge target")).groupId();
        peerGroup = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name + "-peer")
                .description("Referenced peer")).groupId();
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
    void sourcesAuthorizedInSeparateCallsAtOnePortDescribeAsOnePermission() {
        authorizeCidr("172.31.0.10/32", "one host");
        authorizePeer("peer sg");

        List<IpPermission> permissions = ingress();
        assertEquals(1, permissions.size(), permissions.toString());
        IpPermission merged = permissions.getFirst();
        assertEquals("tcp", merged.ipProtocol());
        assertEquals(443, merged.fromPort());
        assertEquals(443, merged.toPort());
        assertEquals(1, merged.ipRanges().size());
        assertEquals("172.31.0.10/32", merged.ipRanges().getFirst().cidrIp());
        assertEquals("one host", merged.ipRanges().getFirst().description());
        assertEquals(1, merged.userIdGroupPairs().size());
        assertEquals(peerGroup, merged.userIdGroupPairs().getFirst().groupId());
        assertEquals("peer sg", merged.userIdGroupPairs().getFirst().description());
        assertEquals(2, ingressRules().size());
    }

    @Test
    void differentPortsStaySeparatePermissions() {
        authorizeCidr("172.31.0.10/32", "https");
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(8443).toPort(8443)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.11/32").build()).build()));

        assertEquals(2, ingress().size());
    }

    @Test
    void anAllTrafficRuleIgnoresTheRequestedPorts() {
        SecurityGroupRule created = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("-1").fromPort(80).toPort(81)
                        .ipRanges(IpRange.builder().cidrIp("10.0.0.0/8").build()).build()))
                .securityGroupRules().getFirst();

        assertEquals(-1, created.fromPort());
        assertEquals(-1, created.toPort());
        SecurityGroupRule described = ingressRules().getFirst();
        assertEquals(-1, described.fromPort());
        assertEquals(-1, described.toPort());
        IpPermission permission = ingress().getFirst();
        assertEquals("-1", permission.ipProtocol());
        assertNull(permission.fromPort());
        assertNull(permission.toPort());
    }

    @Test
    void allTrafficSourcesMergeWhateverPortsTheRequestsNamed() {
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("-1").fromPort(80).toPort(81)
                        .ipRanges(IpRange.builder().cidrIp("10.0.0.0/8").build()).build()));
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("-1")
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup).build()).build()));

        List<IpPermission> permissions = ingress();
        assertEquals(1, permissions.size(), permissions.toString());
        assertEquals(1, permissions.getFirst().ipRanges().size());
        assertEquals(1, permissions.getFirst().userIdGroupPairs().size());
    }

    @Test
    void theDefaultAllTrafficEgressRuleHasPortsMinusOneAndNoPermissionPorts() {
        SecurityGroupRule rule = egressRules().getFirst();
        assertEquals("-1", rule.ipProtocol());
        assertEquals(-1, rule.fromPort());
        assertEquals(-1, rule.toPort());
        IpPermission permission = egress().getFirst();
        assertNull(permission.fromPort());
        assertNull(permission.toPort());
    }

    @Test
    void revokingOneSourceOfAMergedPermissionKeepsTheOther() {
        authorizeCidr("172.31.0.10/32", "one host");
        authorizePeer("peer sg");

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.10/32").build()).build()));

        List<IpPermission> permissions = ingress();
        assertEquals(1, permissions.size());
        assertTrue(permissions.getFirst().ipRanges().isEmpty());
        assertEquals(peerGroup, permissions.getFirst().userIdGroupPairs().getFirst().groupId());
        assertEquals(1, ingressRules().size());
    }

    @Test
    void revokingByRuleIdInAMergedPermissionRemovesOnlyThatSource() {
        authorizeCidr("172.31.0.10/32", "one host");
        authorizePeer("peer sg");
        String cidrRule = ingressRules().stream().filter(rule -> rule.cidrIpv4() != null).findFirst()
                .orElseThrow().securityGroupRuleId();

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(cidrRule));

        IpPermission remaining = ingress().getFirst();
        assertTrue(remaining.ipRanges().isEmpty());
        assertEquals(1, remaining.userIdGroupPairs().size());
        assertEquals(1, ingressRules().size());
    }

    @Test
    void revokingTheLastSourcesDropsTheMergedPermission() {
        authorizeCidr("172.31.0.10/32", null);
        authorizePeer(null);

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.10/32").build())
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup).build()).build()));

        assertTrue(ingress().isEmpty());
        assertTrue(ingressRules().isEmpty());
    }

    @Test
    void aRuleDescriptionChangeReachesItsSourceInsideTheMergedPermission() {
        authorizeCidr("172.31.0.10/32", "one host");
        authorizePeer("peer sg");
        String peerRule = ingressRules().stream().filter(rule -> rule.referencedGroupInfo() != null).findFirst()
                .orElseThrow().securityGroupRuleId();

        assertTrue(ec2.modifySecurityGroupRules(request -> request.groupId(group).securityGroupRules(
                SecurityGroupRuleUpdate.builder().securityGroupRuleId(peerRule).securityGroupRule(
                        SecurityGroupRuleRequest.builder().description("renamed peer").build()).build()))
                .returnValue());

        IpPermission merged = ingress().getFirst();
        assertEquals("one host", merged.ipRanges().getFirst().description());
        assertEquals("renamed peer", merged.userIdGroupPairs().getFirst().description());
    }

    @Test
    void theDefaultAllTrafficEgressIsRevokedWithTerraformsZeroPorts() {
        ec2.revokeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("-1").fromPort(0).toPort(0)
                        .ipRanges(IpRange.builder().cidrIp("0.0.0.0/0").build()).build()));

        assertTrue(egress().isEmpty());
        assertTrue(egressRules().isEmpty());
    }

    private void authorizeCidr(String cidr, String description) {
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .ipRanges(IpRange.builder().cidrIp(cidr).description(description).build()).build()));
    }

    private void authorizePeer(String description) {
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup)
                                .description(description).build()).build()));
    }

    private SecurityGroup described() {
        return ec2.describeSecurityGroups(request -> request.groupIds(group)).securityGroups().getFirst();
    }

    private List<IpPermission> ingress() {
        return described().ipPermissions();
    }

    private List<IpPermission> egress() {
        return described().ipPermissionsEgress();
    }

    private List<SecurityGroupRule> ingressRules() {
        return rules().stream().filter(rule -> !rule.isEgress()).toList();
    }

    private List<SecurityGroupRule> egressRules() {
        return rules().stream().filter(SecurityGroupRule::isEgress).toList();
    }

    private List<SecurityGroupRule> rules() {
        return ec2.describeSecurityGroupRules(request -> request.filters(
                filter -> filter.name("group-id").values(group))).securityGroupRules();
    }
}
