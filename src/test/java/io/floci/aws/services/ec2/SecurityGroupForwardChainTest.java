package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A connection routed through a security-group namespace is forwarded only if the inbound rules of the interface it
 * arrives on and the outbound rules of the one it leaves by both accept it, as AWS applies an instance's security
 * groups to the traffic it forwards. The namespace's own admissions never apply to it.
 */
class SecurityGroupForwardChainTest {

    private static final String FORWARD_IN =
            "add chain inet floci_sg forward_in { type filter hook forward priority -9; policy drop; }";
    private static final String FORWARD_OUT =
            "add chain inet floci_sg forward_out { type filter hook forward priority -8; policy drop; }";
    private static final String LINK_LOCAL_FORWARD =
            "add chain inet floci_sg forward { type filter hook forward priority -10; policy accept; }";
    /** The forward policy's own lines: what this change adds to a compiled policy. */
    private static final Pattern FORWARD_POLICY = Pattern.compile(
            ".* inet floci_sg (forward_in|forward_out|fwd_ingress|fwd_egress"
                    + "|attached_[a-z0-9_]+_fwd_(ingress|egress))\\b.*");
    /** Floci's own rewrite of the Pod Identity address: accepted in both chains before any interface's rules. */
    private static final String POD_IDENTITY_REWRITE = "ct status dnat ct original ip daddr 169.254.170.23"
            + " ct original proto-dst 80 meta l4proto tcp accept";

    /** Before its first policy, the namespace forwards nothing: both chains drop and hold no rule. */
    @Test
    void aNamespaceForwardsNothingBeforeItsFirstPolicy() {
        List<String> initial = SecurityGroupNftCompiler.initialRuleset().lines().toList();

        assertTrue(initial.indexOf(FORWARD_IN) > initial.indexOf(LINK_LOCAL_FORWARD), String.join("\n", initial));
        assertTrue(initial.indexOf(FORWARD_OUT) > initial.indexOf(FORWARD_IN), String.join("\n", initial));
        assertEquals(List.of(), rules(initial, "forward_in"));
        assertEquals(List.of(), rules(initial, "forward_out"));
    }

    @Test
    void aForwardedConnectionMeetsTheInboundRulesOfWhereItArrivesAndTheOutboundRulesOfWhereItLeaves() {
        List<String> nft = policy().lines().toList();

        assertTrue(nft.contains(FORWARD_IN) && nft.contains(FORWARD_OUT), String.join("\n", nft));
        // Flushed before they are filled, so a policy applied again leaves one copy of each rule.
        assertTrue(nft.indexOf("flush chain inet floci_sg forward_in")
                < nft.indexOf("add rule inet floci_sg forward_in ct state established,related accept"));
        assertTrue(nft.indexOf("flush chain inet floci_sg fwd_ingress")
                < nft.indexOf("add rule inet floci_sg fwd_ingress ip saddr 172.17.0.3 tcp dport 80 accept"));
        assertEquals(dispatch("iifname", "fwd_ingress", "ct state established,related accept", POD_IDENTITY_REWRITE),
                rules(nft, "forward_in"));
        assertEquals(dispatch("oifname", "fwd_egress", "ct state established,related accept", POD_IDENTITY_REWRITE),
                rules(nft, "forward_out"));
        // The groups' rules alone, as the namespace's own chains end with them: none of its admissions, no loopback,
        // DHCP, neighbor discovery, resolver, metadata, Pod Identity, control connection or translated public API.
        assertEquals(List.of(
                "ip saddr 172.17.0.3 tcp dport 80 accept",
                "ip saddr 172.17.0.3 drop",
                "ip saddr 10.1.0.0/16 tcp dport 22 accept"), rules(nft, "fwd_ingress"));
        assertEquals(List.of(
                "ip daddr 172.17.0.3 accept",
                "ip daddr 172.17.0.3 drop",
                "ip daddr 0.0.0.0/0 accept"), rules(nft, "fwd_egress"));
    }

    /** The namespace's own traffic meets exactly the rules it met before. */
    @Test
    void theNamespacesOwnPolicyIsUnchanged() {
        List<String> own = policy().lines().filter(line -> !FORWARD_POLICY.matcher(line).matches()).toList();

        assertEquals(GOLDEN.lines().toList(), own);
    }

    @Test
    void anAttachedInterfacesForwardedTrafficMeetsItsOwnGroups() {
        SecurityGroupNftCompiler.Endpoint primary = new SecurityGroupNftCompiler.Endpoint("000000000000",
                "us-east-1", "vpc-1", "eni-0primary", "10.0.0.2", "172.18.0.2", Set.of("sg-1"), List.of(group()),
                List.of(), true, Set.of("10.0.0.2"));
        SecurityGroup other = cidrGroup("sg-2", "vpc-2", "172.31.0.0/16", 443);
        SecurityGroupNftCompiler.Endpoint attached = new SecurityGroupNftCompiler.Endpoint("000000000000",
                "us-east-1", "vpc-2", "eni-0attached", "172.31.5.9", "172.31.5.9", Set.of("sg-2"), List.of(other),
                List.of(), false, Set.of("172.31.5.9"), List.of(), Map.of());
        SecurityGroupNftCompiler.AttachedDevice device =
                new SecurityGroupNftCompiler.AttachedDevice("eth2", "eni-0attached");

        List<String> nft = SecurityGroupNftCompiler.compile(primary, List.of(attached), Map.of(), List.of("172.18.0.1"),
                true, peer -> true, List.of(), List.of(), Set.of(), List.of(device)).lines().toList();
        List<String> own = SecurityGroupNftCompiler.compileAttached(attached, device, List.of(primary), Map.of(),
                peer -> true).lines().toList();

        assertEquals(dispatch("iifname", "fwd_ingress", "ct state established,related accept", POD_IDENTITY_REWRITE,
                "iifname \"eth2\" jump attached_eni_0attached_fwd_ingress", "iifname \"eth2\" drop"),
                rules(nft, "forward_in"));
        assertEquals(dispatch("oifname", "fwd_egress", "ct state established,related accept", POD_IDENTITY_REWRITE,
                "oifname \"eth2\" jump attached_eni_0attached_fwd_egress", "oifname \"eth2\" drop"),
                rules(nft, "forward_out"));
        assertTrue(nft.contains("add chain inet floci_sg attached_eni_0attached_fwd_ingress"), String.join("\n", nft));
        // Its own groups, toward its own VPC: the customer range, never the primary interface's.
        assertTrue(rules(own, "attached_eni_0attached_fwd_ingress")
                .contains("ip saddr 172.31.0.0/16 tcp dport 443 accept"), String.join("\n", own));
        assertTrue(own.stream().noneMatch(line -> line.contains("10.1.0.0/16")), String.join("\n", own));
        // Its policy holds its own chains only: the namespace's forward chains are the primary interface's.
        assertTrue(own.stream().noneMatch(line -> line.matches(".* inet floci_sg (forward|forward_in|forward_out|"
                + "fwd_ingress|fwd_egress)\\b.*")), String.join("\n", own));
    }

    /** A quarantined namespace forwards nothing, even one an earlier Floci set up without the forward chains. */
    @Test
    void aQuarantinedNamespaceForwardsNothing() {
        List<String> quarantine = SecurityGroupNftCompiler.quarantineRuleset().lines().toList();

        assertTrue(quarantine.indexOf(FORWARD_IN) >= 0
                && quarantine.indexOf(FORWARD_IN) < quarantine.indexOf("flush chain inet floci_sg forward_in"));
        assertTrue(quarantine.indexOf(FORWARD_OUT) >= 0
                && quarantine.indexOf(FORWARD_OUT) < quarantine.indexOf("flush chain inet floci_sg forward_out"));
        assertTrue(quarantine.containsAll(List.of("flush chain inet floci_sg ingress",
                "flush chain inet floci_sg egress")));
        assertTrue(quarantine.stream().noneMatch(line -> line.startsWith("add rule")), String.join("\n", quarantine));
    }

    /**
     * Only an interface's device meets its groups' rules: one of the workload's own, as a node's pod bridge, is not an
     * interface, so a connection from it meets only the outbound rules of the interface it leaves by, and one to it
     * only the inbound rules of the interface it arrives on, as on AWS. Each interface's device drops what its rules
     * do not accept.
     */
    @Test
    void aConnectionFromOrToAWorkloadsOwnDeviceMeetsOnlyTheInterfaceAtItsOtherEnd() {
        List<String> nft = policy().lines().toList();

        for (String chain : List.of("forward_in", "forward_out")) {
            List<String> rules = rules(nft, chain);
            assertEquals("accept", rules.getLast(), String.join("\n", rules));
            String field = chain.equals("forward_in") ? "iifname" : "oifname";
            for (String device : List.of("eth*", "flp*", "tunl0", "sit0", "ip6tnl0")) {
                int jump = rules.indexOf(field + " \"" + device + "\" jump "
                        + (chain.equals("forward_in") ? "fwd_ingress" : "fwd_egress"));
                assertTrue(jump > 0, chain + " sends " + device + " to its groups' rules");
                assertEquals(field + " \"" + device + "\" drop", rules.get(jump + 1), chain + " " + device);
            }
        }
    }

    /**
     * A forward chain's rules: {@code first}, then each interface device to {@code groups} and dropped if they
     * return, then an accept for any other device.
     */
    private static List<String> dispatch(String field, String groups, String... first) {
        List<String> rules = new ArrayList<>(List.of(first));
        for (String device : List.of("eth*", "flp*", "tunl0", "sit0", "ip6tnl0")) {
            rules.add(field + " \"" + device + "\" jump " + groups);
            rules.add(field + " \"" + device + "\" drop");
        }
        rules.add("accept");
        return rules;
    }

    /** The rules of {@code chain}, without their prefix. */
    private static List<String> rules(List<String> nft, String chain) {
        String prefix = "add rule inet floci_sg " + chain + " ";
        return nft.stream().filter(line -> line.startsWith(prefix)).map(line -> line.substring(prefix.length()))
                .toList();
    }

    /**
     * An instance with a resolver, a control connection and listener and instance metadata, in a group that admits
     * SSH from a range and HTTP from its own members, one of them a managed peer, and sends anywhere.
     */
    private static String policy() {
        SecurityGroupNftCompiler.Endpoint target = new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1",
                "vpc-1", "eni-a", "10.0.0.2", "172.17.0.2", Set.of("sg-1"), List.of(group()),
                List.of(new SecurityGroupNftCompiler.ControlConnection("172.17.0.20", 8443)), true, Set.of(),
                List.of(new SecurityGroupNftCompiler.ControlListener("172.17.0.1", 9443)));
        SecurityGroupNftCompiler.Endpoint peer = new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1",
                "vpc-1", "eni-b", "10.0.0.3", "172.17.0.3", Set.of("sg-1"), List.of(group()));
        return SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of(), List.of("172.17.0.1"));
    }

    private static SecurityGroup group() {
        SecurityGroup group = cidrGroup("sg-1", "vpc-1", "10.1.0.0/16", 22);
        IpPermission web = new IpPermission();
        web.setIpProtocol("tcp");
        web.setFromPort(80);
        web.setToPort(80);
        UserIdGroupPair self = new UserIdGroupPair();
        self.setGroupId("sg-1");
        web.getUserIdGroupPairs().add(self);
        group.getIpPermissions().add(web);
        return group;
    }

    /** A group admitting {@code port} from {@code cidr} and sending anywhere. */
    private static SecurityGroup cidrGroup(String groupId, String vpcId, String cidr, int port) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(groupId);
        group.setVpcId(vpcId);
        group.setOwnerId("000000000000");
        IpPermission inbound = new IpPermission();
        inbound.setIpProtocol("tcp");
        inbound.setFromPort(port);
        inbound.setToPort(port);
        IpRange range = new IpRange();
        range.setCidrIp(cidr);
        inbound.getIpRanges().add(range);
        group.getIpPermissions().add(inbound);
        IpPermission all = new IpPermission();
        all.setIpProtocol("-1");
        IpRange any = new IpRange();
        any.setCidrIp("0.0.0.0/0");
        all.getIpRanges().add(any);
        group.getIpPermissionsEgress().add(all);
        return group;
    }

    /** {@link #policy()} as the compiler wrote it before the forward chains, which this change leaves as it was. */
    private static final String GOLDEN = """
            flush chain inet floci_sg ingress
            flush chain inet floci_sg egress
            add chain inet floci_sg forward { type filter hook forward priority -10; policy accept; }
            flush chain inet floci_sg forward
            add rule inet floci_sg forward ct status dnat ct original ip daddr 169.254.170.23 ct original proto-dst 80 meta l4proto tcp accept
            add rule inet floci_sg forward ip saddr 169.254.0.0/16 drop
            add rule inet floci_sg forward ip daddr 169.254.0.0/16 drop
            add rule inet floci_sg forward ct original ip daddr 169.254.0.0/16 drop
            add rule inet floci_sg forward ip6 saddr fe80::/10 drop
            add rule inet floci_sg forward ip6 daddr fe80::/10 drop
            add rule inet floci_sg forward ct original ip6 daddr fe80::/10 drop
            add rule inet floci_sg forward ip6 saddr fd00:ec2::/32 drop
            add rule inet floci_sg forward ip6 daddr fd00:ec2::/32 drop
            add rule inet floci_sg forward ct original ip6 daddr fd00:ec2::/32 drop
            add rule inet floci_sg ingress iifname lo meta mark != 987328 accept
            add rule inet floci_sg egress oifname lo accept
            add rule inet floci_sg ingress ct state established,related accept
            add rule inet floci_sg egress ct state established,related accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.1 ct original proto-dst 80 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.1 ct original proto-dst 443 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.3 ct original proto-dst 80 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.3 ct original proto-dst 443 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.4 ct original proto-dst 80 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.4 ct original proto-dst 443 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.5 ct original proto-dst 80 counter accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 192.0.2.5 ct original proto-dst 443 counter accept
            add rule inet floci_sg egress ip daddr 172.17.0.1 udp dport 53 accept
            add rule inet floci_sg egress ip daddr 172.17.0.1 tcp dport 53 accept
            add rule inet floci_sg egress ip daddr 172.17.0.20 tcp dport 8443 accept
            add rule inet floci_sg ingress ip saddr 172.17.0.1 tcp dport 9443 accept
            add rule inet floci_sg egress udp sport 68 udp dport 67 accept
            add rule inet floci_sg ingress udp sport 67 udp dport 68 accept
            add rule inet floci_sg egress ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } accept
            add rule inet floci_sg ingress ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } accept
            add rule inet floci_sg egress ip daddr 169.254.169.254 accept
            add rule inet floci_sg egress meta l4proto tcp ct original ip daddr 169.254.169.254 ct original proto-dst 80 accept
            add rule inet floci_sg ingress ip saddr 169.254.169.254 accept
            add rule inet floci_sg egress ip daddr 169.254.170.2 tcp dport 80 accept
            add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat ct original ip daddr 169.254.170.2 ct original proto-dst 80 accept
            add rule inet floci_sg egress ct status dnat ct original ip daddr 169.254.170.23 ct original proto-dst 80 meta l4proto tcp accept
            add rule inet floci_sg ingress ip saddr 172.17.0.3 tcp dport 80 accept
            add rule inet floci_sg ingress ip saddr 172.17.0.3 drop
            add rule inet floci_sg ingress ip saddr 10.1.0.0/16 tcp dport 22 accept
            add rule inet floci_sg egress ip daddr 172.17.0.3 accept
            add rule inet floci_sg egress ip daddr 172.17.0.3 drop
            add rule inet floci_sg egress ip daddr 0.0.0.0/0 accept
            """;
}
