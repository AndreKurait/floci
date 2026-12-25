package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleRequest;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRuleUpdate;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What ModifySecurityGroupRules changes beside a description. AWS's answers for a new port and for an unknown rule are
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_op_contract_modify_security_group_rules.py">
 * recorded</a>.
 */
@QuarkusTest
class Ec2ModifySecurityGroupRulesIntegrationTest {

    private static final String PEER = "10.96.1.0/24";

    private Ec2Client ec2;
    private String vpc;
    private String group;

    @BeforeEach
    void createGroup() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.96.0.0/16")).vpc().vpcId();
        group = newGroup();
    }

    @AfterEach
    void cleanup() {
        try (Ec2Client client = ec2) {
            client.deleteSecurityGroup(request -> request.groupId(group));
            client.deleteVpc(request -> request.vpcId(vpc));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRuleAdmitsItsNewPortInPlaceOfTheOldOne(boolean egress) {
        String rule = authorize(egress, tcp(80, PEER));
        ec2.createTags(request -> request.resources(rule).tags(Tag.builder().key("team").value("web").build()));
        String other = authorize(egress, tcp(80, "10.96.2.0/24"));

        assertTrue(modify(rule, to -> to.ipProtocol("tcp").fromPort(443).toPort(443).cidrIpv4(PEER)
                .description("updated-to-443")));

        SecurityGroupRule changed = rule(rule);
        assertEquals("tcp 443 443 " + PEER, described(changed));
        assertEquals("updated-to-443", changed.description());
        assertEquals("web", changed.tags().getFirst().value());
        assertEquals(egress, changed.isEgress());
        assertEquals("tcp 80 80 10.96.2.0/24", described(rule(other)));
        assertEquals(List.of("tcp 80 80 [10.96.2.0/24]", "tcp 443 443 [" + PEER + "]"), permissions(egress));
        assertAwsError("InvalidPermission.Duplicate", 400, () -> authorize(egress, tcp(443, PEER)));
        authorize(egress, tcp(80, PEER));
    }

    @Test
    void whatAnUpdateLeavesOutIsNotKept() {
        String rule = authorize(false, tcp(80, PEER));
        modify(rule, to -> to.description("web"));
        assertEquals("tcp 80 80 " + PEER, described(rule(rule)));
        assertEquals("web", rule(rule).description());

        modify(rule, to -> to.ipProtocol("ALL").cidrIpv4("10.96.3.7/24"));

        assertEquals("-1 -1 -1 10.96.3.0/24", described(rule(rule)));
        assertNull(rule(rule).description());
        assertEquals(List.of("-1 null null [10.96.3.0/24]"), permissions(false));
    }

    @Test
    void everyTypeOfSourceCanBeAnotherOneOfItsType() {
        String peer = newGroup();
        String list = prefixList("first", 1);
        String second = prefixList("second", 1);
        try {
            String ipv6 = authorize(false, tcp(80, null).toBuilder()
                    .ipv6Ranges(range -> range.cidrIpv6("2001:db8:1::/48")).build());
            String listed = authorize(false, tcp(80, null).toBuilder()
                    .prefixListIds(source -> source.prefixListId(list)).build());
            String grouped = authorize(false, tcp(80, null).toBuilder()
                    .userIdGroupPairs(source -> source.groupId(group)).build());

            modify(ipv6, to -> to.ipProtocol("tcp").fromPort(81).toPort(81).cidrIpv6("2001:db8:2::/48"));
            modify(listed, to -> to.ipProtocol("tcp").fromPort(82).toPort(82).prefixListId(second));
            modify(grouped, to -> to.ipProtocol("tcp").fromPort(83).toPort(83).referencedGroupId(peer));

            assertEquals("tcp 81 81 2001:db8:2::/48", described(rule(ipv6)));
            assertEquals("tcp 82 82 " + second, described(rule(listed)));
            assertEquals("tcp 83 83 " + peer, described(rule(grouped)));
            assertEquals(List.of("tcp 81 81 [2001:db8:2::/48]", "tcp 82 82 [" + second + "]",
                    "tcp 83 83 [" + peer + "]"), permissions(false));
            ec2.revokeSecurityGroupIngress(request -> request.groupId(group)
                    .securityGroupRuleIds(ipv6, listed, grouped));
            assertEquals(List.of(), permissions(false));
        } finally {
            ec2.deleteSecurityGroup(request -> request.groupId(peer));
            ec2.deleteManagedPrefixList(request -> request.prefixListId(list));
            ec2.deleteManagedPrefixList(request -> request.prefixListId(second));
        }
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "MissingParameter, tcp, 443, 443, -, -, -, -",
            "InvalidParameterCombination, tcp, 443, 443, 10.96.1.0/24, 2001:db8::/32, -, -",
            "InvalidParameterValue, tcp, 443, 443, -, 2001:db8::/32, -, -",
            "InvalidParameterValue, tcp, 443, 443, -, -, pl-63a5400a, -",
            "InvalidParameterValue, tcp, 443, 443, -, -, -, sg-0123456789abcdef0",
            "InvalidParameterValue, tcp, 443, 443, 2001:db8::/32, -, -, -",
            "InvalidParameterValue, tcp, 443, 443, 10.96.1.0/33, -, -, -",
            "InvalidParameterValue, -, 443, 443, 10.96.1.0/24, -, -, -",
            "InvalidParameterValue, tcpp, 443, 443, 10.96.1.0/24, -, -, -",
            "InvalidParameterValue, tcp, -, -, 10.96.1.0/24, -, -, -",
            "InvalidParameterValue, tcp, 443, 80, 10.96.1.0/24, -, -, -",
            "InvalidParameterValue, icmp, -1, 0, 10.96.1.0/24, -, -, -"
    })
    void aRefusedUpdateChangesNoRuleOfItsRequest(String code, String protocol, Integer from, Integer to, String ipv4,
                                                 String ipv6, String list, String reference) {
        String first = authorize(false, tcp(22, PEER));
        String second = authorize(false, tcp(80, PEER));

        assertAwsError(code, 400, () -> ec2.modifySecurityGroupRules(request -> request.groupId(group)
                .securityGroupRules(update(first, valid -> valid.ipProtocol("tcp").fromPort(23).toPort(23)
                                .cidrIpv4(PEER).description("changed")),
                        update(second, refused -> refused.ipProtocol(protocol).fromPort(from).toPort(to).cidrIpv4(ipv4)
                                .cidrIpv6(ipv6).prefixListId(list).referencedGroupId(reference)))));

        assertEquals("tcp 22 22 " + PEER, described(rule(first)));
        assertNull(rule(first).description());
        assertEquals("tcp 80 80 " + PEER, described(rule(second)));
        assertEquals(List.of("tcp 22 22 [" + PEER + "]", "tcp 80 80 [" + PEER + "]"), permissions(false));
    }

    @Test
    void aRuleCannotNameAGroupThatDoesNotExist() {
        String rule = authorize(false, tcp(80, null).toBuilder().userIdGroupPairs(peer -> peer.groupId(group)).build());

        assertAwsError("InvalidGroup.NotFound", 400, () -> modify(rule, to -> to.ipProtocol("tcp").fromPort(80)
                .toPort(80).referencedGroupId("sg-0123456789abcdef0")));

        assertEquals("tcp 80 80 " + group, described(rule(rule)));
    }

    @Test
    void aRuleCannotBecomeAnotherOneOfTheGroupUnlessThatOneChangesToo() {
        String first = authorize(false, tcp(80, PEER));
        String second = authorize(false, tcp(443, PEER));

        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> modify(first,
                to -> to.ipProtocol("tcp").fromPort(443).toPort(443).cidrIpv4(PEER)));
        assertEquals("InvalidPermission.Duplicate", refused.awsErrorDetails().errorCode());
        assertEquals("the specified rule \"peer: " + PEER + ", TCP, from port: 443, to port: 443, ALLOW\" already exists",
                refused.awsErrorDetails().errorMessage());
        assertEquals("tcp 80 80 " + PEER, described(rule(first)));

        ec2.modifySecurityGroupRules(request -> request.groupId(group).securityGroupRules(
                update(first, to -> to.ipProtocol("tcp").fromPort(443).toPort(443).cidrIpv4(PEER).description("first")),
                update(second, to -> to.ipProtocol("tcp").fromPort(80).toPort(80).cidrIpv4(PEER))));

        assertEquals("tcp 443 443 " + PEER, described(rule(first)));
        assertEquals("tcp 80 80 " + PEER, described(rule(second)));
        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(first));
        assertEquals(List.of("tcp 80 80 [" + PEER + "]"), permissions(false));
    }

    @Test
    void aPrefixListCannotTakeTheGroupOverItsQuota() {
        String small = prefixList("small", 1);
        String large = prefixList("large", 61);
        try {
            String rule = authorize(false, tcp(80, null).toBuilder()
                    .prefixListIds(source -> source.prefixListId(small)).build());

            assertAwsError("RulesPerSecurityGroupLimitExceeded", 400, () -> modify(rule,
                    to -> to.ipProtocol("tcp").fromPort(80).toPort(80).prefixListId(large)));

            assertEquals("tcp 80 80 " + small, described(rule(rule)));
            ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(rule));
        } finally {
            ec2.deleteManagedPrefixList(request -> request.prefixListId(small));
            ec2.deleteManagedPrefixList(request -> request.prefixListId(large));
        }
    }

    @Test
    void aDryRunChangesNothing() {
        String rule = authorize(false, tcp(80, PEER));

        assertAwsError("DryRunOperation", 412, () -> ec2.modifySecurityGroupRules(request -> request.groupId(group)
                .dryRun(true).securityGroupRules(update(rule,
                        to -> to.ipProtocol("tcp").fromPort(443).toPort(443).cidrIpv4(PEER)))));

        assertEquals("tcp 80 80 " + PEER, described(rule(rule)));
    }

    private String newGroup() {
        return ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName("modified-" + UUID.randomUUID())
                .description("Changed rules")).groupId();
    }

    private String prefixList(String name, int maxEntries) {
        return ec2.createManagedPrefixList(request -> request.prefixListName(name).addressFamily("IPv4")
                .maxEntries(maxEntries).tagSpecifications(TagSpecification.builder()
                        .resourceType(ResourceType.PREFIX_LIST)
                        .tags(Tag.builder().key("Name").value(name).build()).build())).prefixList().prefixListId();
    }

    private String authorize(boolean egress, IpPermission permission) {
        List<SecurityGroupRule> rules = egress
                ? ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(permission))
                        .securityGroupRules()
                : ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(permission))
                        .securityGroupRules();
        return rules.getFirst().securityGroupRuleId();
    }

    private boolean modify(String rule, Consumer<SecurityGroupRuleRequest.Builder> change) {
        return ec2.modifySecurityGroupRules(request -> request.groupId(group)
                .securityGroupRules(update(rule, change))).returnValue();
    }

    private static SecurityGroupRuleUpdate update(String rule, Consumer<SecurityGroupRuleRequest.Builder> change) {
        return SecurityGroupRuleUpdate.builder().securityGroupRuleId(rule).securityGroupRule(change).build();
    }

    private SecurityGroupRule rule(String id) {
        return ec2.describeSecurityGroupRules(request -> request.securityGroupRuleIds(id)
                        .filters(Filter.builder().name("group-id").values(group).build()))
                .securityGroupRules().getFirst();
    }

    private static String described(SecurityGroupRule rule) {
        String source = rule.cidrIpv4() != null ? rule.cidrIpv4() : rule.cidrIpv6() != null ? rule.cidrIpv6()
                : rule.prefixListId() != null ? rule.prefixListId() : rule.referencedGroupInfo().groupId();
        return rule.ipProtocol() + " " + rule.fromPort() + " " + rule.toPort() + " " + source;
    }

    /** What the group itself admits, without the rule that every group begins with. */
    private List<String> permissions(boolean egress) {
        SecurityGroup described = ec2.describeSecurityGroups(request -> request.groupIds(group)).securityGroups()
                .getFirst();
        return (egress ? described.ipPermissionsEgress() : described.ipPermissions()).stream()
                .filter(permission -> !egress || !"-1".equals(permission.ipProtocol()))
                .map(permission -> permission.ipProtocol() + " " + permission.fromPort() + " " + permission.toPort()
                        + " " + sources(permission)).toList();
    }

    private static List<String> sources(IpPermission permission) {
        if (permission.hasIpRanges() && !permission.ipRanges().isEmpty()) {
            return permission.ipRanges().stream().map(range -> range.cidrIp()).toList();
        }
        if (permission.hasIpv6Ranges() && !permission.ipv6Ranges().isEmpty()) {
            return permission.ipv6Ranges().stream().map(range -> range.cidrIpv6()).toList();
        }
        if (permission.hasPrefixListIds() && !permission.prefixListIds().isEmpty()) {
            return permission.prefixListIds().stream().map(list -> list.prefixListId()).toList();
        }
        return permission.userIdGroupPairs().stream().map(pair -> pair.groupId()).toList();
    }

    private static IpPermission tcp(int port, String cidr) {
        IpPermission.Builder permission = IpPermission.builder().ipProtocol("tcp").fromPort(port).toPort(port);
        return cidr == null ? permission.build() : permission.ipRanges(range -> range.cidrIp(cidr)).build();
    }
}
