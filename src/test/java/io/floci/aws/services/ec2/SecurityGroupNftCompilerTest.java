package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityGroupNftCompilerTest {

    @Test
    void isolatedVpcPoliciesDoNotImportAnotherVpcPrivateAddresses() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission allow = new IpPermission();
        allow.setIpProtocol("tcp");
        allow.setFromPort(443);
        allow.setToPort(443);
        IpRange range = new IpRange();
        range.setCidrIp("0.0.0.0/0");
        allow.getIpRanges().add(range);
        group.getIpPermissions().add(allow);
        group.getIpPermissionsEgress().add(allow);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint foreign = new SecurityGroupNftCompiler.Endpoint(
                "222222222222", "us-east-1", "vpc-1", "eni-b", "10.0.0.3", "172.17.0.3",
                Set.of(), List.of(group), List.of(), true, Set.of("10.0.0.3"));

        String rules = SecurityGroupNftCompiler.compile(target, List.of(foreign), Map.of(),
                List.of("172.17.0.1"), true);

        assertFalse(rules.contains("ip saddr 10.0.0.3 "), "the foreign VPC cannot reserve a local source address");
        assertFalse(rules.contains("ip daddr 10.0.0.3 "), "the foreign VPC cannot reserve a local destination");
        assertTrue(rules.indexOf("ip daddr 172.17.0.3 drop")
                < rules.indexOf("ip daddr 0.0.0.0/0 tcp dport 443 accept"));
        assertTrue(rules.contains("ip daddr 172.17.0.1 meta l4proto { tcp, udp } th dport 53 snat to 172.17.0.2"));
        assertFalse(rules.contains("dport 443 snat"), "ordinary application traffic must retain its native source");
    }

    @Test
    void withheldForeignPeerCannotFallThroughToBroadPermissionsOnAnyAttachedAddress() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        IpRange cidr = new IpRange();
        cidr.setCidrIp("0.0.0.0/0");
        permission.getIpRanges().add(cidr);
        group.getIpPermissions().add(permission);
        group.getIpPermissionsEgress().add(permission);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint allowed = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-b", "10.0.0.3", "172.17.0.3",
                Set.of("sg-1"), List.of(group), Set.of("10.0.0.3"));
        SecurityGroupNftCompiler.Endpoint denied = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-2", "eni-c", "10.1.0.3", "172.17.0.4",
                Set.of("sg-1"), List.of(group), Set.of("10.1.0.3"));

        // Admission withholds the foreign peer; broad external rules must not bypass that decision.
        String nft = SecurityGroupNftCompiler.compile(target, List.of(allowed, denied), Map.of(), List.of(),
                false, target::sameVpc);

        for (String direction : List.of("ingress ip saddr ", "egress ip daddr ")) {
            for (String address : List.of("172.17.0.3", "10.0.0.3")) {
                assertTrue(nft.contains(direction + address + " tcp dport 443 accept"));
            }
            for (String address : List.of("172.17.0.4", "10.1.0.3")) {
                String drop = direction + address + " drop";
                assertFalse(nft.contains(direction + address + " tcp dport 443 accept"));
                assertTrue(nft.contains(drop));
                assertTrue(nft.indexOf(drop) < nft.indexOf(direction + "0.0.0.0/0 tcp dport 443 accept"));
            }
        }
    }

    @Test
    void isolatedVpcKeepsDualStackControlTransportsBehindPeerPolicy() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint foreign = new SecurityGroupNftCompiler.Endpoint(
                "222222222222", "us-east-1", "vpc-1", "eni-b", "10.0.0.3", List.of("2001:db8::3"),
                "172.17.0.3", "fd00::3", Set.of(), List.of(group), List.of(), true,
                Set.of("10.0.0.3", "2001:db8::3"));

        String rules = SecurityGroupNftCompiler.compile(target, List.of(foreign), Map.of(), List.of(), true);

        assertTrue(rules.contains("ip saddr 172.17.0.3 drop"));
        assertTrue(rules.contains("ip6 saddr fd00::3 drop"));
        assertTrue(rules.contains("ip6 daddr fd00::3 drop"));
        assertFalse(rules.contains("ip saddr 10.0.0.3 "));
        assertFalse(rules.contains("ip6 saddr 2001:db8::3 "));
    }

    @Test
    void isolatedVpcNativePeerIdentityPreservesProtocolFamilies() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission v4 = new IpPermission();
        v4.setIpProtocol("icmp");
        v4.setFromPort(8);
        v4.setToPort(0);
        IpRange range = new IpRange();
        range.setCidrIp("10.0.0.0/24");
        v4.getIpRanges().add(range);
        group.getIpPermissions().add(v4);
        IpPermission v6 = new IpPermission();
        v6.setIpProtocol("icmpv6");
        v6.setFromPort(128);
        v6.setToPort(0);
        Ipv6Range range6 = new Ipv6Range();
        range6.setCidrIpv6("2001:db8::/64");
        v6.getIpv6Ranges().add(range6);
        group.getIpPermissions().add(v6);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint peer = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-b", "10.0.0.3", List.of("2001:db8::3"),
                "172.17.0.3", "fd00::3", Set.of(), List.of(group), List.of(), true,
                Set.of("10.0.0.3", "2001:db8::3"));

        String rules = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of(), List.of(), true);

        assertTrue(rules.contains("ip saddr 10.0.0.3 icmp type 8 icmp code 0 accept"));
        assertTrue(rules.contains("ip6 saddr 2001:db8::3 icmpv6 type 128 icmpv6 code 0 accept"));
        assertTrue(rules.contains("ip saddr 172.17.0.3 icmp type 8 icmp code 0 accept"));
        assertTrue(rules.contains("ip6 saddr fd00::3 icmpv6 type 128 icmpv6 code 0 accept"));
        assertFalse(rules.contains("ip saddr 10.0.0.3 icmpv6"));
        assertFalse(rules.contains("ip6 saddr 2001:db8::3 icmp type"));

        String withheld = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of(), List.of(), true,
                candidate -> false);
        for (String address : List.of("10.0.0.3", "172.17.0.3", "2001:db8::3", "fd00::3")) {
            assertTrue(withheld.contains("saddr " + address + " drop"));
            assertFalse(withheld.contains("saddr " + address + " icmp"),
                    "unadmitted peers must retain drops without IPv4 or IPv6 accepts");
        }
    }

    @Test
    void isolatedVpcDnsNatRequiresIpv4ControlTransport() {
        SecurityGroup group = new SecurityGroup();
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "fd00::2", group);

        assertThrows(IllegalArgumentException.class, () -> SecurityGroupNftCompiler.compile(
                target, List.of(), Map.of(), List.of("172.17.0.1"), true));
        String rules = SecurityGroupNftCompiler.compile(target, List.of(), Map.of(), List.of("fd00::53"));
        assertFalse(rules.contains("floci_vpc_dns"));
    }

    @Test
    void endpointPolicyAndIpv6RefreshRetainRuntimeControlIdentity() {
        SecurityGroupNftCompiler.ControlConnection control =
                new SecurityGroupNftCompiler.ControlConnection("172.18.0.2", 10042);
        List<SecurityGroupNftCompiler.ControlConnection> controls = new ArrayList<>(List.of(control));
        Set<String> extra = new LinkedHashSet<>(Set.of("172.19.0.2"));
        SecurityGroupNftCompiler.Endpoint original = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc", "eni", "10.0.0.2", List.of("2001:db8::2"),
                "172.17.0.2", "fd00::2", Set.of("sg-old"), List.of(), controls, false, extra);
        controls.clear();
        extra.clear();

        SecurityGroupNftCompiler.Endpoint refreshed = original.withPolicy(Set.of("sg-new"), List.of(new SecurityGroup()))
                .withIpv6Addresses(List.of("2001:db8::3"));

        assertEquals(List.of(control), refreshed.controlConnections());
        assertFalse(refreshed.instanceMetadataAllowed());
        assertEquals(Set.of("172.19.0.2"), refreshed.additionalTransportAddresses());
        assertEquals(List.of("172.17.0.2", "fd00::2", "172.19.0.2"), refreshed.transports());
        assertEquals(Set.of("sg-new"), refreshed.groupIds());
        assertEquals(List.of("2001:db8::3"), refreshed.logicalIpv6Addresses());
        assertEquals(List.of("2001:db8::2"), original.logicalIpv6Addresses());
    }

    @Test
    void endpointRejectsNonliteralAdditionalTransport() {
        assertThrows(IllegalArgumentException.class, () -> new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc", "eni", "10.0.0.2", "172.17.0.2", Set.of(),
                List.of(), List.of(), false, Set.of("example.invalid")));
    }

    @Test
    void lambdaRuntimeControlDoesNotOpenOtherPortsOrInstanceMetadata() {
        SecurityGroup group = new SecurityGroup();
        SecurityGroupNftCompiler.Endpoint target = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-1", "eni-lambda", "10.0.1.10", "172.18.0.3",
                Set.of("sg-lambda"), List.of(group),
                List.of(new SecurityGroupNftCompiler.ControlConnection("172.18.0.2", 10042)), false, Set.of());
        String nft = SecurityGroupNftCompiler.compile(target, List.of(), Map.of());

        assertTrue(nft.contains("egress ip daddr 172.18.0.2 tcp dport 10042 accept"));
        assertFalse(nft.contains("daddr 172.18.0.2 accept"));
        assertFalse(nft.contains("dport 4566 accept"));
        assertFalse(nft.contains("daddr 169.254.169.254 accept"));
        assertTrue(nft.contains("egress ip daddr 169.254.169.254 drop"));
        assertTrue(nft.contains("ct original ip daddr 169.254.169.254 ct original proto-dst 80 drop"));
    }

    @Test
    void serviceControlListenerDoesNotOpenOtherIngressOrNewEgress() {
        SecurityGroupNftCompiler.Endpoint target = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-1", "eni-lb", "10.0.1.10", "172.18.0.3",
                Set.of("sg-lb"), List.of(new SecurityGroup()), List.of(), false, Set.of(),
                List.of(new SecurityGroupNftCompiler.ControlListener("172.18.0.2", 1080)));
        String nft = SecurityGroupNftCompiler.compile(target, List.of(), Map.of());

        assertTrue(nft.contains("ingress ip saddr 172.18.0.2 tcp dport 1080 accept"));
        assertFalse(nft.contains("saddr 172.18.0.2 accept"));
        assertFalse(nft.contains("egress ip daddr 172.18.0.2"));
        assertFalse(nft.contains("dport 4566 accept"));
        assertTrue(nft.contains("egress ip daddr 169.254.169.254 drop"));
    }

    @Test
    void serviceControlListenerRejectsNetworksNamesAndInvalidPorts() {
        for (String address : List.of("172.18.0.2/16", "controller.example", "172.18.0.2\naccept")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new SecurityGroupNftCompiler.ControlListener(address, 1080));
        }
        for (int port : List.of(0, -1, 65536)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new SecurityGroupNftCompiler.ControlListener("172.18.0.2", port));
        }
    }

    @Test
    void runtimeControlRequiresOneLiteralAddressAndPort() {
        assertThrows(IllegalArgumentException.class,
                () -> new SecurityGroupNftCompiler.ControlConnection("172.18.0.2/16", 10042));
        assertThrows(IllegalArgumentException.class,
                () -> new SecurityGroupNftCompiler.ControlConnection("runtime.example", 10042));
        assertThrows(IllegalArgumentException.class,
                () -> new SecurityGroupNftCompiler.ControlConnection("172.18.0.2", 0));
        assertThrows(IllegalArgumentException.class,
                () -> new SecurityGroupNftCompiler.ControlConnection("172.18.0.2", 65536));
    }

    @Test
    void managedPeersAreCheckedBeforeDockerAddressCidrs() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        IpRange cidr = new IpRange();
        cidr.setCidrIp("10.0.0.0/16");
        permission.getIpRanges().add(cidr);
        IpRange broadTransport = new IpRange();
        broadTransport.setCidrIp("172.17.0.0/16");
        permission.getIpRanges().add(broadTransport);
        group.getIpPermissions().add(permission);

        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint allowed = endpoint("eni-b", "10.0.0.3", "172.17.0.3", group);
        SecurityGroupNftCompiler.Endpoint denied = endpoint("eni-c", "10.1.0.3", "172.17.0.4", group);
        String nft = SecurityGroupNftCompiler.compile(target, List.of(allowed, denied), Map.of());

        assertTrue(nft.contains("ip saddr 172.17.0.3 tcp dport 443 accept"));
        assertTrue(nft.indexOf("ip saddr 172.17.0.4 drop")
                < nft.indexOf("ip saddr 172.17.0.0/16 tcp dport 443 accept"));
    }

    @Test
    void icmpTypeAndCodeRepeatTheProtocolKeyword() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        // AWS maps IpPermission.FromPort to the ICMP type and ToPort to the ICMP code.
        IpPermission echo = new IpPermission();
        echo.setIpProtocol("icmp");
        echo.setFromPort(8);
        echo.setToPort(0);
        IpRange cidr = new IpRange();
        cidr.setCidrIp("10.0.0.0/16");
        echo.getIpRanges().add(cidr);
        group.getIpPermissions().add(echo);
        IpPermission anyIcmpv6 = new IpPermission();
        anyIcmpv6.setIpProtocol("icmpv6");
        anyIcmpv6.setFromPort(-1);
        anyIcmpv6.setToPort(-1);
        Ipv6Range allV6 = new Ipv6Range();
        allV6.setCidrIpv6("2001:db8::/64");
        anyIcmpv6.getIpv6Ranges().add(allV6);
        IpRange mismatchedV4 = new IpRange();
        mismatchedV4.setCidrIp("10.1.0.0/16");
        anyIcmpv6.getIpRanges().add(mismatchedV4);
        group.getIpPermissions().add(anyIcmpv6);

        String nft = SecurityGroupNftCompiler.compile(
                endpoint("eni-a", "10.0.0.2", "172.17.0.2", group), List.of(), Map.of());

        assertTrue(nft.contains("ip saddr 10.0.0.0/16 icmp type 8 icmp code 0 accept"));
        assertFalse(nft.contains("icmp type 8 code 0"));
        assertTrue(nft.contains("ip6 saddr 2001:db8::/64 meta l4proto icmpv6 accept"));
        assertFalse(nft.contains("ip saddr 10.1.0.0/16 meta l4proto icmpv6 accept"));
    }

    /** A type below -1 was read as every type, and nft refuses a policy with a number above 255. */
    @ParameterizedTest
    @CsvSource({"-5, -1", "300, -1", "8, -5", "8, 300"})
    void anIcmpTypeOrCodeThatNoPacketHasMatchesNothing(int type, int code) {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission impossible = new IpPermission();
        impossible.setIpProtocol("icmp");
        impossible.setFromPort(type);
        impossible.setToPort(code);
        IpRange source = new IpRange();
        source.setCidrIp("203.0.113.0/24");
        impossible.getIpRanges().add(source);
        group.getIpPermissions().add(impossible);

        String nft = SecurityGroupNftCompiler.compile(
                endpoint("eni-a", "10.0.0.2", "172.17.0.2", group), List.of(), Map.of());

        assertFalse(nft.contains("203.0.113.0/24"), nft);
    }

    @Test
    void vpcResolversStayReachableWhenTheGroupsAllowNoEgress() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of("172.18.0.2", "fd00::53"));

        assertTrue(nft.contains("egress ip daddr 172.18.0.2 udp dport 53 accept"));
        assertTrue(nft.contains("egress ip daddr 172.18.0.2 tcp dport 53 accept"));
        assertTrue(nft.contains("egress ip6 daddr fd00::53 udp dport 53 accept"));
        assertFalse(nft.contains("daddr 172.18.0.2 accept"), "only DNS is allowed to the resolver");
    }

    @Test
    void translatedImdsAllowanceRequiresItsOriginalDestinationAndListener() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of("172.18.0.2"));

        assertTrue(nft.contains("add rule inet floci_sg egress meta l4proto tcp"
                + " ct original ip daddr 169.254.169.254 ct original proto-dst 80 accept\n"), nft);
        assertFalse(nft.contains("egress ip daddr 172.18.0.2 accept"), nft);
        assertFalse(nft.contains("egress meta l4proto tcp accept"), nft);
    }

    @Test
    void theEcsTaskMetadataEndpointStaysReachableOnItsOneListenerOnly() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of());

        assertTrue(nft.contains("add rule inet floci_sg egress ip daddr 169.254.170.2 tcp dport 80 accept\n"), nft);
        // An EKS node forwards the Pod Identity agent's address to Floci with NAT before this filter sees it.
        assertTrue(nft.contains("add rule inet floci_sg egress ct status dnat ct original ip daddr 169.254.170.23"
                + " ct original proto-dst 80 meta l4proto tcp accept\n"), nft);
        // The namespace rewrites that endpoint to the credentials proxy's address, so an internal Docker network
        // keeps the traffic inside its subnet; only a connection originally sent to the endpoint's port 80 passes.
        assertTrue(nft.contains("add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat"
                + " ct original ip daddr 169.254.170.2 ct original proto-dst 80 accept\n"), nft);
        assertFalse(nft.contains("daddr 169.254.170.2 accept"), "only the endpoint's listener is allowed");
        assertFalse(nft.contains("saddr 169.254.170.2"), "replies ride the established rule; nothing opens ingress");
    }

    /**
     * The Pod Identity address is exempt only for a connection a NAT rule rewrote, as an EKS node's forward does. An
     * instance with no forward that sends to the address is held to its groups' egress rules, and here none allows
     * it: no other rule names the address, none accepts TCP to anywhere, and the chain drops what no rule accepts.
     */
    @Test
    void aRequestToThePodIdentityAddressThatNoNatRuleRewroteStaysUnderTheEgressRules() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of());

        assertEquals(List.of("add rule inet floci_sg egress ct status dnat ct original ip daddr 169.254.170.23"
                        + " ct original proto-dst 80 meta l4proto tcp accept"),
                nft.lines().filter(rule -> rule.startsWith("add rule inet floci_sg egress ")
                        && rule.contains("169.254.170.23")).toList(), nft);
        // Every rule that names the address, in whichever chain, is that one match of a rewritten connection.
        assertEquals(List.of("ct status dnat ct original ip daddr 169.254.170.23 ct original proto-dst 80"
                        + " meta l4proto tcp accept"),
                nft.lines().filter(rule -> rule.contains("169.254.170.23"))
                        .map(rule -> rule.replaceFirst("^add rule inet floci_sg \\w+ ", "")).distinct().toList(), nft);
        // Every other rule that accepts egress is bound to the loopback, to a connection already open, to another
        // protocol or to another destination.
        assertEquals(List.of(), nft.lines()
                .filter(rule -> rule.contains("egress") && rule.endsWith(" accept"))
                .filter(rule -> !rule.contains("ct status dnat") && !rule.contains("oifname lo")
                        && !rule.contains("ct state established,related") && !rule.contains(" udp ")
                        && !rule.contains("icmpv6") && !rule.contains("daddr 169.254.169.254")
                        && !rule.contains("daddr 169.254.170.2 "))
                .toList(), nft);
        assertTrue(SecurityGroupNftCompiler.initialRuleset().contains(
                "add chain inet floci_sg egress { type filter hook output priority -10; policy drop; }\n"));
    }

    /** A group allowing tcp/443 from {@code cidrIpv6} only. */
    private static SecurityGroup ipv6Group(String cidrIpv6) {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        Ipv6Range range = new Ipv6Range();
        range.setCidrIpv6(cidrIpv6);
        permission.getIpv6Ranges().add(range);
        group.getIpPermissions().add(permission);
        return group;
    }

    private static SecurityGroupNftCompiler.Endpoint dualStack(String eni, String logical, List<String> logicalIpv6,
                                                               String transport, String transportIpv6,
                                                               SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1", eni, logical, logicalIpv6,
                transport, transportIpv6, Set.of("sg-1"), List.of(group));
    }

    /** Without the reset a client in a VPC waits for its timeout at an address its resolver may list first. */
    @Test
    void aConnectToALoadBalancersIpv6AddressIsRefusedAndOneToAnotherPeerIsDropped() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint client = dualStack("eni-client", "10.0.0.2", List.of(), "172.18.0.2",
                "fd00::2", group);
        SecurityGroupNftCompiler.Endpoint guest = dualStack("eni-guest", "10.0.0.3", List.of(), "172.18.0.3",
                "fd00::3", group);
        SecurityGroupNftCompiler.Endpoint node = new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1",
                "vpc-2", "eni-node", "10.1.0.4", List.of(), "172.18.0.4", "fd00::4", Set.of("sg-1"), List.of(group),
                List.of(), false, Set.of(), List.of(), Map.of(), true);

        for (boolean isolated : List.of(false, true)) {
            String rules = SecurityGroupNftCompiler.compile(client, List.of(guest, node), Map.of(), List.of(),
                    isolated);

            assertTrue(rules.contains(" egress ip6 daddr fd00::4 meta l4proto tcp reject with tcp reset\n"), rules);
            assertTrue(rules.contains(" egress ip6 daddr fd00::4 drop\n"), rules);
            assertTrue(rules.contains(" egress ip6 daddr fd00::3 drop\n"), rules);
            assertFalse(rules.contains("daddr fd00::3 meta l4proto tcp reject"), rules);
            assertFalse(rules.contains("daddr 172.18.0.4 meta l4proto tcp reject"), rules);
            assertFalse(rules.contains("saddr fd00::4 meta l4proto tcp reject"), rules);
        }
        SecurityGroupNftCompiler.Endpoint updated = node.withPolicy(Set.of("sg-1"), List.of(group))
                .withIpv6Addresses(List.of("2600:1f18:0:a600::4"));
        assertTrue(updated.ipv6InDns());

        // A group that allows the address gives the client no route to it.
        SecurityGroup open = ipv6Group("2600:1f18:0:a600::/64");
        open.getIpPermissionsEgress().addAll(open.getIpPermissions());
        String allowed = SecurityGroupNftCompiler.compile(dualStack("eni-client", "10.0.0.2", List.of(), "172.18.0.2",
                "fd00::2", open), List.of(updated), Map.of());
        int accept = allowed.indexOf(" egress ip6 daddr fd00::4 tcp dport 443 accept");
        int reset = allowed.indexOf(" egress ip6 daddr fd00::4 meta l4proto tcp reject with tcp reset");
        assertTrue(reset >= 0 && reset < accept, allowed);
    }

    /** The client's groups decide on the node's address as on the internet's, by ranges alone, and its routes after them. */
    @Test
    void aGuestWithIpv6IsNotRefusedAtALoadBalancersIpv6AddressAndItsRangesDecide() {
        SecurityGroup everywhere = ipv6Group("::/0");
        everywhere.getIpPermissionsEgress().addAll(everywhere.getIpPermissions());
        SecurityGroupNftCompiler.Endpoint node = new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1",
                "vpc-2", "eni-node", "10.1.0.4", List.of("2600:1f18:0:b600::4"), "172.18.0.4", "fd00::4",
                Set.of("sg-1"), List.of(everywhere), List.of(), false, Set.of(), List.of(), Map.of(), true, true);
        SecurityGroupNftCompiler.Endpoint other = dualStack("eni-other", "10.0.0.9", List.of(), "172.18.0.9",
                "fd00::9", everywhere);
        for (SecurityGroup group : List.of(everywhere, ipv6Group("::/0"))) {
            SecurityGroupNftCompiler.Endpoint guest = new SecurityGroupNftCompiler.Endpoint("000000000000",
                    "us-east-1", "vpc-1", "eni-guest", "10.0.0.2", List.of("2600:1f18:0:a600::2"), "172.18.0.2",
                    "fd00::2", Set.of("sg-1"), List.of(group), List.of(), false, Set.of("10.0.0.2"), List.of(),
                    Map.of(), false, true).withPolicy(Set.of("sg-1"), List.of(group))
                    .withIpv6Addresses(List.of("2600:1f18:0:a600::3"));
            String rules = SecurityGroupNftCompiler.compile(guest, List.of(node, other), Map.of(), List.of(), true);

            assertFalse(rules.contains("reject with tcp reset"), rules);
            assertFalse(rules.contains(" egress ip6 daddr fd00::4 drop"), rules);
            assertTrue(rules.contains(" egress ip6 daddr fd00::9 drop"), rules);
            assertEquals(group == everywhere, rules.contains(" egress ip6 daddr ::/0 tcp dport 443 accept"), rules);

            // Without a way to the node, or from one node to another, nothing is different from any other client.
            SecurityGroupNftCompiler.Endpoint unserved = new SecurityGroupNftCompiler.Endpoint("000000000000",
                    "us-east-1", "vpc-2", "eni-node", "10.1.0.4", List.of("2600:1f18:0:b600::4"), "172.18.0.4",
                    "fd00::4", Set.of("sg-1"), List.of(everywhere), List.of(), false, Set.of(), List.of(), Map.of(),
                    true, false);
            String reset = " egress ip6 daddr fd00::4 meta l4proto tcp reject with tcp reset";
            assertTrue(SecurityGroupNftCompiler.compile(guest, List.of(unserved), Map.of(), List.of(), true)
                    .contains(reset));
            assertFalse(node.hasIpv6PathTo(node));
        }
    }

    /** On AWS the node's address is one of the VPC's block and its interface has the load balancer's group. */
    @Test
    void inTheSameVpcAGroupOrTheVpcsBlockAdmitsAGuestToTheNodesIpv6Address() {
        SecurityGroup none = ipv6Group("2600:1f18:0:b600::/64");
        for (String named : List.of("block", "group")) {
            SecurityGroup group = new SecurityGroup();
            group.setGroupId("sg-guest");
            group.setOwnerId("000000000000");
            group.setVpcId("vpc-1");
            IpPermission permission = new IpPermission();
            permission.setIpProtocol("tcp");
            permission.setFromPort(443);
            permission.setToPort(443);
            if ("block".equals(named)) {
                Ipv6Range range = new Ipv6Range();
                range.setCidrIpv6("2600:1f18:0:a600::/64");
                permission.getIpv6Ranges().add(range);
            } else {
                UserIdGroupPair pair = new UserIdGroupPair();
                pair.setUserId("000000000000");
                pair.setGroupId("sg-1");
                permission.getUserIdGroupPairs().add(pair);
            }
            group.getIpPermissionsEgress().add(permission);
            SecurityGroupNftCompiler.Endpoint guest = new SecurityGroupNftCompiler.Endpoint("000000000000",
                    "us-east-1", "vpc-1", "eni-guest", "10.0.0.2", List.of("2600:1f18:0:a600::2"), "172.18.0.2",
                    "fd00::2", Set.of("sg-guest"), List.of(group), List.of(), false, Set.of("10.0.0.2"), List.of(),
                    Map.of(), false, true);
            SecurityGroupNftCompiler.Endpoint node = new SecurityGroupNftCompiler.Endpoint("000000000000",
                    "us-east-1", "vpc-1", "eni-node", "10.0.0.4", List.of("2600:1f18:0:a600::4"), "172.18.0.4",
                    "fd00::4", Set.of("sg-1"), List.of(none), List.of(), false, Set.of("10.0.0.4"), List.of(),
                    Map.of(), true, true);
            String rules = SecurityGroupNftCompiler.compile(guest, List.of(node), Map.of(), List.of(), true);
            int accept = rules.indexOf(" egress ip6 daddr fd00::4 tcp dport 443 accept");
            assertTrue(accept >= 0 && accept < rules.indexOf(" egress ip6 daddr fd00::4 drop"), named + "\n" + rules);
        }
    }

    // Catches: a rule allowing a peer's IPv6 range never matching it, because only its IPv4 address was an identity.
    @Test
    void aRuleOnAnIpv6RangeMatchesThePeerOnItsIpv6Transport() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of("2600:1f18:0:a600::10"),
                "172.17.0.2", "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3",
                List.of("2600:1f18:0:a600::20", "2600:1f18:0:a600::21"), "172.17.0.3", "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
        // An IPv6-only permission never admits the peer's IPv4 transport.
        assertFalse(nft.contains("ip saddr 172.17.0.3 tcp dport 443 accept"));
        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 drop"));
        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 drop"));
    }

    // Catches: a rule naming a security group admitting only its members' IPv4 addresses, where AWS admits an
    // IPv6 member of that group as well.
    @Test
    void aGroupReferenceAdmitsTheIpv6TransportOfItsMembers() {
        SecurityGroup group = group();
        IpPermission fromGroup = permission("tcp", 443, 443, List.of(), List.of());
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId("sg-1");
        pair.setUserId("000000000000");
        fromGroup.getUserIdGroupPairs().add(pair);
        group.getIpPermissions().add(fromGroup);
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of("2600:1f18:0:a600::10"),
                "172.17.0.2", "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of("2600:1f18:0:a600::20"),
                "172.17.0.3", "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 tcp dport 443 accept"), nft);
        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 tcp dport 443 accept"), nft);
    }

    // Catches: a peer's IPv6 address paired with its IPv4 transport when its Docker network has no IPv6, which
    // would let IPv4 traffic through on a rule that only names an IPv6 range.
    @Test
    void aPeerWithoutAnIpv6TransportGetsNoIpv6Rule() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2", null,
                group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of("2600:1f18:0:a600::20"),
                "172.17.0.3", null, group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertFalse(nft.contains("172.17.0.3 tcp dport 443 accept"));
        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 drop"));
    }

    // Catches: an IPv4-only ENI on an IPv6-enabled Docker network sending on its helper's IPv6 address past the
    // managed-peer drop, straight into a broad IPv6 CIDR rule.
    @Test
    void aPeersIpv6TransportIsDroppedEvenWithoutAnIpv6Address() {
        SecurityGroup group = ipv6Group("::/0");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2",
                "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint ipv4Only = dualStack("eni-b", "10.0.0.3", List.of(), "172.17.0.3",
                "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(ipv4Only), Map.of());

        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 drop"));
        assertTrue(nft.indexOf("ingress ip6 saddr fd00:d0c::3 drop")
                < nft.indexOf("ingress ip6 saddr ::/0 tcp dport 443 accept"));
    }

    // Catches: a group-reference ICMP rule written against a peer's IPv6 transport, which nftables refuses
    // ("ip6 saddr ... icmp type"), failing the whole policy.
    @Test
    void anIcmpGroupRuleIsWrittenOnlyForThePeersIpv4Identity() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission echo = new IpPermission();
        echo.setIpProtocol("icmp");
        echo.setFromPort(8);
        echo.setToPort(0);
        UserIdGroupPair self = new UserIdGroupPair();
        self.setGroupId("sg-1");
        echo.getUserIdGroupPairs().add(self);
        group.getIpPermissions().add(echo);
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of("2600:1f18:0:a600::10"),
                "172.17.0.2", "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of("2600:1f18:0:a600::20"),
                "172.17.0.3", "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 icmp type 8 icmp code 0 accept"));
        assertFalse(nft.contains("ip6 saddr fd00:d0c::3 icmp"));
    }

    // Catches: an address change leaving the endpoint's identity as it was registered.
    @Test
    void anEndpointTakesNewIpv6AddressesKeepingItsPolicy() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of(), "172.17.0.3",
                "fd00:d0c::3", group);
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2",
                "fd00:d0c::2", group);

        String before = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());
        String after = SecurityGroupNftCompiler.compile(target,
                List.of(peer.withIpv6Addresses(List.of("2600:1f18:0:a600::20"))), Map.of());

        assertFalse(before.contains("ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
        assertTrue(after.contains("ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
    }

    @Test
    void policyAndIpv6RefreshRetainTheDeclaredControlListener() {
        SecurityGroupNftCompiler.ControlListener listener =
                new SecurityGroupNftCompiler.ControlListener("fd00::2", 1080);
        SecurityGroupNftCompiler.Endpoint endpoint = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-1", "eni-lb", "10.0.1.10", List.of("fd01::10"),
                "172.18.0.3", "fd00::3", Set.of("sg-lb"), List.of(), List.of(), false, Set.of(),
                List.of(listener));
        SecurityGroupNftCompiler.Endpoint refreshed = endpoint.withPolicy(Set.of("sg-new"), List.of(new SecurityGroup()))
                .withIpv6Addresses(List.of("fd01::11"));

        assertEquals(List.of(listener), refreshed.controlListeners());
        assertEquals(List.of("fd01::11"), refreshed.logicalIpv6Addresses());
        assertEquals("fd00::3", refreshed.transportIpv6Address());
        assertTrue(SecurityGroupNftCompiler.compile(refreshed, List.of(), Map.of())
                .contains("ingress ip6 saddr fd00::2 tcp dport 1080 accept"));
    }

    private static final String FORWARD_CHAIN =
            "add chain inet floci_sg forward { type filter hook forward priority -10; policy accept; }\n";

    /** The one forwarded link-local connection: an EKS worker's pod request that the node's forward rewrote. */
    private static final String FORWARD_POD_IDENTITY = "add rule inet floci_sg forward ct status dnat"
            + " ct original ip daddr 169.254.170.23 ct original proto-dst 80 meta l4proto tcp accept";

    /** Source, destination, and the original destination of a connection a NAT rule rewrote, for each range. */
    private static final List<String> FORWARD_DROPS = List.of(
            "add rule inet floci_sg forward ip saddr 169.254.0.0/16 drop",
            "add rule inet floci_sg forward ip daddr 169.254.0.0/16 drop",
            "add rule inet floci_sg forward ct original ip daddr 169.254.0.0/16 drop",
            "add rule inet floci_sg forward ip6 saddr fe80::/10 drop",
            "add rule inet floci_sg forward ip6 daddr fe80::/10 drop",
            "add rule inet floci_sg forward ct original ip6 daddr fe80::/10 drop",
            "add rule inet floci_sg forward ip6 saddr fd00:ec2::/32 drop",
            "add rule inet floci_sg forward ip6 daddr fd00:ec2::/32 drop",
            "add rule inet floci_sg forward ct original ip6 daddr fd00:ec2::/32 drop");

    /**
     * A security-group namespace never forwards a packet from or to a link-local address, whatever its groups allow:
     * a packet routed into it for one would otherwise leave it again for the Docker network.
     */
    @Test
    void aNamespaceDropsForwardedLinkLocalPacketsBeforeAnyWorkloadRuns() {
        String initial = SecurityGroupNftCompiler.initialRuleset();

        assertTrue(initial.contains(FORWARD_CHAIN), initial);
        assertEquals(forwardPolicy(), forwardRules(initial), initial);
    }

    @Test
    void everyPolicyDropsForwardedLinkLocalPacketsWhateverItsGroupsAllow() {
        SecurityGroup group = group();
        group.getIpPermissions().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        group.getIpPermissionsEgress().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of("172.17.0.1"));

        // Declared again, for a namespace an earlier Floci set up without it, and flushed first, so a policy applied
        // again leaves one copy of each rule.
        assertTrue(nft.contains(FORWARD_CHAIN), nft);
        assertTrue(nft.indexOf("flush chain inet floci_sg forward\n") > nft.indexOf(FORWARD_CHAIN), nft);
        assertTrue(nft.indexOf("flush chain inet floci_sg forward\n") < nft.indexOf(FORWARD_POD_IDENTITY), nft);
        // The groups allow all traffic, and still no forward rule depends on them: the one accept is Floci's own.
        assertEquals(forwardPolicy(), forwardRules(nft), nft);
    }

    @Test
    void aNamespaceWithAnAttachedInterfaceHasOneForwardPolicy() {
        SecurityGroupNftCompiler.Endpoint primary = new SecurityGroupNftCompiler.Endpoint("000000000000",
                "us-east-1", "vpc-1", "eni-0primary", "10.0.0.2", "172.18.0.2", Set.of("sg-1"),
                List.of(allowingAll("vpc-1")), Set.of("10.0.0.2"));
        SecurityGroupNftCompiler.Endpoint attached = new SecurityGroupNftCompiler.Endpoint("000000000000",
                "us-east-1", "vpc-2", "eni-0attached", "172.31.5.9", "172.31.5.9", Set.of("sg-1"),
                List.of(allowingAll("vpc-2")), List.of(), false, Set.of("172.31.5.9"), List.of(), Map.of());
        SecurityGroupNftCompiler.AttachedDevice device =
                new SecurityGroupNftCompiler.AttachedDevice("eth2", "eni-0attached");

        String policy = SecurityGroupNftCompiler.compile(primary, List.of(attached), Map.of(), List.of("172.18.0.1"),
                true, peer -> true, List.of(), List.of(), Set.of(), List.of(device))
                + SecurityGroupNftCompiler.compileAttached(attached, device, List.of(primary), Map.of(), peer -> true);

        assertEquals(forwardPolicy(), forwardRules(policy), policy);
        assertEquals(1, policy.lines().filter(line -> line.equals(FORWARD_CHAIN.strip())).count(), policy);
    }

    /** A group of {@code vpcId} that allows all traffic in and out, from and to anywhere. */
    private static SecurityGroup allowingAll(String vpcId) {
        SecurityGroup group = group();
        group.setVpcId(vpcId);
        group.getIpPermissions().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        group.getIpPermissionsEgress().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        return group;
    }

    /**
     * On an EKS worker whose security groups are enforced, the node's forward rewrites its pods' requests for the Pod
     * Identity address to Floci's credentials endpoint in the firewall helper's namespace, and forwards them. Those
     * connections pass, their replies too, since the rule matches the connection: it comes before every drop.
     */
    @Test
    void anEnforcedWorkersPodIdentityRewriteIsForwarded() {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-w", "10.0.0.9", "172.17.0.9", group()),
                List.of(), Map.of(), List.of("172.17.0.1"));

        List<String> forward = forwardRules(nft);
        assertEquals(FORWARD_POD_IDENTITY, forward.getFirst(), nft);
        assertEquals(1, forward.stream().filter(rule -> rule.endsWith(" accept")).count(), nft);
    }

    /**
     * Every other link-local destination is still dropped on the forward path: the accept takes only a connection a
     * NAT rule rewrote, only from the Pod Identity address's port 80 over TCP. A packet for that address that no rule
     * rewrote, another port of it, or any other link-local address meets the drops.
     */
    @Test
    void everyOtherLinkLocalDestinationIsStillDroppedOnTheForwardPath() {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-w", "10.0.0.9", "172.17.0.9", group()),
                List.of(), Map.of(), List.of("172.17.0.1"));

        List<String> forward = forwardRules(nft);
        assertEquals(FORWARD_DROPS, forward.subList(1, forward.size()), nft);
        assertTrue(FORWARD_POD_IDENTITY.contains(" ct status dnat ")
                && FORWARD_POD_IDENTITY.contains(" ct original ip daddr 169.254.170.23 ")
                && FORWARD_POD_IDENTITY.contains(" ct original proto-dst 80 ")
                && FORWARD_POD_IDENTITY.contains(" meta l4proto tcp "), FORWARD_POD_IDENTITY);
    }

    /**
     * The fork also applies security groups to what a namespace forwards, in two more base chains, and an accept ends
     * only its own: the rewritten Pod Identity connection is accepted in each of them too, right after established
     * traffic and before any interface's rules, so no group decides it. It is the one rule of either chain that names
     * a link-local address.
     */
    @ParameterizedTest
    @ValueSource(strings = {"forward_in", "forward_out"})
    void theRewrittenPodIdentityConnectionPassesTheForksForwardChainsBeforeAnyGroupRule(String chain) {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-w", "10.0.0.9", "172.17.0.9", group()),
                List.of(), Map.of(), List.of("172.17.0.1"));

        List<String> rules = nft.lines()
                .filter(line -> line.startsWith("add rule inet floci_sg " + chain + " ")).toList();
        assertEquals("add rule inet floci_sg " + chain + " ct state established,related accept", rules.get(0), nft);
        assertEquals(FORWARD_POD_IDENTITY.replace(" forward ", " " + chain + " "), rules.get(1), nft);
        assertEquals(1, rules.stream().filter(rule -> rule.contains("169.254.")).count(), nft);
    }

    /** The forward chain's rules: Floci's own Pod Identity rewrite, then the drops. */
    private static List<String> forwardPolicy() {
        List<String> rules = new ArrayList<>();
        rules.add(FORWARD_POD_IDENTITY);
        rules.addAll(FORWARD_DROPS);
        return rules;
    }

    private static List<String> forwardRules(String nft) {
        return nft.lines().filter(line -> line.startsWith("add rule inet floci_sg forward ")).toList();
    }

    /**
     * Each case compiles to the text pinned under {@code ec2/security-group-nft/}, byte for byte: the initial ruleset,
     * and policies of IPv4 rules, IPv6 rules, and both families with a peer, a prefix list and resolvers of each.
     */
    @ParameterizedTest
    @ValueSource(strings = {"initial", "ipv4", "ipv6", "mixed"})
    void aPolicyCompilesToItsPinnedText(String name) throws IOException {
        try (InputStream pinned = getClass().getResourceAsStream("/ec2/security-group-nft/" + name + ".nft")) {
            assertEquals(new String(pinned.readAllBytes(), StandardCharsets.UTF_8), pinnedCases().get(name));
        }
    }

    /** The rulesets {@link #aPolicyCompilesToItsPinnedText} pins, by name. */
    private static Map<String, String> pinnedCases() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("initial", SecurityGroupNftCompiler.initialRuleset());
        SecurityGroup v4 = group();
        v4.getIpPermissions().add(permission("tcp", 22, 22, List.of("10.0.0.0/8"), List.of()));
        v4.getIpPermissions().add(permission("icmp", -1, -1, List.of("0.0.0.0/0"), List.of()));
        v4.getIpPermissionsEgress().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        cases.put("ipv4", SecurityGroupNftCompiler.compile(endpoint("eni-4", "10.0.0.4", "172.17.0.4", v4),
                List.of(), Map.of(), List.of("172.17.0.1")));
        SecurityGroup v6 = group();
        v6.getIpPermissions().add(permission("tcp", 443, 443, List.of(), List.of("::/0")));
        v6.getIpPermissions().add(permission("icmpv6", -1, -1, List.of(), List.of("2600:1f18::/56")));
        v6.getIpPermissionsEgress().add(permission("-1", null, null, List.of(), List.of("::/0")));
        cases.put("ipv6", SecurityGroupNftCompiler.compile(dualStack("eni-6", "10.0.0.6", List.of("2600:1f18::6"),
                "172.17.0.6", "fd00:d0c::6", v6), List.of(), Map.of(), List.of("fd00:d0c::1")));
        SecurityGroup mixed = group();
        mixed.getIpPermissions().add(permission("udp", 53, 53, List.of("10.1.0.0/16"), List.of("fd00:1::/64")));
        IpPermission fromPeers = permission("tcp", 8080, 8090, List.of(), List.of());
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId("sg-1");
        pair.setUserId("000000000000");
        fromPeers.getUserIdGroupPairs().add(pair);
        mixed.getIpPermissions().add(fromPeers);
        IpPermission fromList = permission("tcp", 5432, 5432, List.of(), List.of());
        PrefixListId list = new PrefixListId();
        list.setPrefixListId("pl-1");
        fromList.getPrefixListIds().add(list);
        mixed.getIpPermissions().add(fromList);
        mixed.getIpPermissionsEgress().add(permission("tcp", 443, 443, List.of("0.0.0.0/0"), List.of("::/0")));
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-p", "10.0.0.20", List.of("2600:1f18::20"),
                "172.17.0.20", "fd00:d0c::20", group());
        cases.put("mixed", SecurityGroupNftCompiler.compile(dualStack("eni-m", "10.0.0.30", List.of("2600:1f18::30"),
                "172.17.0.30", "fd00:d0c::30", mixed), List.of(peer),
                Map.of("pl-1", List.of("192.168.0.0/24", "fd00:3::/64")), List.of("172.17.0.1", "fd00:d0c::1")));
        return cases;
    }

    private static SecurityGroup group() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        return group;
    }

    private static IpPermission permission(String protocol, Integer from, Integer to, List<String> ipv4,
                                           List<String> ipv6) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(protocol);
        permission.setFromPort(from);
        permission.setToPort(to);
        for (String cidr : ipv4) {
            IpRange range = new IpRange();
            range.setCidrIp(cidr);
            permission.getIpRanges().add(range);
        }
        for (String cidr : ipv6) {
            Ipv6Range range = new Ipv6Range();
            range.setCidrIpv6(cidr);
            permission.getIpv6Ranges().add(range);
        }
        return permission;
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(String eni, String logical,
                                                               String transport, SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1",
                eni, logical, transport, Set.of("sg-1"), List.of(group));
    }

    @Test
    void ipv6UpdatesPreserveNativeControlAdmissionAndPolicy() {
        SecurityGroup group = new SecurityGroup();
        SecurityGroupNftCompiler.ControlConnection connection =
                new SecurityGroupNftCompiler.ControlConnection("172.17.0.20", 8443);
        SecurityGroupNftCompiler.ControlListener listener =
                new SecurityGroupNftCompiler.ControlListener("172.17.0.21", 9443);
        SecurityGroupNftCompiler.Endpoint original = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-a", "10.0.0.2", List.of("2001:db8::2"),
                "172.17.0.2", "fd00::2", Set.of("sg-1"), List.of(group), List.of(connection), true,
                Set.of("10.0.0.2"), List.of(listener), Map.of("peer.example", connection));
        List<String> assigned = new ArrayList<>(List.of("2001:db8::3"));
        SecurityGroupNftCompiler.Endpoint updated = original.withIpv6Addresses(assigned);
        assigned.clear();

        assertEquals(List.of("2001:db8::2"), original.logicalIpv6Addresses());
        assertEquals(List.of("2001:db8::3"), updated.logicalIpv6Addresses());
        assertEquals(original.withIpv6Addresses(List.of("2001:db8::3")), updated);
        assertEquals(original, updated.withIpv6Addresses(original.logicalIpv6Addresses()));
        assertEquals(SecurityGroupNftCompiler.compile(original, List.of(), Map.of()),
                SecurityGroupNftCompiler.compile(updated, List.of(), Map.of()),
                "An address update must preserve the native control rules and existing policy");
        assertThrows(UnsupportedOperationException.class, () -> updated.logicalIpv6Addresses().clear());
    }

    @Test
    void policyUpdatesPreserveIpv6AndNativeEndpointIdentity() {
        SecurityGroup first = new SecurityGroup();
        SecurityGroup second = new SecurityGroup();
        SecurityGroupNftCompiler.ControlConnection connection =
                new SecurityGroupNftCompiler.ControlConnection("172.17.0.20", 8443);
        SecurityGroupNftCompiler.Endpoint original = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-a", "10.0.0.2", List.of("2001:db8::2"),
                "172.17.0.2", "fd00::2", Set.of("sg-1"), List.of(first), List.of(connection), true,
                Set.of("10.0.0.2"), List.of(), Map.of("peer.example", connection));
        SecurityGroupNftCompiler.Endpoint updated = original.withPolicy(Set.of("sg-2"), List.of(second));

        assertEquals(Set.of("sg-2"), updated.groupIds());
        assertEquals(List.of(second), updated.groups());
        assertEquals(original, updated.withPolicy(original.groupIds(), original.groups()));
        assertEquals(List.of(new SecurityGroupNftCompiler.AddressIdentity("10.0.0.2", "172.17.0.2"),
                new SecurityGroupNftCompiler.AddressIdentity("2001:db8::2", "fd00::2")), updated.identities());
        assertEquals(List.of("172.17.0.2", "fd00::2", "10.0.0.2"), updated.transports());
        assertEquals(List.of("172.17.0.2", "10.0.0.2"), updated.transportAddresses());
    }

    @Test
    void legacyNativeConstructorKeepsItsControlsAndNoIpv6Identity() {
        SecurityGroupNftCompiler.ControlConnection connection =
                new SecurityGroupNftCompiler.ControlConnection("172.17.0.20", 8443);
        SecurityGroupNftCompiler.Endpoint original = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-a", "10.0.0.2", "172.17.0.2",
                Set.of("sg-1"), List.of(new SecurityGroup()), List.of(connection), true,
                Set.of("10.0.0.2"), List.of(), Map.of("peer.example", connection));

        assertTrue(original.logicalIpv6Addresses().isEmpty());
        assertEquals(List.of(new SecurityGroupNftCompiler.AddressIdentity("10.0.0.2", "172.17.0.2")),
                original.identities());
        assertEquals(original, original.withPolicy(original.groupIds(), original.groups()));
        assertEquals(original, original.withIpv6Addresses(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new SecurityGroupNftCompiler.Endpoint(
                original.accountId(), original.region(), original.vpcId(), original.eniId(),
                original.logicalAddress(), original.transportAddress(), original.groupIds(), original.groups(),
                List.of(), true, Set.of(), List.of(), original.nativePeerDependencies()));
    }

    @Test
    void translatedPublicApiUsesTheOriginalPortAndAddressBeforePhysicalCidrPermissions() {
        SecurityGroup group = new SecurityGroup();
        group.getIpPermissionsEgress().add(tcpEgress("192.0.2.1/32", 443));
        group.getIpPermissionsEgress().add(tcpEgress("172.17.0.0/16", 80));
        String rules = publicApiRules(group, Map.of());

        String original = "ct direction original ct status dnat ct original ip daddr 192.0.2.1";
        assertTrue(rules.contains(original + " ct original proto-dst 443 counter accept"));
        assertTrue(rules.contains(original + " ct original proto-dst 80 counter drop"));
        assertTrue(rules.indexOf(original + " ct original proto-dst 80 counter drop")
                < rules.indexOf("ip daddr 172.17.0.0/16 tcp dport 80 accept"));
        assertTrue(rules.indexOf("ct state established,related accept") < rules.indexOf(original),
                "Existing security-group connection tracking semantics stay intact");
    }

    @Test
    void translatedPublicApiRefreshesTheExistingManagedPrefixListPolicy() {
        SecurityGroup group = new SecurityGroup();
        IpPermission permission = tcpEgress("172.17.0.0/16", 443);
        PrefixListId reference = new PrefixListId();
        reference.setPrefixListId("pl-api");
        permission.getPrefixListIds().add(reference);
        group.getIpPermissionsEgress().add(permission);
        String original = "ct original ip daddr 192.0.2.1 ct original proto-dst 443";

        assertTrue(publicApiRules(group, Map.of("pl-api", List.of("192.0.2.1/32")))
                .contains(original + " counter accept"));
        assertTrue(publicApiRules(group, Map.of("pl-api", List.of("203.0.113.0/24")))
                .contains(original + " counter drop"),
                "The translated frontdoor CIDR must not override withdrawal of the original API destination");
    }

    @Test
    void translatedPublicApiPolicyIsInstalledBeforePublicAddressPublication() {
        SecurityGroup group = new SecurityGroup();
        group.getIpPermissionsEgress().add(tcpEgress("172.17.0.20/32", 8443));
        String rules = SecurityGroupNftCompiler.compile(
                endpoint("eni-a", "10.0.0.2", "172.17.0.2", group), List.of(), Map.of());

        String original = "ct direction original ct status dnat ct original ip daddr 192.0.2.1";
        String denyHttps = original + " ct original proto-dst 443 counter drop";
        String upstream = "ip daddr 172.17.0.20/32 tcp dport 8443 accept";
        assertTrue(rules.contains(denyHttps),
                "The initial policy must deny translated API traffic before a public address is published");
        assertTrue(rules.contains(original + " ct original proto-dst 80 counter drop"));
        assertTrue(rules.contains(upstream), "Untranslated traffic keeps its physical-tuple permission");
        assertTrue(rules.indexOf(denyHttps) < rules.indexOf(upstream),
                "An allowed upstream must not bypass the denied original API destination");
        assertEquals(rules, publicApiRules(group, Map.of()),
                "Publishing the address must not be needed to install the translated API policy");
    }

    private static String publicApiRules(SecurityGroup group, Map<String, List<String>> prefixLists) {
        return SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), prefixLists, List.of(), false, peer -> true, List.of(), List.of(),
                Set.of("172.17.0.2"));
    }

    private static IpPermission tcpEgress(String cidr, int port) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("6");
        permission.setFromPort(port);
        permission.setToPort(port);
        IpRange range = new IpRange();
        range.setCidrIp(cidr);
        permission.getIpRanges().add(range);
        return permission;
    }

    // Catches: a rule for a public instance's address matched its private address alone, so it stayed out of another VPC.
    @Test
    void ruleForThePublicAddressOfAnotherVpcsInstanceLetsItIn() {
        SecurityGroup group = new SecurityGroup();
        group.getIpPermissions().add(tcpEgress("172.17.0.4/32", 443));
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint peer = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-2", "eni-c", "10.1.0.3", "172.17.0.4",
                Set.of("sg-2"), List.of(), Set.of("10.1.0.3"));
        String accept = "ingress ip saddr 172.17.0.4 tcp dport 443 accept";
        String drop = "ingress ip saddr 172.17.0.4 drop";

        String published = isolatedRules(target, peer, Set.of("172.17.0.4"));

        assertTrue(published.contains(accept), published);
        assertTrue(published.indexOf(accept) < published.indexOf(drop), "Everything else from the instance stays out");
        String unpublished = isolatedRules(target, peer, Set.of());
        assertFalse(unpublished.contains(accept), "A Docker address that is no public one names no rule");
        assertTrue(unpublished.contains(drop));
    }

    /** Over a peering connection a peer comes from its private address, and over the internet from its public one. */
    @Test
    void ruleForTheRangeOfAnotherVpcIsNoneForItsInstanceWithAPublicAddress() {
        SecurityGroup group = new SecurityGroup();
        group.getIpPermissions().add(tcpEgress("10.1.0.0/16", 443));
        group.getIpPermissionsEgress().add(tcpEgress("10.1.0.0/16", 443));
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint peer = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-2", "eni-c", "10.1.0.3", "172.17.0.4",
                Set.of("sg-2"), List.of(), Set.of("10.1.0.3"));

        String published = isolatedRules(target, peer, Set.of("172.17.0.4"));
        String unpublished = isolatedRules(target, peer, Set.of());

        for (String direction : List.of("ingress ip saddr ", "egress ip daddr ")) {
            assertFalse(published.contains(direction + "172.17.0.4 tcp dport 443 accept"), published);
            assertTrue(unpublished.contains(direction + "172.17.0.4 tcp dport 443 accept"), unpublished);
            assertTrue(published.contains(direction + "10.1.0.0/16 tcp dport 443 accept"), published);
        }
        assertTrue(published.contains("ingress ip saddr 172.17.0.4 drop"), published);
    }

    private static String isolatedRules(SecurityGroupNftCompiler.Endpoint target, SecurityGroupNftCompiler.Endpoint peer,
                                        Set<String> publicAddresses) {
        return SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of(), List.of(), true, any -> true,
                List.of(), List.of(), publicAddresses);
    }

    @Test
    void everyAttachedAddressUsesTheManagedPeersVpcBoundary() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        UserIdGroupPair member = new UserIdGroupPair();
        member.setGroupId("sg-1");
        permission.getUserIdGroupPairs().add(member);
        group.getIpPermissions().add(permission);
        group.getIpPermissionsEgress().add(permission);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint allowed = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-b", "10.0.0.3", "172.17.0.3",
                Set.of("sg-1"), List.of(group), Set.of("10.0.0.3"));
        SecurityGroupNftCompiler.Endpoint denied = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-2", "eni-c", "10.1.0.3", "172.17.0.4",
                Set.of("sg-1"), List.of(group), Set.of("10.1.0.3"));

        String nft = SecurityGroupNftCompiler.compile(target, List.of(allowed, denied), Map.of());

        for (String direction : List.of("ingress ip saddr ", "egress ip daddr ")) {
            for (String address : List.of("172.17.0.3", "10.0.0.3")) {
                assertTrue(nft.contains(direction + address + " tcp dport 443 accept"));
            }
            for (String address : List.of("172.17.0.4", "10.1.0.3")) {
                assertFalse(nft.contains(direction + address + " tcp dport 443 accept"));
                assertTrue(nft.contains(direction + address + " drop"));
            }
        }
    }

    @Test
    void extraTransportAddressesCannotInjectNetworksOrNftExpressions() {
        for (String address : List.of("10.0.0.0/8", "private.example", "10.0.0.3 accept")) {
            assertThrows(IllegalArgumentException.class, () -> new SecurityGroupNftCompiler.Endpoint(
                    "000000000000", "us-east-1", "vpc-1", "eni-a", "10.0.0.2", "172.17.0.2",
                    Set.of(), List.of(), Set.of(address)));
        }
    }

    @Test
    void ipv6NeighborDiscoveryStaysOpenWhileTheGroupsFilterIpv6ByTheirRanges() {
        SecurityGroup group = new SecurityGroup();
        IpPermission transport = new IpPermission();
        transport.setIpProtocol("6");
        transport.setFromPort(9300);
        transport.setToPort(9300);
        transport.getIpv6Ranges().add(new Ipv6Range("2600:1f18:abcd:ef00::/56"));
        group.getIpPermissions().add(transport);

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of());

        for (String chain : List.of("ingress", "egress")) {
            assertTrue(nft.contains("add rule inet floci_sg " + chain
                    + " ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } accept\n"), nft);
        }
        assertTrue(nft.contains("ingress ip6 saddr 2600:1f18:abcd:ef00::/56 tcp dport 9300 accept"), nft);
        assertFalse(nft.contains("meta l4proto icmpv6 accept"), "no other ICMPv6 is admitted");
    }

    @Test
    void lambdaMetadataDenialPrecedesEveryEgressExemption() {
        SecurityGroupNftCompiler.Endpoint target = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-1", "eni-lambda", "10.0.1.10", "172.18.0.3",
                Set.of("sg-lambda"), List.of(new SecurityGroup()),
                List.of(new SecurityGroupNftCompiler.ControlConnection("169.254.169.254", 80),
                        new SecurityGroupNftCompiler.ControlConnection("fd00:ec2::254", 80)), false);
        String nft = SecurityGroupNftCompiler.compile(target, List.of(), Map.of(),
                List.of("169.254.169.254"));
        int firstEgressAccept = nft.indexOf("egress oifname lo accept");

        for (String denied : List.of("ip daddr 169.254.169.254 drop", "ip6 daddr fd00:ec2::254 drop",
                "ct original ip daddr 169.254.169.254 ct original proto-dst 80 drop",
                "ct original ip6 daddr fd00:ec2::254 ct original proto-dst 80 drop")) {
            assertTrue(nft.contains(denied), denied);
            assertTrue(nft.indexOf(denied) < firstEgressAccept, denied);
        }
    }

    @Test
    void loadBalancerTrafficFromFlociCarriesTheLoadBalancersSecurityGroups() {
        SecurityGroup target = groupAdmitting("sg-target", "sg-alb", 8080);
        SecurityGroupNftCompiler.Endpoint endpoint = new SecurityGroupNftCompiler.Endpoint("000000000000",
                "us-east-1", "vpc-1", "eni-a", "10.0.0.2", "172.17.0.2", Set.of("sg-target"), List.of(target));
        SecurityGroupNftCompiler.EmulatorOrigin alb = new SecurityGroupNftCompiler.EmulatorOrigin(
                "000000000000", "us-east-1", "vpc-1", Set.of("sg-alb"));

        String rules = SecurityGroupNftCompiler.compile(endpoint, List.of(), Map.of(), List.of("172.17.0.9"),
                false, peer -> true, List.of(alb), List.of("172.17.0.9"));

        assertTrue(rules.contains("add rule inet floci_sg ingress ip saddr 172.17.0.9 tcp dport 8080 accept\n"),
                rules);
        assertFalse(rules.contains("ip daddr 172.17.0.9 tcp dport 8080"), "only the target's ingress opens");
        assertFalse(rules.contains("172.17.0.9 tcp dport 22 "), "a port the group never opened stays closed");
    }

    @Test
    void flociIsRefusedWhenTheTargetAdmitsNeitherTheLoadBalancersGroupNorItsAddress() {
        SecurityGroup target = groupAdmitting("sg-target", "sg-other", 8080);
        IpRange vpcCidr = new IpRange();
        vpcCidr.setCidrIp("10.0.0.0/16");
        target.getIpPermissions().getFirst().getIpRanges().add(vpcCidr);
        SecurityGroupNftCompiler.Endpoint endpoint = new SecurityGroupNftCompiler.Endpoint("000000000000",
                "us-east-1", "vpc-1", "eni-a", "10.0.0.2", "172.17.0.2", Set.of("sg-target"), List.of(target));
        List<SecurityGroupNftCompiler.EmulatorOrigin> unrelated = List.of(
                new SecurityGroupNftCompiler.EmulatorOrigin("000000000000", "us-east-1", "vpc-1", Set.of("sg-alb")),
                new SecurityGroupNftCompiler.EmulatorOrigin("000000000000", "us-east-1", "vpc-2", Set.of("sg-other")),
                new SecurityGroupNftCompiler.EmulatorOrigin("111111111111", "us-east-1", "vpc-1", Set.of("sg-other")),
                new SecurityGroupNftCompiler.EmulatorOrigin("000000000000", "us-west-2", "vpc-1", Set.of("sg-other")));

        String rules = SecurityGroupNftCompiler.compile(endpoint, List.of(), Map.of(), List.of("172.17.0.9"),
                false, peer -> true, unrelated, List.of("172.17.0.9"));

        assertFalse(rules.contains("ip saddr 172.17.0.9 "), rules);
        assertTrue(rules.contains("ip saddr 10.0.0.0/16 tcp dport 8080 accept"), "CIDR rules are unchanged");
    }

    private static SecurityGroup groupAdmitting(String groupId, String sourceGroupId, int port) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(groupId);
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(port);
        permission.setToPort(port);
        UserIdGroupPair source = new UserIdGroupPair();
        source.setGroupId(sourceGroupId);
        permission.getUserIdGroupPairs().add(source);
        group.getIpPermissions().add(permission);
        return group;
    }

    @Test
    void crossVpcPeersAreAdmittedByAddressRulesOnTheirLogicalAddress() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission fromList = permission(80);
        PrefixListId reference = new PrefixListId();
        reference.setPrefixListId("pl-1");
        fromList.getPrefixListIds().add(reference);
        group.getIpPermissions().add(fromList);
        IpPermission anywhere = permission(80);
        IpRange all = new IpRange();
        all.setCidrIp("0.0.0.0/0");
        anywhere.getIpRanges().add(all);
        group.getIpPermissionsEgress().add(anywhere);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint other = new SecurityGroupNftCompiler.Endpoint(
                "222222222222", "us-east-1", "vpc-2", "eni-b", "10.9.128.34", "172.17.0.9",
                Set.of("sg-2"), List.of(group));

        String nft = SecurityGroupNftCompiler.compile(target, List.of(other),
                Map.of("pl-1", List.of("10.9.128.0/19")), List.of("172.17.0.1"), true);

        // Ingress from the prefix list's entry, egress from the 0.0.0.0/0 rule, both ahead of the peer's drop.
        assertTrue(nft.indexOf("ingress ip saddr 172.17.0.9 tcp dport 80 accept")
                < nft.indexOf("ingress ip saddr 172.17.0.9 drop"));
        assertTrue(nft.indexOf("egress ip daddr 172.17.0.9 tcp dport 80 accept")
                < nft.indexOf("egress ip daddr 172.17.0.9 drop"));
        assertTrue(nft.indexOf("egress ip daddr 172.17.0.9 tcp dport 80 accept") >= 0);
        assertFalse(nft.contains(" 10.9.128.34 "), "the other VPC's logical address is matched, never installed");
    }

    @Test
    void crossVpcSecurityGroupReferencesAreStillRefused() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission byGroup = permission(80);
        UserIdGroupPair member = new UserIdGroupPair();
        member.setGroupId("sg-2");
        member.setUserId("222222222222");
        byGroup.getUserIdGroupPairs().add(member);
        group.getIpPermissions().add(byGroup);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint other = new SecurityGroupNftCompiler.Endpoint(
                "222222222222", "us-east-1", "vpc-2", "eni-b", "10.9.128.34", "172.17.0.9",
                Set.of("sg-2"), List.of(group));

        String nft = SecurityGroupNftCompiler.compile(target, List.of(other), Map.of(), List.of("172.17.0.1"), true);

        assertFalse(nft.contains("ingress ip saddr 172.17.0.9 tcp dport 80 accept"));
        assertTrue(nft.contains("ingress ip saddr 172.17.0.9 drop"));
    }

    @Test
    void crossVpcPeersMatchingNoRuleAreStillDropped() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission documentation = permission(80);
        IpRange range = new IpRange();
        range.setCidrIp("192.0.2.0/24");
        documentation.getIpRanges().add(range);
        group.getIpPermissions().add(documentation);
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint other = new SecurityGroupNftCompiler.Endpoint(
                "222222222222", "us-east-1", "vpc-2", "eni-b", "10.9.128.34", "172.17.0.9",
                Set.of("sg-2"), List.of(group));

        String nft = SecurityGroupNftCompiler.compile(target, List.of(other), Map.of(), List.of("172.17.0.1"), true);

        assertFalse(nft.contains("ingress ip saddr 172.17.0.9 tcp dport 80 accept"));
        assertTrue(nft.indexOf("ingress ip saddr 172.17.0.9 drop")
                < nft.indexOf("ingress ip saddr 192.0.2.0/24 tcp dport 80 accept"));
    }

    private static IpPermission permission(int port) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(port);
        permission.setToPort(port);
        return permission;
    }

    @Test
    void additionalTransportsRetainTheirAddressFamilyAcrossPolicyAndIpv6Refresh() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint peer = new SecurityGroupNftCompiler.Endpoint(
                "000000000000", "us-east-1", "vpc-1", "eni-b", "10.0.0.3",
                List.of("2600:1f18:0:a600::20"), "172.17.0.3", "fd00::3", Set.of("sg-1"), List.of(group),
                List.of(new SecurityGroupNftCompiler.ControlConnection("172.17.0.1", 12000)), false,
                Set.of("10.0.0.3", "fd01::3"));
        SecurityGroupNftCompiler.Endpoint refreshed = peer.withPolicy(peer.groupIds(), peer.groups())
                .withIpv6Addresses(peer.logicalIpv6Addresses());

        String nft = SecurityGroupNftCompiler.compile(target, List.of(refreshed), Map.of());

        assertTrue(nft.contains("ingress ip6 saddr fd01::3 tcp dport 443 accept"));
        assertFalse(nft.contains("ingress ip saddr 10.0.0.3 tcp dport 443 accept"));
        assertTrue(nft.contains("ingress ip saddr 10.0.0.3 drop"));
        assertEquals(peer.additionalTransportAddresses(), refreshed.additionalTransportAddresses());
        assertEquals(peer.controlConnections(), refreshed.controlConnections());
        assertFalse(refreshed.instanceMetadataAllowed());
    }

    @Test
    void isolatedVpcRulesKeepUnadmittedIpv6TransportOutOfBroadCidrPermissions() {
        SecurityGroup group = ipv6Group("::/0");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2",
                "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint foreign = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-other", "eni-other", "10.0.0.2",
                List.of("2600:1f18:0:a600::20"), "172.17.0.3", "fd00:d0c::3", Set.of("sg-1"),
                List.of(group), List.of(), true, Set.of("10.0.0.2"));

        String nft = SecurityGroupNftCompiler.compile(target, List.of(foreign), Map.of(), List.of(), true,
                candidate -> target.sameVpc(candidate));

        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 drop"));
        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 drop"));
        assertTrue(nft.indexOf("ingress ip6 saddr fd00:d0c::3 drop")
                < nft.indexOf("ingress ip6 saddr ::/0 tcp dport 443 accept"));
        assertFalse(nft.contains("ingress ip saddr 10.0.0.2 drop"));
        assertFalse(nft.contains("ingress ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
    }

    @Test
    void policyAndIpv6RefreshPreserveLambdaControlAndMetadataRestrictions() {
        SecurityGroup group = new SecurityGroup();
        SecurityGroupNftCompiler.Endpoint original = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-1", "eni-lambda", "10.0.1.10", "172.18.0.3",
                Set.of("sg-lambda"), List.of(group),
                List.of(new SecurityGroupNftCompiler.ControlConnection("172.18.0.2", 10042)), false);
        SecurityGroupNftCompiler.Endpoint refreshed = original.withPolicy(Set.of("sg-current"), List.of(group))
                .withIpv6Addresses(List.of("2600:1f18::10"));
        String nft = SecurityGroupNftCompiler.compile(refreshed, List.of(), Map.of());
        assertTrue(nft.contains("egress ip daddr 172.18.0.2 tcp dport 10042 accept"));
        assertTrue(nft.contains("egress ip daddr 169.254.169.254 drop"));
        assertFalse(nft.contains("daddr 169.254.169.254 accept"));
        assertEquals(List.of("2600:1f18::10"), refreshed.logicalIpv6Addresses());
        assertEquals(Set.of("sg-current"), refreshed.groupIds());
    }

    @Test
    void policyAndIpv6RefreshPreserveServiceControlListeners() {
        SecurityGroup group = new SecurityGroup();
        SecurityGroupNftCompiler.ControlListener listener =
                new SecurityGroupNftCompiler.ControlListener("172.18.0.2", 1080);
        SecurityGroupNftCompiler.Endpoint original = new SecurityGroupNftCompiler.Endpoint(
                "111111111111", "us-east-1", "vpc-1", "eni-lb", "10.0.1.10", "172.18.0.3",
                Set.of("sg-lb"), List.of(group), List.of(), false, Set.of(), List.of(listener));
        SecurityGroupNftCompiler.Endpoint refreshed = original.withPolicy(Set.of("sg-current"), List.of(group))
                .withIpv6Addresses(List.of("2600:1f18::10"));
        String nft = SecurityGroupNftCompiler.compile(refreshed, List.of(), Map.of());

        assertEquals(List.of(listener), refreshed.controlListeners());
        assertEquals(Set.of("sg-current"), refreshed.groupIds());
        assertEquals(List.of("2600:1f18::10"), refreshed.logicalIpv6Addresses());
        assertEquals(List.of(), original.logicalIpv6Addresses());
        assertTrue(nft.contains("ingress ip saddr 172.18.0.2 tcp dport 1080 accept"));
        assertFalse(nft.contains("saddr 172.18.0.2 accept"));
        assertFalse(nft.contains("egress ip daddr 172.18.0.2"));
        assertTrue(nft.contains("egress ip daddr 169.254.169.254 drop"));
    }

    private static SecurityGroup selfReferencingTransportGroup() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission transport = new IpPermission();
        transport.setIpProtocol("tcp");
        transport.setFromPort(9300);
        transport.setToPort(9300);
        UserIdGroupPair self = new UserIdGroupPair();
        self.setGroupId("sg-1");
        transport.getUserIdGroupPairs().add(self);
        group.getIpPermissions().add(transport);
        return group;
    }

    private static SecurityGroupNftCompiler.Endpoint nativeVpcGuest(String eni, String vpcAddress, String ipv6,
                                                                    String transport, SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1", eni, vpcAddress,
                List.of(ipv6), transport, null, Set.of("sg-1"), List.of(group), List.of(), true,
                Set.of(vpcAddress));
    }

    // Catches: a guest on its native VPC interface that carries its own IPv6 (guest IPv6) dialing a member of its
    // group on that IPv6, and the member's policy admitting only the group's IPv4 addresses, so a self-referencing
    // rule (OpenSearch transport 9300 between two node groups) dropped the connection.
    @Test
    void aGroupRuleAdmitsANativeVpcPeerOnItsOwnIpv6() {
        SecurityGroup group = selfReferencingTransportGroup();
        SecurityGroupNftCompiler.Endpoint target = nativeVpcGuest("eni-a", "10.0.48.11",
                "2600:1f18:0:a600::11", "172.17.5.47", group);
        SecurityGroupNftCompiler.Endpoint peer = nativeVpcGuest("eni-b", "10.0.48.12",
                "2600:1f18:0:a600::12", "172.17.5.49", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of(), List.of(), true);

        assertTrue(nft.contains("ingress ip saddr 10.0.48.12 tcp dport 9300 accept"));
        assertTrue(nft.contains("ingress ip6 saddr 2600:1f18:0:a600::12 tcp dport 9300 accept"));
        // The IPv6 identity is the guest's own VPC address, never paired with its IPv4 Docker transport.
        assertFalse(nft.contains("ip saddr 2600:1f18:0:a600::12"));
    }

    // Catches: the native VPC IPv6 identity leaking to a peer that has no native VPC attachment, whose traffic
    // reaches the target only through its Docker transport.
    @Test
    void aPeerWithoutANativeVpcAttachmentGetsNoIpv6IdentityOfItsOwn() {
        SecurityGroup group = selfReferencingTransportGroup();
        SecurityGroupNftCompiler.Endpoint target = nativeVpcGuest("eni-a", "10.0.48.11",
                "2600:1f18:0:a600::11", "172.17.5.47", group);
        SecurityGroupNftCompiler.Endpoint bridged = dualStack("eni-b", "10.0.48.12",
                List.of("2600:1f18:0:a600::12"), "172.17.5.49", null, group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(bridged), Map.of(), List.of(), true);

        assertFalse(nft.contains("ip6 saddr 2600:1f18:0:a600::12 tcp dport 9300 accept"));
    }
}
