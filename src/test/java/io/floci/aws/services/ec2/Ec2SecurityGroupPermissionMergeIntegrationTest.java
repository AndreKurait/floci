package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleRequest;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleUpdate;

import java.util.List;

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
class Ec2SecurityGroupPermissionMergeIntegrationTest extends Ec2SecurityGroupFixture {

    @Test
    void sourcesAuthorizedInSeparateCallsAtOnePortDescribeAsOnePermission() {
        authorize("172.31.0.10/32", "one host");
        authorize(peerGroup, "peer sg");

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
        assertEquals(2, rules(false).size());
    }

    @Test
    void differentPortsStaySeparatePermissions() {
        authorize("172.31.0.10/32", "https");
        authorize(false, tcp(8443, "172.31.0.11/32"));

        assertEquals(2, ingress().size());
    }

    @Test
    void anAllTrafficRuleIgnoresTheRequestedPorts() {
        SecurityGroupRule created = authorize(false, permission("-1", 80, 81, "10.0.0.0/8")).getFirst();

        assertEquals(-1, created.fromPort());
        assertEquals(-1, created.toPort());
        SecurityGroupRule described = rules(false).getFirst();
        assertEquals(-1, described.fromPort());
        assertEquals(-1, described.toPort());
        IpPermission permission = ingress().getFirst();
        assertEquals("-1", permission.ipProtocol());
        assertNull(permission.fromPort());
        assertNull(permission.toPort());
    }

    @Test
    void allTrafficSourcesMergeWhateverPortsTheRequestsNamed() {
        authorize(false, permission("-1", 80, 81, "10.0.0.0/8"));
        authorize(false, permission("-1", null, null, peerGroup));

        List<IpPermission> permissions = ingress();
        assertEquals(1, permissions.size(), permissions.toString());
        assertEquals(1, permissions.getFirst().ipRanges().size());
        assertEquals(1, permissions.getFirst().userIdGroupPairs().size());
    }

    @Test
    void theDefaultAllTrafficEgressRuleHasPortsMinusOneAndNoPermissionPorts() {
        SecurityGroupRule rule = rules(true).getFirst();
        assertEquals("-1", rule.ipProtocol());
        assertEquals(-1, rule.fromPort());
        assertEquals(-1, rule.toPort());
        IpPermission permission = egress().getFirst();
        assertNull(permission.fromPort());
        assertNull(permission.toPort());
    }

    @Test
    void revokingOneSourceOfAMergedPermissionKeepsTheOther() {
        authorize("172.31.0.10/32", "one host");
        authorize(peerGroup, "peer sg");

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(tcp(443, "172.31.0.10/32")));

        List<IpPermission> permissions = ingress();
        assertEquals(1, permissions.size());
        assertTrue(permissions.getFirst().ipRanges().isEmpty());
        assertEquals(peerGroup, permissions.getFirst().userIdGroupPairs().getFirst().groupId());
        assertEquals(1, rules(false).size());
    }

    @Test
    void revokingByRuleIdInAMergedPermissionRemovesOnlyThatSource() {
        authorize("172.31.0.10/32", "one host");
        authorize(peerGroup, "peer sg");
        String cidrRule = rules(false).stream().filter(rule -> rule.cidrIpv4() != null).findFirst()
                .orElseThrow().securityGroupRuleId();

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(cidrRule));

        IpPermission remaining = ingress().getFirst();
        assertTrue(remaining.ipRanges().isEmpty());
        assertEquals(1, remaining.userIdGroupPairs().size());
        assertEquals(1, rules(false).size());
    }

    @Test
    void revokingTheLastSourcesDropsTheMergedPermission() {
        authorize("172.31.0.10/32", null);
        authorize(peerGroup, null);

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                tcp(443, peerGroup).toBuilder().ipRanges(range -> range.cidrIp("172.31.0.10/32")).build()));

        assertTrue(ingress().isEmpty());
        assertTrue(rules(false).isEmpty());
    }

    @Test
    void aRuleDescriptionChangeReachesItsSourceInsideTheMergedPermission() {
        authorize("172.31.0.10/32", "one host");
        authorize(peerGroup, "peer sg");
        String peerRule = rules(false).stream().filter(rule -> rule.referencedGroupInfo() != null).findFirst()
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
        ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(permission("-1", 0, 0, "0.0.0.0/0")));

        assertTrue(egress().isEmpty());
        assertTrue(rules(true).isEmpty());
    }

    private void authorize(String source, String description) {
        authorize(false, permission("tcp", 443, 443, source, description));
    }

    private List<IpPermission> ingress() {
        return describedGroup().ipPermissions();
    }

    private List<IpPermission> egress() {
        return describedGroup().ipPermissionsEgress();
    }
}
