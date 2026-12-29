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
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The answers of AWS that {@link SecurityGroupRuleTraffic} names. */
@QuarkusTest
class Ec2SecurityGroupRuleTrafficIntegrationTest {

    private static final String PEER = "198.51.100.0/24";

    private Ec2Client ec2;
    private String vpc;
    private String group;

    @BeforeEach
    void createGroup() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.94.0.0/16")).vpc().vpcId();
        group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName("traffic-" + UUID.randomUUID())
                .description("Rule traffic")).groupId();
    }

    @AfterEach
    void cleanup() {
        try (Ec2Client client = ec2) {
            client.deleteSecurityGroup(request -> request.groupId(group));
            client.deleteVpc(request -> request.vpcId(vpc));
        }
    }

    @ParameterizedTest
    @CsvSource({"TCP, tcp", "6, tcp", "Udp, udp", "17, udp"})
    void aProtocolIsKeptByItsNameHoweverItIsWritten(String written, String kept) {
        IpPermission permission = permission(written, 80, 90);

        assertEquals(List.of(kept + " 80 90"), authorize(permission));

        assertEquals(List.of(kept + " 80 90"), rules());
        assertEquals(List.of(kept + " 80 90"), permissions());
        refused("InvalidPermission.Duplicate", "the specified rule \"peer: " + PEER + ", " + kept.toUpperCase(Locale.ROOT)
                + ", from port: 80, to port: 90, ALLOW\" already exists", permission(kept, 80, 90));
        assertTrue(revoke(permission(kept, 80, 90)));
        assertEquals(List.of(), rules());
    }

    /** Which has no ports. */
    @ParameterizedTest
    @ValueSource(strings = {"all", "ALL", "-1"})
    void allTrafficHasOneFormHoweverItIsWritten(String written) {
        assertEquals(List.of("-1 -1 -1"), authorize(permission(written, 0, 0)));

        assertEquals(List.of("-1 null null"), permissions());
        for (String other : List.of("ALL", "all", "-1")) {
            refused("InvalidPermission.Duplicate", "the specified rule \"peer: " + PEER + ", ALL, ALLOW\" already exists",
                    permission(other, 0, 0));
        }
        assertTrue(revoke(permission("all", null, null)));
        assertEquals(List.of(), rules());
    }

    @Test
    void aProtocolWithoutANameHasNoPorts() {
        assertEquals(List.of("47 -1 -1"), authorize(permission("47", 8080, 8090)));

        assertEquals(List.of("47 null null"), permissions());
        refused("InvalidPermission.Duplicate", "the specified rule \"peer: " + PEER
                + ", protocol: 47, ALLOW\" already exists", permission("47", 9000, 9010));
        assertEquals(List.of("47 -1 -1"), rules());
        assertTrue(revoke(permission("47", 7000, 7010)));
        assertEquals(List.of(), rules());
    }

    @ParameterizedTest
    @ValueSource(strings = {"esp", "256", "-2"})
    void anUnknownProtocolIsRefusedWithTheWholeRequest(String protocol) {
        refused("InvalidParameterValue", "Invalid value '" + protocol + "' for IP protocol. Unknown protocol.",
                permission("tcp", 443, 443), permission(protocol, 0, 0));
        assertEquals(List.of(), rules());
        assertEquals(List.of(), permissions());
    }

    /** Neither alone, nor beside another permission, before it or after it. */
    @Test
    void aPermissionWithoutAProtocolIsRefusedWithTheWholeRequest() {
        String message = "Invalid value 'null' for protocol. VPC security group rules must specify protocols explicitly.";
        IpPermission none = permission(null, 8443, 8443);
        IpPermission tcp = permission("tcp", 443, 443);
        refused("InvalidParameterValue", message, none);
        refused("InvalidParameterValue", message, tcp, none);
        refused("InvalidParameterValue", message, none, tcp);
        assertEquals(List.of(), rules());
    }

    @ParameterizedTest
    @CsvSource({"tcp, , ", "udp, 53, ", "6, , 443"})
    void tcpAndUdpNeedBothPorts(String protocol, Integer from, Integer to) {
        refused("InvalidParameterValue", "Invalid value for portRange. Must specify both from and to ports with"
                + " TCP/UDP.", permission("tcp", 443, 443), permission(protocol, from, to));
        assertEquals(List.of(), rules());
    }

    @Test
    void aPortRangeInReverseIsRefused() {
        refused("InvalidParameterValue", "Invalid TCP/UDP port range(443:80)", permission("tcp", 443, 80));
        assertEquals(List.of("tcp 80 443"), authorize(permission("tcp", 80, 443)));
    }

    /** Either end, and the first one is named when both are. */
    @ParameterizedTest
    @CsvSource({"tcp, -1, -1, (from) port (-1)", "udp, -1, -1, (from) port (-1)", "tcp, 80, -1, (to) port (-1)",
            "tcp, 22, 65536, (to) port (65536)", "17, 65536, 65536, (from) port (65536)"})
    void aPortThatCannotExistIsRefusedWithTheWholeRequest(String protocol, int from, int to, String port) {
        refused("InvalidParameterValue", "TCP/UDP " + port + " out of range", permission("tcp", 443, 443),
                permission(protocol, from, to));
        assertEquals(List.of(), rules());

        assertEquals(List.of("tcp 0 65535"), authorize(permission("tcp", 0, 65535)));
    }

    @Test
    void aRuleIsNotChangedToAPortThatCannotExist() {
        String rule = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group)
                .ipPermissions(permission("tcp", 22, 22))).securityGroupRules().getFirst().securityGroupRuleId();

        Ec2Exception refusal = assertThrows(Ec2Exception.class, () -> ec2.modifySecurityGroupRules(request -> request
                .groupId(group).securityGroupRules(update -> update.securityGroupRuleId(rule).securityGroupRule(
                        change -> change.ipProtocol("tcp").fromPort(22).toPort(65536).cidrIpv4(PEER)))));

        assertEquals("TCP/UDP (to) port (65536) out of range", refusal.awsErrorDetails().errorMessage());
        assertEquals(List.of("tcp 22 22"), rules());
    }

    @ParameterizedTest
    @CsvSource({"8, 256, code (256)", "256, 0, type (256)", "8, -2, code (-2)", "-2, -1, type (-2)"})
    void anIcmpTypeOrCodeThatCannotExistIsRefused(int type, int code, String number) {
        refused("InvalidParameterValue", "ICMP " + number + " out of range", permission("icmp", type, code));
        refused("InvalidParameterValue", "ICMPv6 " + number + " out of range", ipv6(type, code));
        assertEquals(List.of(), rules());

        assertEquals(List.of("icmp 255 255"), authorize(permission("icmp", 255, 255)));
        assertEquals(List.of("icmpv6 255 0"), authorize(ipv6(255, 0)));
    }

    /** Otherwise it would be a rule for every type or code. */
    @Test
    void anIcmpv6TypeNeedsACode() {
        String both = "Invalid value for portRange. Must specify both from and to ports with ICMPv6.";
        refused("InvalidParameterValue", both, ipv6(8, null));
        refused("InvalidParameterValue", both, ipv6(null, 0));
        refused("InvalidParameterValue", "Wildcard ICMPv6 type MUST have wildcard ICMPv6 code", ipv6(-1, 0));
        assertEquals(List.of(), rules());

        assertEquals(List.of("icmpv6 8 -1"), authorize(ipv6(8, -1)));
    }

    @Test
    void oneCodeOfEveryIcmpTypeIsRefused() {
        assertEquals(List.of("icmp 8 0"), authorize(permission("icmp", 8, 0)));
        refused("InvalidParameterValue", "Wildcard ICMP type MUST have wildcard ICMP code", permission("icmp", -1, 0));
        assertEquals(List.of("icmp 8 0"), rules());
        assertEquals(List.of("icmp -1 -1"), authorize(permission("icmp", -1, -1)));
    }

    /** Otherwise it would be a rule for every type or code. */
    @ParameterizedTest
    @CsvSource({", ", "8, ", ", 0"})
    void icmpNeedsATypeAndACode(Integer type, Integer code) {
        refused("InvalidParameterValue", "Invalid value for portRange. Must specify both from and to ports with ICMP.",
                permission("icmp", type, code));
        assertEquals(List.of(), rules());
    }

    /** A rule without a type and code is the one for every type and code. */
    @ParameterizedTest
    @ValueSource(strings = {"icmpv6", "58"})
    void icmpv6WithoutATypeIsForEveryTypeAndCode(String protocol) {
        assertEquals(List.of("icmpv6 -1 -1"), authorize(permission(protocol, null, null)));

        assertEquals(List.of("icmpv6 -1 -1"), permissions());
        assertThrows(Ec2Exception.class, () -> authorize(permission(protocol, -1, -1)));
        assertTrue(revoke(permission(protocol, null, null)));
        assertEquals(List.of(), rules());
    }

    @ParameterizedTest
    @ValueSource(strings = {"icmpv6", "58"})
    void icmpv6FromAnIpv4BlockHasNoType(String protocol) {
        refused("InvalidParameterValue", "When protocol is 58 and remote-ip-range is specified, port range must either"
                + " not be specified or must be specified as from=-1 and to=-1.", permission(protocol, 0, 0));
        assertEquals(List.of(), rules());

        assertEquals(List.of("icmpv6 128 0"), authorize(IpPermission.builder().ipProtocol(protocol).fromPort(128)
                .toPort(0).userIdGroupPairs(pair -> pair.groupId(group)).build()));
        assertEquals(List.of("icmpv6 128 0"), permissions());
        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(permission -> permission
                .ipProtocol(protocol).fromPort(128).toPort(0).userIdGroupPairs(pair -> pair.groupId(group))));
        assertEquals(List.of(), rules());
    }

    private void refused(String code, String message, IpPermission... permissions) {
        Ec2Exception refusal = assertThrows(Ec2Exception.class, () -> authorize(permissions));
        assertEquals(code, refusal.awsErrorDetails().errorCode());
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
        assertEquals(400, refusal.statusCode());
    }

    private List<String> authorize(IpPermission... permissions) {
        return described(ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(permissions))
                .securityGroupRules());
    }

    private boolean revoke(IpPermission permission) {
        return ec2.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(permission))
                .unknownIpPermissions().isEmpty();
    }

    /** The group's inbound rules, each as protocol, first and last port. */
    private List<String> rules() {
        return described(ec2.describeSecurityGroupRules(request -> request.filters(
                filter -> filter.name("group-id").values(group))).securityGroupRules());
    }

    private static List<String> described(List<SecurityGroupRule> rules) {
        return rules.stream().filter(rule -> !rule.isEgress())
                .map(rule -> rule.ipProtocol() + " " + rule.fromPort() + " " + rule.toPort()).sorted().toList();
    }

    private List<String> permissions() {
        return ec2.describeSecurityGroups(request -> request.groupIds(group)).securityGroups().getFirst()
                .ipPermissions().stream().map(permission -> permission.ipProtocol() + " " + permission.fromPort() + " "
                        + permission.toPort()).sorted().toList();
    }

    private static IpPermission ipv6(Integer type, Integer code) {
        return IpPermission.builder().ipProtocol("icmpv6").fromPort(type).toPort(code)
                .ipv6Ranges(range -> range.cidrIpv6("2001:db8::/32")).build();
    }

    private static IpPermission permission(String protocol, Integer from, Integer to) {
        return IpPermission.builder().ipProtocol(protocol).fromPort(from).toPort(to)
                .ipRanges(range -> range.cidrIp(PEER)).build();
    }
}
