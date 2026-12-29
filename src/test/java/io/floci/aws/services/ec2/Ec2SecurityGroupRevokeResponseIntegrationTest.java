package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.RevokeSecurityGroupEgressResponse;
import software.amazon.awssdk.services.ec2.model.RevokeSecurityGroupIngressResponse;
import software.amazon.awssdk.services.ec2.model.RevokedSecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a security group revoke answers, and the wording of two refusals, as measured on real AWS in us-east-1:
 * a revoke returns the rules it removed
 * ({@code RevokedSecurityGroupRules}, a referenced group by id alone, no owner or ARN), a revoke naming no existing
 * rule of a group in the default VPC is still a 200 whose {@code UnknownIpPermissions} echoes the request with nothing
 * revoked, a duplicate authorize names its rule, and a group another still references is "resource sg-... has a
 * dependent object". In any other VPC a revoke naming a rule the group lacks is refused whole, as the API Reference
 * says and AWS's evaluation suite records.
 */
@QuarkusTest
class Ec2SecurityGroupRevokeResponseIntegrationTest extends Ec2SecurityGroupFixture {

    @Test
    void revokingByPermissionNamesTheRemovedRuleWithItsDescription() {
        SecurityGroupRule created = authorize(true, permission("tcp", 443, 443, "172.31.0.10/32", "one host"))
                .getFirst();

        RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(tcp(443, "172.31.0.10/32")));

        assertTrue(response.returnValue());
        assertTrue(response.unknownIpPermissions().isEmpty());
        assertEquals(1, response.revokedSecurityGroupRules().size());
        RevokedSecurityGroupRule revoked = response.revokedSecurityGroupRules().getFirst();
        assertEquals(created.securityGroupRuleId(), revoked.securityGroupRuleId());
        assertEquals(group, revoked.groupId());
        assertTrue(revoked.isEgress());
        assertEquals("tcp", revoked.ipProtocol());
        assertEquals(443, revoked.fromPort());
        assertEquals(443, revoked.toPort());
        assertEquals("172.31.0.10/32", revoked.cidrIpv4());
        assertEquals("one host", revoked.description());
        assertNull(revoked.referencedGroupId());
    }

    @Test
    void aRevokedGroupReferenceIsNamedByIdAlone() {
        SecurityGroupRule created = authorize(false, permission("tcp", 443, 443, peerGroup, "peer sg")).getFirst();

        RevokeSecurityGroupIngressResponse response = ec2.revokeSecurityGroupIngress(request -> request
                .groupId(group).securityGroupRuleIds(created.securityGroupRuleId()));

        assertTrue(response.returnValue());
        RevokedSecurityGroupRule revoked = response.revokedSecurityGroupRules().getFirst();
        assertEquals(created.securityGroupRuleId(), revoked.securityGroupRuleId());
        assertFalse(revoked.isEgress());
        assertEquals(peerGroup, revoked.referencedGroupId());
        assertEquals("peer sg", revoked.description());
        assertNull(revoked.cidrIpv4());
    }

    @Test
    void inTheDefaultVpcRevokingARuleTheGroupDoesNotHoldIsAnUnknownPermissionNotAnError() {
        String target = newGroup(null, "target");
        RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(tcp(9999, "172.31.0.99/32")));

        assertTrue(response.returnValue());
        assertTrue(response.revokedSecurityGroupRules().isEmpty());
        assertEquals(1, response.unknownIpPermissions().size());
        IpPermission unknown = response.unknownIpPermissions().getFirst();
        assertEquals("tcp", unknown.ipProtocol());
        assertEquals(9999, unknown.fromPort());
        assertEquals(9999, unknown.toPort());
        assertEquals("172.31.0.99/32", unknown.ipRanges().getFirst().cidrIp());
        assertEquals(1, rules(target).stream().filter(SecurityGroupRule::isEgress).count());
    }

    @Test
    void inTheDefaultVpcARevokeOfAKnownAndAnUnknownPermissionRemovesTheOneAndReportsTheOther() {
        String target = newGroup(null, "target");
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(tcp(443, "172.31.0.10/32")));

        RevokeSecurityGroupIngressResponse response = ec2.revokeSecurityGroupIngress(request -> request.groupId(target)
                .ipPermissions(tcp(443, "172.31.0.10/32"), permission("udp", 53, 53, "172.31.0.11/32")));

        assertEquals(1, response.revokedSecurityGroupRules().size());
        assertEquals("172.31.0.10/32", response.revokedSecurityGroupRules().getFirst().cidrIpv4());
        assertEquals(1, response.unknownIpPermissions().size());
        assertEquals("udp", response.unknownIpPermissions().getFirst().ipProtocol());
    }

    /**
     * "For a non-default VPC, if the values you specify do not match the existing rule's values, an
     * InvalidPermission.NotFound client error is returned, and no rules are revoked." (RevokeSecurityGroupIngress and
     * RevokeSecurityGroupEgress, EC2 API Reference)
     */
    @Test
    void outsideTheDefaultVpcARevokeNamingARuleTheGroupLacksRevokesNothing() {
        authorize(false, tcp(443, "172.31.0.10/32"), tcp(443, peerGroup));
        authorize(true, tcp(443, "172.31.0.10/32"));
        List<SecurityGroupRule> before = rules(group);
        assertEquals(4, before.size());

        for (List<IpPermission> named : List.of(
                List.of(tcp(443, "172.31.0.99/32")),
                List.of(tcp(443, "172.31.0.10/32"), tcp(443, "172.31.0.99/32")),
                List.of(tcp(443, "172.31.0.10/32").toBuilder().ipRanges(range -> range.cidrIp("172.31.0.10/32"),
                        range -> range.cidrIp("172.31.0.99/32")).build()),
                List.of(permission("-1", null, null, "::/0")),
                List.of(tcp(443, "172.31.0.10/32"), tcp(443, group)))) {
            noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(named)));
            noSuchRule(() -> ec2.revokeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(named)));
            assertEquals(before, rules(group));
        }
        noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.10/32")));
        assertEquals(before, rules(group));

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(tcp(443, "172.31.0.10/32"), tcp(443, peerGroup)));
        noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(tcp(443, "172.31.0.10/32"))));
        assertTrue(rules(group).stream().allMatch(SecurityGroupRule::isEgress));
    }

    /** A request naming rules by id and by permission is one request: a permission the group lacks keeps them all. */
    @Test
    void outsideTheDefaultVpcAMissingPermissionAlsoKeepsTheRulesNamedById() {
        String rule = authorize(false, tcp(443, "172.31.0.10/32")).getFirst().securityGroupRuleId();

        noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(rule)
                .ipPermissions(tcp(443, "172.31.0.99/32"))));
        assertEquals(List.of("172.31.0.10/32"), ingressBlocks());

        RevokeSecurityGroupIngressResponse both = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .securityGroupRuleIds(rule).ipPermissions(tcp(443, "172.31.0.10/32")));
        assertEquals(List.of(rule), both.revokedSecurityGroupRules().stream()
                .map(RevokedSecurityGroupRule::securityGroupRuleId).toList());
        assertEquals(List.of(), ingressBlocks());
    }

    /** A description change of a rule the group lacks is refused in the same words. */
    @Test
    void aDescriptionOfARuleTheGroupLacksIsRefusedInTheSameWords() {
        noSuchRule(() -> ec2.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupId(group)
                .ipPermissions(permission("tcp", 443, 443, "172.31.0.99/32", "no such rule"))));
    }

    @Test
    void aDuplicateRuleNamesItsPeerProtocolAndPorts() {
        authorize(true, tcp(443, "172.31.0.10/32"));

        assertDuplicate("172.31.0.10/32, TCP, from port: 443, to port: 443",
                () -> authorize(true, tcp(443, "172.31.0.10/32")));
    }

    @Test
    void aGroupAnotherReferencesCannotBeDeletedAndTheMessageNamesTheGroup() {
        authorize(true, tcp(443, peerGroup));

        assertAwsError("DependencyViolation", 400, "resource " + peerGroup + " has a dependent object",
                () -> ec2.deleteSecurityGroup(request -> request.groupId(peerGroup)));
        ec2.revokeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(tcp(443, peerGroup)));
    }

    /** AWS reports the default all-traffic egress rule's ports as -1. */
    @Test
    void theDefaultAllTrafficEgressIsRevokedWithPortsMinusOne() {
        RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(permission("-1", null, null, "0.0.0.0/0")));

        assertEquals(1, response.revokedSecurityGroupRules().size());
        RevokedSecurityGroupRule revoked = response.revokedSecurityGroupRules().getFirst();
        assertEquals("-1", revoked.ipProtocol());
        assertEquals(-1, revoked.fromPort());
        assertEquals(-1, revoked.toPort());
        assertEquals("0.0.0.0/0", revoked.cidrIpv4());
    }

    /** Several permissions are reported in the order the request named them. */
    @Test
    void severalRevokedRulesComeBackInRequestOrder() {
        authorize(true, tcp(80, "172.31.0.11/32"), tcp(8443, "172.31.0.0/16"));

        for (List<String> order : List.of(List.of("172.31.0.11/32", "0.0.0.0/0", "172.31.0.0/16"),
                List.of("172.31.0.0/16", "172.31.0.11/32", "0.0.0.0/0"))) {
            List<IpPermission> permissions = order.stream().map(block -> switch (block) {
                case "172.31.0.11/32" -> tcp(80, block);
                case "172.31.0.0/16" -> tcp(8443, block);
                default -> permission("-1", null, null, block);
            }).toList();

            RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(
                    request -> request.groupId(group).ipPermissions(permissions));

            assertEquals(order, response.revokedSecurityGroupRules().stream()
                    .map(RevokedSecurityGroupRule::cidrIpv4).toList());
            authorize(true, permissions.toArray(IpPermission[]::new));
        }
    }

    /**
     * In the default VPC, one permission naming a held block and an unknown one revokes the held rule and lists only
     * the unknown block, with the permission's protocol and ports; a held group plus an unknown block splits the same
     * way.
     */
    @Test
    void inTheDefaultVpcAPermissionWithAKnownAndAnUnknownSourceIsSplitPerSource() {
        String target = newGroup(null, "target");
        String peer = newGroup(null, "peer");
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(tcp(9000, "172.31.0.30/32"), tcp(9001, peer)));

        RevokeSecurityGroupEgressResponse cidrs = ec2.revokeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(tcp(9000, "172.31.0.30/32").toBuilder().ipRanges(range -> range.cidrIp("172.31.0.30/32"),
                        range -> range.cidrIp("172.31.0.31/32")).build()));

        assertEquals(List.of("172.31.0.30/32"), cidrs.revokedSecurityGroupRules().stream()
                .map(RevokedSecurityGroupRule::cidrIpv4).toList());
        assertEquals(1, cidrs.unknownIpPermissions().size());
        IpPermission unknown = cidrs.unknownIpPermissions().getFirst();
        assertEquals("tcp", unknown.ipProtocol());
        assertEquals(9000, unknown.fromPort());
        assertEquals(9000, unknown.toPort());
        assertEquals(List.of("172.31.0.31/32"), unknown.ipRanges().stream().map(IpRange::cidrIp).toList());
        assertTrue(unknown.userIdGroupPairs().isEmpty());

        RevokeSecurityGroupEgressResponse mixed = ec2.revokeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(tcp(9001, peer).toBuilder().ipRanges(range -> range.cidrIp("172.31.0.32/32")).build()));

        assertEquals(List.of(peer), mixed.revokedSecurityGroupRules().stream()
                .map(RevokedSecurityGroupRule::referencedGroupId).toList());
        assertEquals(List.of("172.31.0.32/32"), mixed.unknownIpPermissions().getFirst().ipRanges().stream()
                .map(IpRange::cidrIp).toList());
        assertTrue(mixed.unknownIpPermissions().getFirst().userIdGroupPairs().isEmpty());
    }

    /**
     * A revoke naming only a protocol and ports is a 200 that removes nothing and lists nothing; naming neither
     * permissions nor rule ids is MissingParameter.
     */
    @Test
    void aRevokeWithoutSourcesRemovesNothing() {
        authorize(false, tcp(9100, "172.31.0.40/32"));

        RevokeSecurityGroupIngressResponse response = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(permission -> permission.ipProtocol("tcp").fromPort(9100).toPort(9100)));

        assertTrue(response.returnValue());
        assertTrue(response.revokedSecurityGroupRules().isEmpty());
        assertTrue(response.unknownIpPermissions().isEmpty());
        assertEquals(1, rules(false).size());

        assertAwsError("MissingParameter", 400, "Either 'ipPermissions' or 'securityGroupRuleIds' should be provided.",
                () -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group)));
    }

    /** Every measured duplicate shape. */
    @Test
    void aDuplicateNamesEachMeasuredPeerAndTraffic() {
        IpPermission ingress = tcp(22, "172.31.0.20/32");
        IpPermission udp = permission("udp", 53, 53, "172.31.0.21/32");
        IpPermission peer = tcp(443, peerGroup);
        IpPermission icmp = permission("icmp", 8, -1, "172.31.0.22/32");
        IpPermission ipv6 = tcp(443, "::/0");
        IpPermission all = permission("-1", null, null, "0.0.0.0/0");
        authorize(false, ingress);
        authorize(true, udp, peer, icmp, ipv6);

        assertDuplicate("172.31.0.20/32, TCP, from port: 22, to port: 22", () -> authorize(false, ingress));
        assertDuplicate("172.31.0.21/32, UDP, from port: 53, to port: 53", () -> authorize(true, udp));
        assertDuplicate(peerGroup + ", TCP, from port: 443, to port: 443", () -> authorize(true, peer));
        assertDuplicate("172.31.0.22/32, ICMP, type: 8, code: ALL", () -> authorize(true, icmp));
        assertDuplicate("::/0, TCP, from port: 443, to port: 443", () -> authorize(true, ipv6));
        assertDuplicate("0.0.0.0/0, ALL", () -> authorize(true, all));
    }

    /** A group an interface still holds is the same DependencyViolation, by id or by name (follow-up 4). */
    @Test
    void aGroupAnInterfaceHoldsCannotBeDeleted() {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.94.1.0/24")).subnet().subnetId();
        String eni = ec2.createNetworkInterface(request -> request.subnetId(subnet).groups(peerGroup))
                .networkInterface().networkInterfaceId();
        assertAwsError("DependencyViolation", 400, "resource " + peerGroup + " has a dependent object",
                () -> ec2.deleteSecurityGroup(request -> request.groupId(peerGroup)));
        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
        ec2.deleteSubnet(request -> request.subnetId(subnet));
    }

    /**
     * The legacy top-level form ({@code IpProtocol}, {@code FromPort}, {@code ToPort}, {@code CidrIp}, as boto3's
     * flat arguments send it) authorizes and revokes one inbound permission, as the EC2 API reference documents for
     * both calls.
     */
    @Test
    void theLegacyTopLevelFormAuthorizesAndRevokesOneInboundPermission() {
        List<SecurityGroupRule> created = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.50/32")).securityGroupRules();

        assertEquals(1, created.size());
        SecurityGroupRule rule = created.getFirst();
        assertFalse(rule.isEgress());
        assertEquals("tcp", rule.ipProtocol());
        assertEquals(22, rule.fromPort());
        assertEquals(22, rule.toPort());
        assertEquals("172.31.0.50/32", rule.cidrIpv4());
        assertAwsError("InvalidPermission.Duplicate", 400,
                () -> ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipProtocol("tcp").fromPort(22)
                        .toPort(22).cidrIp("172.31.0.50/32")));

        RevokeSecurityGroupIngressResponse revoked = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.50/32"));

        assertTrue(revoked.returnValue());
        assertEquals(List.of(rule.securityGroupRuleId()), revoked.revokedSecurityGroupRules().stream()
                .map(RevokedSecurityGroupRule::securityGroupRuleId).toList());
        assertTrue(revoked.unknownIpPermissions().isEmpty());
        assertEquals(List.of(), rules(false));
    }

    /** A sourceless revoke the group holds nothing for is a 200 that lists nothing. */
    @Test
    void aSourcelessRevokeOfNothingHeldListsNothing() {
        RevokeSecurityGroupIngressResponse ingress = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(permission -> permission.ipProtocol("tcp").fromPort(4444).toPort(4444)));
        RevokeSecurityGroupEgressResponse egress = ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(permission -> permission.ipProtocol("udp").fromPort(5555).toPort(5555)));

        assertTrue(ingress.returnValue());
        assertTrue(ingress.revokedSecurityGroupRules().isEmpty());
        assertTrue(ingress.unknownIpPermissions().isEmpty());
        assertTrue(egress.returnValue());
        assertTrue(egress.revokedSecurityGroupRules().isEmpty());
        assertTrue(egress.unknownIpPermissions().isEmpty());
    }

    /**
     * An authorize naming a held rule beside new ones is refused whole, in one permission or across two, and adds
     * nothing.
     */
    @Test
    void anAuthorizeNamingAHeldRuleAddsNothing() {
        IpPermission held = tcp(30, "172.31.0.60/32");
        authorize(false, held);

        String duplicate = "172.31.0.60/32, TCP, from port: 30, to port: 30";
        assertDuplicate(duplicate, () -> authorize(false, held.toBuilder().ipRanges(
                range -> range.cidrIp("172.31.0.60/32"), range -> range.cidrIp("172.31.0.61/32")).build()));
        assertDuplicate(duplicate, () -> authorize(false, tcp(31, "172.31.0.62/32"), held));
        assertEquals(List.of("172.31.0.60/32"), ingressBlocks());
    }

    /** The legacy form's edges, as measured. */
    @Test
    void theLegacyTopLevelFormFollowsTheMeasuredEdges() {
        assertAwsError("UnknownParameter", 400, "The parameter CidrIp is not recognized",
                () -> ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipProtocol("tcp").fromPort(443)
                        .toPort(443).cidrIp("172.31.0.70/32")));
        assertAwsError("UnknownParameter", 400, () -> ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(443).toPort(443).cidrIp("172.31.0.70/32")));

        assertAwsError("InvalidParameterCombination", 400,
                "The parameter 'ipPermissions' may not be used in combination with 'ipProtocol'.",
                () -> ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                        .ipPermissions(tcp(443, "172.31.0.71/32")).ipProtocol("tcp").fromPort(22).toPort(22)
                        .cidrIp("172.31.0.72/32")));

        assertAwsError("InvalidParameterValue", 400,
                "Invalid value 'null' for protocol. VPC security group rules must specify protocols explicitly.",
                () -> ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).cidrIp("172.31.0.73/32")));

        assertTrue(ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(23).toPort(23)).securityGroupRules().isEmpty());
        RevokeSecurityGroupIngressResponse noBlock = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(23).toPort(23));
        assertTrue(noBlock.returnValue());
        assertTrue(noBlock.revokedSecurityGroupRules().isEmpty());
        assertEquals(List.of(), ingressBlocks());

        String target = newGroup(null, "target");
        RevokeSecurityGroupIngressResponse unknown = ec2.revokeSecurityGroupIngress(request -> request.groupId(target)
                .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.51/32"));
        assertEquals(1, unknown.unknownIpPermissions().size());
        assertEquals("172.31.0.51/32", unknown.unknownIpPermissions().getFirst().ipRanges().getFirst().cidrIp());
        assertTrue(unknown.revokedSecurityGroupRules().isEmpty());
    }

    /**
     * A source group named alone admits TCP and UDP 1-65535 and all ICMP from it, and revokes the same three. AWS
     * measured this with both groups in the default VPC, where a group name resolves; outside it the name is not
     * found.
     */
    @Test
    void theLegacySourceGroupNameAdmitsEveryProtocolFromThatGroup() {
        String target = newGroup(null, "target");
        String source = newGroup(null, "source");
        List<SecurityGroupRule> created = ec2.authorizeSecurityGroupIngress(request -> request.groupId(target)
                .sourceSecurityGroupName("source")).securityGroupRules();

        assertEquals(List.of("icmp:-1:-1", "tcp:1:65535", "udp:1:65535"), created.stream()
                .map(rule -> rule.ipProtocol() + ":" + rule.fromPort() + ":" + rule.toPort()).sorted().toList());
        assertTrue(created.stream().allMatch(rule -> source.equals(rule.referencedGroupInfo().groupId())));

        RevokeSecurityGroupIngressResponse revoked = ec2.revokeSecurityGroupIngress(request -> request
                .groupId(target).sourceSecurityGroupName("source"));
        assertEquals(3, revoked.revokedSecurityGroupRules().size());
        assertTrue(revoked.revokedSecurityGroupRules().stream()
                .allMatch(rule -> source.equals(rule.referencedGroupId())));
    }

    /** The same name outside the default VPC is not found there, and nothing is authorized. */
    @Test
    void theLegacySourceGroupNameDoesNotResolveOutsideTheDefaultVpc() {
        assertAwsError("InvalidGroup.NotFound", 400,
                () -> ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                        .sourceSecurityGroupName("peer")));
        assertEquals(List.of(), rules(false));
    }

    private static void noSuchRule(Executable operation) {
        assertAwsError("InvalidPermission.NotFound", 400, "The specified rule does not exist in this security group.",
                operation);
    }

    private List<String> ingressBlocks() {
        return rules(false).stream().map(SecurityGroupRule::cidrIpv4).sorted().toList();
    }
}
