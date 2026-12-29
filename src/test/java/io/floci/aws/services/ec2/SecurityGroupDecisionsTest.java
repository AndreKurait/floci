package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A namespace is written again only when {@link SecurityGroupNftCompiler#decisions} change, so equal decisions must
 * mean equal verdicts. Random groups and peers are compiled both ways and every packet is walked through both rule
 * sets, first match wins, as nftables does.
 */
class SecurityGroupDecisionsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final Map<String, List<String>> PREFIX_LISTS = Map.of(
            "pl-peers", List.of("10.0.0.0/28", "172.18.0.0/24"), "pl-other", List.of("198.51.100.0/24"),
            "pl-v6", List.of("2001:db8::/64"));
    static final List<Packet> PACKETS = List.of(new Packet("tcp", 22), new Packet("tcp", 443),
            new Packet("tcp", 9300), new Packet("udp", 443), new Packet("udp", 53), new Packet("icmp", 8),
            new Packet("icmpv6", 128), new Packet("47", 0));

    record Packet(String protocol, int port) {}

    @Test
    void leavingOutSettledPeersChangesNoVerdict() {
        int settled = 0;
        for (int seed = 0; seed < 1500; seed++) {
            Random random = new Random(seed);
            boolean isolated = random.nextBoolean();
            SecurityGroupNftCompiler.Endpoint target = endpoint(random, 0, "vpc-1", isolated);
            List<SecurityGroupNftCompiler.Endpoint> peers = new ArrayList<>();
            for (int index = 1; index <= 1 + random.nextInt(4); index++) {
                peers.add(endpoint(random, index, random.nextInt(3) == 0 ? "vpc-2" : "vpc-1", isolated));
            }
            Set<String> admitted = new HashSet<>();
            peers.stream().filter(peer -> random.nextInt(4) > 0).forEach(peer -> admitted.add(peer.eniId()));
            Set<String> routed = random.nextInt(4) == 0 ? Set.of(peers.getFirst().transportAddress()) : Set.of();

            String policy = SecurityGroupNftCompiler.compile(target, peers, PREFIX_LISTS, List.of(), isolated,
                    peer -> admitted.contains(peer.eniId()), List.of(), List.of(), routed, List.of());
            String decisions = SecurityGroupNftCompiler.decisions(target, peers, PREFIX_LISTS, List.of(), isolated,
                    peer -> admitted.contains(peer.eniId()), List.of(), List.of(), routed, List.of());
            settled += policy.equals(decisions) ? 0 : 1;

            Set<String> addresses = new HashSet<>(List.of("198.51.100.7", "203.0.113.9", "10.0.0.200", "172.18.0.250",
                    "2001:db8::99", "2001:db8:f::1"));
            peers.forEach(peer -> addresses.addAll(peer.transports()));
            peers.forEach(peer -> addresses.addAll(peer.logicalIpv6Addresses()));
            for (String chain : List.of("ingress", "egress", "fwd_ingress", "fwd_egress")) {
                for (String address : addresses) {
                    for (Packet packet : PACKETS) {
                        assertEquals(accepts(policy, chain, address, packet), accepts(decisions, chain, address, packet),
                                "seed " + seed + " " + chain + " " + address + " " + packet + "\npolicy\n" + policy
                                        + "\ndecisions\n" + decisions);
                    }
                }
            }
        }
        assertTrue(settled > 300, "too few policies left a peer out for this test to mean anything: " + settled);
    }

    /** The walk above agrees with the rule evaluator that knows no nftables, so it is not wrong the same way twice. */
    @Test
    void aPeersVerdictIsTheOneItsLogicalAddressAndGroupsGiveIt() {
        for (int seed = 0; seed < 1500; seed++) {
            Random random = new Random(seed);
            SecurityGroupNftCompiler.Endpoint target = endpoint(random, 0, "vpc-1", true);
            SecurityGroupNftCompiler.Endpoint peer = endpoint(random, 1, random.nextInt(3) == 0 ? "vpc-2" : "vpc-1", true);
            String decisions = SecurityGroupNftCompiler.decisions(target, List.of(peer), PREFIX_LISTS, List.of(), true,
                    ignored -> true, List.of(), List.of(), Set.of(), List.of());
            for (boolean egress : new boolean[]{false, true}) {
                for (Packet packet : PACKETS) {
                    if ("icmpv6".equals(packet.protocol())) {
                        continue;
                    }
                    boolean expected = SecurityGroupPolicy.allows(target.groups(), egress, packet.protocol(), packet.port(),
                            0, new SecurityGroupPolicy.Peer(peer.logicalAddress(), peer.accountId(), peer.vpcId(),
                                    target.vpcId().equals(peer.vpcId()) ? peer.groupIds() : Set.of()), PREFIX_LISTS);
                    assertEquals(expected, accepts(decisions, egress ? "egress" : "ingress", peer.transportAddress(), packet),
                            "seed " + seed + " " + (egress ? "egress" : "ingress") + " " + packet + "\n" + decisions);
                }
            }
        }
    }

    @Test
    void aTargetThatAcceptsNothingInAndEverythingOutDecidesTheSameForAnyAdmittedPeers() {
        SecurityGroup outbound = group();
        outbound.setIpPermissionsEgress(List.of(cidr("-1", null, null, "0.0.0.0/0")));
        SecurityGroupNftCompiler.Endpoint target = plain(0, "vpc-1", outbound);
        String alone = SecurityGroupNftCompiler.decisions(target, List.of(), Map.of(), List.of(), true, peer -> true,
                List.of(), List.of(), Set.of(), List.of());

        assertEquals(alone, SecurityGroupNftCompiler.decisions(target,
                List.of(plain(1, "vpc-1", outbound), plain(2, "vpc-2", outbound)), Map.of(), List.of(), true,
                peer -> true, List.of(), List.of(), Set.of(), List.of()));
        // A peer that is not admitted yet is withheld by a drop of its own, ahead of the range that would accept it.
        String withheld = SecurityGroupNftCompiler.decisions(target, List.of(plain(1, "vpc-1", outbound)), Map.of(),
                List.of(), true, peer -> false, List.of(), List.of(), Set.of(), List.of());
        assertNotEquals(alone, withheld);
        assertFalse(accepts(withheld, "egress", "172.18.0.11", new Packet("tcp", 443)));
        assertTrue(accepts(alone, "egress", "172.18.0.11", new Packet("tcp", 443)));
    }

    @Test
    void aPeerThatARuleTreatsUnlikeItsTransportAddressKeepsItsOwnRules() {
        // The rule names the peers' VPC addresses; their Docker addresses are outside it.
        SecurityGroup internal = group();
        internal.setIpPermissionsEgress(List.of(cidr("tcp", 443, 443, "10.0.0.0/8")));
        SecurityGroupNftCompiler.Endpoint target = plain(0, "vpc-1", internal);
        String decisions = SecurityGroupNftCompiler.decisions(target, List.of(plain(1, "vpc-1", internal)), Map.of(),
                List.of(), true, peer -> true, List.of(), List.of(), Set.of(), List.of());
        assertTrue(decisions.contains("egress ip daddr 172.18.0.11 tcp dport 443 accept"), decisions);

        // And the reverse: a range over the Docker network must not reach a peer the rules do not admit.
        SecurityGroup transport = group();
        transport.setIpPermissions(List.of(cidr("tcp", 22, 22, "172.18.0.0/16")));
        String guarded = SecurityGroupNftCompiler.decisions(plain(0, "vpc-1", transport),
                List.of(plain(1, "vpc-1", transport)), Map.of(), List.of(), true, peer -> true, List.of(), List.of(),
                Set.of(), List.of());
        assertTrue(guarded.contains("ingress ip saddr 172.18.0.11 drop"), guarded);
        assertFalse(accepts(guarded, "ingress", "172.18.0.11", new Packet("tcp", 22)));
    }

    /** Dropped by the ranges anyway, it would look settled, and the clients already there would never refuse it. */
    @Test
    void aPeerWhoseIpv6AddressIsInDnsChangesWhatItsClientsDecide() {
        SecurityGroup outbound = group();
        outbound.setIpPermissionsEgress(List.of(cidr("-1", null, null, "0.0.0.0/0")));
        for (SecurityGroup clients : List.of(outbound, group())) {
            SecurityGroupNftCompiler.Endpoint target = plain(0, "vpc-1", clients);
            String alone = decisions(target, List.of());

            assertEquals(alone, decisions(target, List.of(node(outbound, false))));
            assertTrue(decisions(target, List.of(node(outbound, true)))
                    .contains(" egress ip6 daddr fd00::11 meta l4proto tcp reject with tcp reset\n"));
        }
    }

    private static String decisions(SecurityGroupNftCompiler.Endpoint target,
                                    List<SecurityGroupNftCompiler.Endpoint> peers) {
        return SecurityGroupNftCompiler.decisions(target, peers, Map.of(), List.of(), true, peer -> true, List.of(),
                List.of(), Set.of(), List.of());
    }

    private static SecurityGroupNftCompiler.Endpoint node(SecurityGroup group, boolean ipv6InDns) {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc-2", "eni-1", "10.0.0.11", List.of(),
                "172.18.0.11", "fd00::11", Set.of("sg-b"), List.of(group), List.of(), false, Set.of("10.0.0.11"),
                List.of(), Map.of(), ipv6InDns);
    }

    /** Whether the first rule of {@code chain} for {@code address} and {@code packet} accepts; the chain's end drops. */
    static boolean accepts(String script, String chain, String address, Packet packet) {
        String prefix = "add rule inet floci_sg " + chain + " ";
        String family = address.contains(":") ? "ip6" : "ip";
        for (String line : script.split("\n")) {
            if (!line.startsWith(prefix)) {
                continue;
            }
            String[] words = line.substring(prefix.length()).split(" ");
            if (!words[0].equals(family) || !Set.of("saddr", "daddr").contains(words[1])
                    || words[2].startsWith("169.254.") || words[2].startsWith("fd00:ec2")) {
                continue;   // Loopback, connection state, metadata and the resolver: none names a peer or a range.
            }
            String range = words[2].contains("/") ? words[2] : words[2] + (family.equals("ip6") ? "/128" : "/32");
            if (SecurityGroupPolicy.inCidr(address, range) && matches(List.of(words).subList(3, words.length - 1), packet)) {
                return words[words.length - 1].equals("accept");
            }
        }
        return false;
    }

    private static boolean matches(List<String> expression, Packet packet) {
        if (expression.isEmpty()) {
            return true;
        }
        if (expression.getFirst().equals("meta")) {
            return expression.getLast().equals(packet.protocol());
        }
        if (!expression.getFirst().equals(packet.protocol())) {
            return false;
        }
        if (expression.get(1).equals("type")) {
            return Integer.parseInt(expression.get(2)) == packet.port();
        }
        String[] ports = expression.get(2).split("-");
        return packet.port() >= Integer.parseInt(ports[0]) && packet.port() <= Integer.parseInt(ports[ports.length - 1]);
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(Random random, int index, String vpc, boolean isolated) {
        List<String> ipv6 = random.nextInt(3) == 0 ? List.of("2001:db8::1" + index) : List.of();
        List<SecurityGroup> groups = new ArrayList<>(List.of(randomGroup(random)));
        if (random.nextInt(3) == 0) {
            groups.add(randomGroup(random));
        }
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, vpc, "eni-" + index, "10.0.0.1" + index, ipv6,
                "172.18.0.1" + index, ipv6.isEmpty() ? null : "fd00::1" + index,
                Set.of(random.nextBoolean() ? "sg-a" : "sg-b"), groups, List.of(), false,
                isolated ? Set.of("10.0.0.1" + index) : Set.of());
    }

    private static SecurityGroupNftCompiler.Endpoint plain(int index, String vpc, SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, vpc, "eni-" + index, "10.0.0.1" + index,
                "172.18.0.1" + index, Set.of("sg-a"), List.of(group), List.of(), false, Set.of("10.0.0.1" + index));
    }

    private static SecurityGroup group() {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-a");
        group.setVpcId("vpc-1");
        group.setOwnerId(ACCOUNT);
        group.setIpPermissions(List.of());
        group.setIpPermissionsEgress(List.of());
        return group;
    }

    private static SecurityGroup randomGroup(Random random) {
        SecurityGroup group = group();
        group.setIpPermissions(permissions(random));
        group.setIpPermissionsEgress(permissions(random));
        return group;
    }

    private static List<IpPermission> permissions(Random random) {
        List<IpPermission> permissions = new ArrayList<>();
        for (int count = random.nextInt(4); count > 0; count--) {
            String protocol = List.of("-1", "-1", "tcp", "tcp", "udp", "icmp", "47").get(random.nextInt(7));
            boolean ports = protocol.equals("tcp") || protocol.equals("udp");
            Integer from = ports ? List.of(22, 443, 9300).get(random.nextInt(3)) : protocol.equals("icmp") ? Integer.valueOf(8) : null;
            Integer to = ports ? Integer.valueOf(from + random.nextInt(2) * 100) : null;
            IpPermission permission = cidr(protocol, from, to, null);
            switch (random.nextInt(6)) {
                case 0 -> permission.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
                case 1 -> permission.setIpRanges(List.of(new IpRange("10.0.0.0/8")));
                case 2 -> permission.setIpRanges(List.of(new IpRange("172.18.0.0/16"), new IpRange("10.0.0.12/32")));
                case 3 -> {
                    UserIdGroupPair pair = new UserIdGroupPair();
                    pair.setGroupId(random.nextBoolean() ? "sg-a" : "sg-b");
                    permission.setUserIdGroupPairs(List.of(pair));
                }
                case 4 -> {
                    PrefixListId list = new PrefixListId();
                    list.setPrefixListId(List.of("pl-peers", "pl-other", "pl-v6").get(random.nextInt(3)));
                    permission.setPrefixListIds(List.of(list));
                }
                default -> {
                    Ipv6Range range = new Ipv6Range();
                    range.setCidrIpv6(random.nextBoolean() ? "::/0" : "2001:db8::/64");
                    permission.setIpv6Ranges(List.of(range));
                }
            }
            permissions.add(permission);
        }
        return permissions;
    }

    private static IpPermission cidr(String protocol, Integer from, Integer to, String range) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(protocol);
        permission.setFromPort(from);
        permission.setToPort(to);
        if (range != null) {
            permission.setIpRanges(List.of(new IpRange(range)));
        }
        return permission;
    }
}
