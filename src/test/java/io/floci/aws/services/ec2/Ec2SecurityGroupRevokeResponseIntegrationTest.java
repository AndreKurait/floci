package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.Ipv6Range;
import software.amazon.awssdk.services.ec2.model.RevokeSecurityGroupEgressResponse;
import software.amazon.awssdk.services.ec2.model.RevokeSecurityGroupIngressResponse;
import software.amazon.awssdk.services.ec2.model.RevokedSecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
class Ec2SecurityGroupRevokeResponseIntegrationTest {

    private final String name = "revoke-response-" + UUID.randomUUID();
    private Ec2Client ec2;
    private String vpc;
    private String group;
    private String peerGroup;
    private final List<String> defaultVpcGroups = new ArrayList<>();

    @BeforeEach
    void createGroups() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.94.0.0/16")).vpc().vpcId();
        group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name)
                .description("Revoke response target")).groupId();
        peerGroup = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name + "-peer")
                .description("Referenced peer")).groupId();
    }

    @AfterEach
    void cleanup() {
        try {
            defaultVpcGroups.forEach(created -> ec2.deleteSecurityGroup(request -> request.groupId(created)));
            ec2.deleteSecurityGroup(request -> request.groupId(group));
            ec2.deleteSecurityGroup(request -> request.groupId(peerGroup));
            ec2.deleteVpc(request -> request.vpcId(vpc));
        } finally {
            ec2.close();
        }
    }

    @Test
    void revokingByPermissionNamesTheRemovedRuleWithItsDescription() {
        SecurityGroupRule created = ec2.authorizeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.10/32", "one host"))).securityGroupRules().getFirst();

        RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.10/32", null)));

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
        SecurityGroupRule created = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup).description("peer sg").build())
                        .build())).securityGroupRules().getFirst();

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
        String target = groupInTheDefaultVpc("target");
        RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(9999).toPort(9999)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.99/32").build()).build()));

        assertTrue(response.returnValue());
        assertTrue(response.revokedSecurityGroupRules().isEmpty());
        assertEquals(1, response.unknownIpPermissions().size());
        IpPermission unknown = response.unknownIpPermissions().getFirst();
        assertEquals("tcp", unknown.ipProtocol());
        assertEquals(9999, unknown.fromPort());
        assertEquals(9999, unknown.toPort());
        assertEquals("172.31.0.99/32", unknown.ipRanges().getFirst().cidrIp());
        assertEquals(1, ec2.describeSecurityGroupRules(request -> request.filters(f -> f.name("group-id")
                .values(target))).securityGroupRules().stream().filter(SecurityGroupRule::isEgress).count());
    }

    @Test
    void inTheDefaultVpcARevokeOfAKnownAndAnUnknownPermissionRemovesTheOneAndReportsTheOther() {
        String target = groupInTheDefaultVpc("target");
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(target)
                .ipPermissions(cidr("172.31.0.10/32", null)));

        RevokeSecurityGroupIngressResponse response = ec2.revokeSecurityGroupIngress(request -> request
                .groupId(target).ipPermissions(cidr("172.31.0.10/32", null),
                        IpPermission.builder().ipProtocol("udp").fromPort(53).toPort(53)
                                .ipRanges(IpRange.builder().cidrIp("172.31.0.11/32").build()).build()));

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
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                cidr("172.31.0.10/32", null), reference(peerGroup)));
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(
                cidr("172.31.0.10/32", null)));
        List<SecurityGroupRule> before = rules(group);
        assertEquals(4, before.size());

        for (List<IpPermission> named : List.of(
                List.of(cidr("172.31.0.99/32", null)),
                List.of(cidr("172.31.0.10/32", null), cidr("172.31.0.99/32", null)),
                List.of(cidr("172.31.0.10/32", null).toBuilder().ipRanges(
                        IpRange.builder().cidrIp("172.31.0.10/32").build(),
                        IpRange.builder().cidrIp("172.31.0.99/32").build()).build()),
                List.of(IpPermission.builder().ipProtocol("-1")
                        .ipv6Ranges(Ipv6Range.builder().cidrIpv6("::/0").build()).build()),
                List.of(cidr("172.31.0.10/32", null), reference(group)))) {
            noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(named)));
            noSuchRule(() -> ec2.revokeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(named)));
            assertEquals(before, rules(group));
        }
        noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.10/32")));
        assertEquals(before, rules(group));

        ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.10/32", null), reference(peerGroup)));
        noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.10/32", null))));
        assertTrue(rules(group).stream().allMatch(SecurityGroupRule::isEgress));
    }

    /** A request naming rules by id and by permission is one request: a permission the group lacks keeps them all. */
    @Test
    void outsideTheDefaultVpcAMissingPermissionAlsoKeepsTheRulesNamedById() {
        String rule = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.10/32", null))).securityGroupRules().getFirst().securityGroupRuleId();

        noSuchRule(() -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(rule)
                .ipPermissions(cidr("172.31.0.99/32", null))));
        assertEquals(List.of("172.31.0.10/32"), ingressBlocks());

        RevokeSecurityGroupIngressResponse both = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .securityGroupRuleIds(rule).ipPermissions(cidr("172.31.0.10/32", null)));
        assertEquals(List.of(rule), both.revokedSecurityGroupRules().stream()
                .map(RevokedSecurityGroupRule::securityGroupRuleId).toList());
        assertEquals(List.of(), ingressBlocks());
    }

    /** A description change of a rule the group lacks is refused in the same words. */
    @Test
    void aDescriptionOfARuleTheGroupLacksIsRefusedInTheSameWords() {
        noSuchRule(() -> ec2.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.99/32", "no such rule"))));
    }

    @Test
    void aDuplicateRuleNamesItsPeerProtocolAndPorts() {
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(cidr("172.31.0.10/32", null)));

        Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupEgress(request ->
                request.groupId(group).ipPermissions(cidr("172.31.0.10/32", null))));

        assertEquals("InvalidPermission.Duplicate", error.awsErrorDetails().errorCode());
        assertEquals("the specified rule \"peer: 172.31.0.10/32, TCP, from port: 443, to port: 443, ALLOW\" "
                + "already exists", error.awsErrorDetails().errorMessage());
    }

    @Test
    void aGroupAnotherReferencesCannotBeDeletedAndTheMessageNamesTheGroup() {
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup).build()).build()));

        Ec2Exception error = assertThrows(Ec2Exception.class,
                () -> ec2.deleteSecurityGroup(request -> request.groupId(peerGroup)));

        assertEquals("DependencyViolation", error.awsErrorDetails().errorCode());
        assertEquals("resource " + peerGroup + " has a dependent object", error.awsErrorDetails().errorMessage());
        ec2.revokeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup).build()).build()));
    }

    /** AWS reports the default all-traffic egress rule's ports as -1. */
    @Test
    void theDefaultAllTrafficEgressIsRevokedWithPortsMinusOne() {
        RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(IpPermission.builder().ipProtocol("-1")
                        .ipRanges(IpRange.builder().cidrIp("0.0.0.0/0").build()).build()));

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
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(80).toPort(80)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.11/32").build()).build(),
                IpPermission.builder().ipProtocol("tcp").fromPort(8443).toPort(8443)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.0/16").build()).build()));

        for (List<String> order : List.of(List.of("172.31.0.11/32", "0.0.0.0/0", "172.31.0.0/16"),
                List.of("172.31.0.0/16", "172.31.0.11/32", "0.0.0.0/0"))) {
            List<IpPermission> permissions = order.stream().map(block -> switch (block) {
                case "172.31.0.11/32" -> IpPermission.builder().ipProtocol("tcp").fromPort(80).toPort(80)
                        .ipRanges(IpRange.builder().cidrIp(block).build()).build();
                case "172.31.0.0/16" -> IpPermission.builder().ipProtocol("tcp").fromPort(8443).toPort(8443)
                        .ipRanges(IpRange.builder().cidrIp(block).build()).build();
                default -> IpPermission.builder().ipProtocol("-1")
                        .ipRanges(IpRange.builder().cidrIp(block).build()).build();
            }).toList();

            RevokeSecurityGroupEgressResponse response = ec2.revokeSecurityGroupEgress(
                    request -> request.groupId(group).ipPermissions(permissions));

            assertEquals(order, response.revokedSecurityGroupRules().stream()
                    .map(RevokedSecurityGroupRule::cidrIpv4).toList());
            ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(permissions));
        }
    }

    /**
     * In the default VPC, one permission naming a held block and an unknown one revokes the held rule and lists only
     * the unknown block, with the permission's protocol and ports; a held group plus an unknown block splits the same
     * way.
     */
    @Test
    void inTheDefaultVpcAPermissionWithAKnownAndAnUnknownSourceIsSplitPerSource() {
        String target = groupInTheDefaultVpc("target");
        String peer = groupInTheDefaultVpc("peer");
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(target).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(9000).toPort(9000)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.30/32").build()).build(),
                IpPermission.builder().ipProtocol("tcp").fromPort(9001).toPort(9001)
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peer).build()).build()));

        RevokeSecurityGroupEgressResponse cidrs = ec2.revokeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(9000).toPort(9000)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.30/32").build(),
                                IpRange.builder().cidrIp("172.31.0.31/32").build()).build()));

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
                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(9001).toPort(9001)
                        .userIdGroupPairs(UserIdGroupPair.builder().groupId(peer).build())
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.32/32").build()).build()));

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
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(9100).toPort(9100)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.40/32").build()).build()));

        RevokeSecurityGroupIngressResponse response = ec2.revokeSecurityGroupIngress(request -> request
                .groupId(group).ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(9100).toPort(9100)
                        .build()));

        assertTrue(response.returnValue());
        assertTrue(response.revokedSecurityGroupRules().isEmpty());
        assertTrue(response.unknownIpPermissions().isEmpty());
        assertEquals(1, ec2.describeSecurityGroupRules(request -> request.filters(f -> f.name("group-id")
                .values(group))).securityGroupRules().stream().filter(rule -> !rule.isEgress()).count());

        Ec2Exception missing = assertThrows(Ec2Exception.class,
                () -> ec2.revokeSecurityGroupIngress(request -> request.groupId(group)));
        assertEquals("MissingParameter", missing.awsErrorDetails().errorCode());
        assertEquals("Either 'ipPermissions' or 'securityGroupRuleIds' should be provided.",
                missing.awsErrorDetails().errorMessage());
    }

    /** Every measured duplicate shape. */
    @Test
    void aDuplicateNamesEachMeasuredPeerAndTraffic() {
        IpPermission ingress = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .ipRanges(IpRange.builder().cidrIp("172.31.0.20/32").build()).build();
        IpPermission udp = IpPermission.builder().ipProtocol("udp").fromPort(53).toPort(53)
                .ipRanges(IpRange.builder().cidrIp("172.31.0.21/32").build()).build();
        IpPermission peer = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .userIdGroupPairs(UserIdGroupPair.builder().groupId(peerGroup).build()).build();
        IpPermission icmp = IpPermission.builder().ipProtocol("icmp").fromPort(8).toPort(-1)
                .ipRanges(IpRange.builder().cidrIp("172.31.0.22/32").build()).build();
        IpPermission ipv6 = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .ipv6Ranges(Ipv6Range.builder().cidrIpv6("::/0").build()).build();
        IpPermission all = IpPermission.builder().ipProtocol("-1")
                .ipRanges(IpRange.builder().cidrIp("0.0.0.0/0").build()).build();
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(udp, peer, icmp, ipv6));

        assertEquals("the specified rule \"peer: 172.31.0.20/32, TCP, from port: 22, to port: 22, ALLOW\" "
                + "already exists", duplicate(() -> ec2.authorizeSecurityGroupIngress(request -> request
                        .groupId(group).ipPermissions(ingress))));
        assertEquals("the specified rule \"peer: 172.31.0.21/32, UDP, from port: 53, to port: 53, ALLOW\" "
                + "already exists", duplicateEgress(udp));
        assertEquals("the specified rule \"peer: " + peerGroup + ", TCP, from port: 443, to port: 443, ALLOW\" "
                + "already exists", duplicateEgress(peer));
        assertEquals("the specified rule \"peer: 172.31.0.22/32, ICMP, type: 8, code: ALL, ALLOW\" already exists",
                duplicateEgress(icmp));
        assertEquals("the specified rule \"peer: ::/0, TCP, from port: 443, to port: 443, ALLOW\" already exists",
                duplicateEgress(ipv6));
        assertEquals("the specified rule \"peer: 0.0.0.0/0, ALL, ALLOW\" already exists", duplicateEgress(all));
    }

    /** A group an interface still holds is the same DependencyViolation, by id or by name (follow-up 4). */
    @Test
    void aGroupAnInterfaceHoldsCannotBeDeleted() {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.94.1.0/24")).subnet().subnetId();
        String eni = ec2.createNetworkInterface(request -> request.subnetId(subnet).groups(peerGroup))
                .networkInterface().networkInterfaceId();
        try {
            Ec2Exception byId = assertThrows(Ec2Exception.class,
                    () -> ec2.deleteSecurityGroup(request -> request.groupId(peerGroup)));
            assertEquals("DependencyViolation", byId.awsErrorDetails().errorCode());
            assertEquals("resource " + peerGroup + " has a dependent object", byId.awsErrorDetails().errorMessage());
        } finally {
            ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
            ec2.deleteSubnet(request -> request.subnetId(subnet));
        }
    }

    private String duplicateEgress(IpPermission permission) {
        return duplicate(() -> ec2.authorizeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(permission)));
    }

    private static String duplicate(Executable operation) {
        Ec2Exception error = assertThrows(Ec2Exception.class, operation);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidPermission.Duplicate", error.awsErrorDetails().errorCode());
        return error.awsErrorDetails().errorMessage();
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
        Ec2Exception duplicate = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request ->
                request.groupId(group).ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.50/32")));
        assertEquals("InvalidPermission.Duplicate", duplicate.awsErrorDetails().errorCode());

        RevokeSecurityGroupIngressResponse revoked = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.50/32"));

        assertTrue(revoked.returnValue());
        assertEquals(List.of(rule.securityGroupRuleId()), revoked.revokedSecurityGroupRules().stream()
                .map(RevokedSecurityGroupRule::securityGroupRuleId).toList());
        assertTrue(revoked.unknownIpPermissions().isEmpty());
        assertTrue(ec2.describeSecurityGroupRules(request -> request.filters(f -> f.name("group-id").values(group)))
                .securityGroupRules().stream().noneMatch(r -> !r.isEgress()));
    }

    /** A sourceless revoke the group holds nothing for is a 200 that lists nothing. */
    @Test
    void aSourcelessRevokeOfNothingHeldListsNothing() {
        RevokeSecurityGroupIngressResponse ingress = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(4444).toPort(4444).build()));
        RevokeSecurityGroupEgressResponse egress = ec2.revokeSecurityGroupEgress(request -> request.groupId(group)
                .ipPermissions(IpPermission.builder().ipProtocol("udp").fromPort(5555).toPort(5555).build()));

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
        IpPermission held = IpPermission.builder().ipProtocol("tcp").fromPort(30).toPort(30)
                .ipRanges(IpRange.builder().cidrIp("172.31.0.60/32").build()).build();
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(held));

        Ec2Exception onePermission = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(
                request -> request.groupId(group).ipPermissions(held.toBuilder().ipRanges(
                        IpRange.builder().cidrIp("172.31.0.60/32").build(),
                        IpRange.builder().cidrIp("172.31.0.61/32").build()).build())));
        Ec2Exception twoPermissions = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(
                request -> request.groupId(group).ipPermissions(
                        IpPermission.builder().ipProtocol("tcp").fromPort(31).toPort(31)
                                .ipRanges(IpRange.builder().cidrIp("172.31.0.62/32").build()).build(), held)));

        for (Ec2Exception error : List.of(onePermission, twoPermissions)) {
            assertEquals("InvalidPermission.Duplicate", error.awsErrorDetails().errorCode());
            assertEquals("the specified rule \"peer: 172.31.0.60/32, TCP, from port: 30, to port: 30, ALLOW\" "
                    + "already exists", error.awsErrorDetails().errorMessage());
        }
        assertEquals(List.of("172.31.0.60/32"), ingressBlocks());
    }

    /** The legacy form's edges, as measured. */
    @Test
    void theLegacyTopLevelFormFollowsTheMeasuredEdges() {
        Ec2Exception outbound = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupEgress(request ->
                request.groupId(group).ipProtocol("tcp").fromPort(443).toPort(443).cidrIp("172.31.0.70/32")));
        assertEquals("UnknownParameter", outbound.awsErrorDetails().errorCode());
        assertEquals("The parameter CidrIp is not recognized", outbound.awsErrorDetails().errorMessage());
        Ec2Exception outboundRevoke = assertThrows(Ec2Exception.class, () -> ec2.revokeSecurityGroupEgress(request ->
                request.groupId(group).ipProtocol("tcp").fromPort(443).toPort(443).cidrIp("172.31.0.70/32")));
        assertEquals("UnknownParameter", outboundRevoke.awsErrorDetails().errorCode());

        Ec2Exception mixed = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request ->
                request.groupId(group).ipPermissions(cidr("172.31.0.71/32", null))
                        .ipProtocol("tcp").fromPort(22).toPort(22).cidrIp("172.31.0.72/32")));
        assertEquals("InvalidParameterCombination", mixed.awsErrorDetails().errorCode());
        assertEquals("The parameter 'ipPermissions' may not be used in combination with 'ipProtocol'.",
                mixed.awsErrorDetails().errorMessage());

        Ec2Exception noProtocol = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request ->
                request.groupId(group).cidrIp("172.31.0.73/32")));
        assertEquals("InvalidParameterValue", noProtocol.awsErrorDetails().errorCode());
        assertEquals("Invalid value 'null' for protocol. VPC security group rules must specify protocols explicitly.",
                noProtocol.awsErrorDetails().errorMessage());

        assertTrue(ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(23).toPort(23)).securityGroupRules().isEmpty());
        RevokeSecurityGroupIngressResponse noBlock = ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                .ipProtocol("tcp").fromPort(23).toPort(23));
        assertTrue(noBlock.returnValue());
        assertTrue(noBlock.revokedSecurityGroupRules().isEmpty());
        assertEquals(List.of(), ingressBlocks());

        String target = groupInTheDefaultVpc("target");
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
        String target = ec2.createSecurityGroup(request -> request.groupName(name + "-default")
                .description("Legacy form target in the default VPC")).groupId();
        String sourceName = name + "-default-peer";
        String source = ec2.createSecurityGroup(request -> request.groupName(sourceName)
                .description("Legacy form source in the default VPC")).groupId();
        try {
            List<SecurityGroupRule> created = ec2.authorizeSecurityGroupIngress(request -> request.groupId(target)
                    .sourceSecurityGroupName(sourceName)).securityGroupRules();

            assertEquals(List.of("icmp:-1:-1", "tcp:1:65535", "udp:1:65535"), created.stream()
                    .map(rule -> rule.ipProtocol() + ":" + rule.fromPort() + ":" + rule.toPort()).sorted().toList());
            assertTrue(created.stream().allMatch(rule -> source.equals(rule.referencedGroupInfo().groupId())));

            RevokeSecurityGroupIngressResponse revoked = ec2.revokeSecurityGroupIngress(request -> request
                    .groupId(target).sourceSecurityGroupName(sourceName));
            assertEquals(3, revoked.revokedSecurityGroupRules().size());
            assertTrue(revoked.revokedSecurityGroupRules().stream()
                    .allMatch(rule -> source.equals(rule.referencedGroupId())));
        } finally {
            ec2.deleteSecurityGroup(request -> request.groupId(target));
            ec2.deleteSecurityGroup(request -> request.groupId(source));
        }
    }

    /** The same name outside the default VPC is not found there, and nothing is authorized. */
    @Test
    void theLegacySourceGroupNameDoesNotResolveOutsideTheDefaultVpc() {
        Ec2Exception missing = assertThrows(Ec2Exception.class, () -> ec2.authorizeSecurityGroupIngress(request ->
                request.groupId(group).sourceSecurityGroupName(name + "-peer")));

        assertEquals("InvalidGroup.NotFound", missing.awsErrorDetails().errorCode());
        assertTrue(ec2.describeSecurityGroupRules(request -> request.filters(f -> f.name("group-id").values(group)))
                .securityGroupRules().stream().noneMatch(rule -> !rule.isEgress()));
    }

    /** A group in the account's default VPC, taken away with the others. */
    private String groupInTheDefaultVpc(String purpose) {
        String created = ec2.createSecurityGroup(request -> request.groupName(name + "-default-" + purpose)
                .description("Revoke response in the default VPC")).groupId();
        defaultVpcGroups.add(created);
        return created;
    }

    private static void noSuchRule(Executable operation) {
        assertAwsError("InvalidPermission.NotFound", 400, "The specified rule does not exist in this security group.",
                operation);
    }

    private static IpPermission reference(String peer) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .userIdGroupPairs(UserIdGroupPair.builder().groupId(peer).build()).build();
    }

    private List<SecurityGroupRule> rules(String of) {
        return ec2.describeSecurityGroupRules(request -> request.filters(f -> f.name("group-id").values(of)))
                .securityGroupRules();
    }

    private List<String> ingressBlocks() {
        return ec2.describeSecurityGroupRules(request -> request.filters(f -> f.name("group-id").values(group)))
                .securityGroupRules().stream().filter(rule -> !rule.isEgress())
                .map(SecurityGroupRule::cidrIpv4).sorted().toList();
    }

    private static IpPermission cidr(String block, String description) {
        IpRange.Builder range = IpRange.builder().cidrIp(block);
        if (description != null) {
            range.description(description);
        }
        return IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443).ipRanges(range.build()).build();
    }
}
