package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/** A namespace is written again only when a peer that came or went changes what it accepts. */
class SecurityGroupFirewallSettledPeerTest extends SecurityGroupFirewallPeerFixture {

    @Test
    void aNewEndpointIsNotWrittenIntoPeersWhoseVerdictsItDoesNotChange() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroup outbound = outboundOnly("sg-functions");
        for (int index = 0; index < 8; index++) {
            manager.register(member(index, outbound), helper(index), Map.of());
        }
        installs.clear();

        manager.register(member(8, outbound), helper(8), Map.of());

        assertEquals(Set.of(helper(8)), written(), "only the new endpoint's own namespace is written");
        List<SecurityGroupNftCompiler.Endpoint> all = new ArrayList<>();
        for (int index = 0; index <= 8; index++) {
            all.add(member(index, outbound));
        }
        for (int index = 0; index <= 8; index++) {
            assertDecidesAsComplete(index, member(index, outbound), all);
        }
    }

    /** As a load balancer does whose address type goes from ipv4 to dualstack and back. */
    @Test
    void aPeersIpv6AddressThatEntersDnsIsRefusedByEveryClientUntilItLeaves() {
        String refused = " egress ip6 daddr fd00::9 meta l4proto tcp reject with tcp reset\n";
        SecurityGroupFirewallManager manager = manager();
        SecurityGroup outbound = outboundOnly("sg-functions");
        manager.register(member(0, outbound), helper(0), Map.of());
        manager.register(node(1, outbound, false), helper(1), Map.of());
        assertFalse(installed.get(helper(0)).contains(refused));

        manager.register(node(1, outbound, true), helper(1), Map.of());
        assertTrue(installed.get(helper(0)).contains(refused), "a client that was there before");
        manager.register(member(2, outbound), helper(2), Map.of());
        assertTrue(installed.get(helper(2)).contains(refused), "a client that came later");
        assertFalse(installed.get(helper(1)).contains(refused), "the node itself");

        manager.register(node(1, outbound, false), helper(1), Map.of());
        assertFalse(installed.get(helper(0)).contains(refused));
        assertFalse(installed.get(helper(2)).contains(refused));
    }

    private SecurityGroupNftCompiler.Endpoint node(int index, SecurityGroup group, boolean ipv6InDns) {
        SecurityGroupNftCompiler.Endpoint member = member(index, group);
        return new SecurityGroupNftCompiler.Endpoint(member.accountId(), member.region(), member.vpcId(),
                member.eniId(), member.logicalAddress(), List.of(), member.transportAddress(), "fd00::9",
                member.groupIds(), member.groups(), List.of(), false, Set.of(), List.of(), Map.of(), ipv6InDns);
    }

    @Test
    void aPeerWhoseRuleNamesTheNewEndpointIsStillWritten() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroup functions = outboundOnly("sg-functions");
        SecurityGroup database = outboundOnly("sg-database");
        IpPermission fromFunctions = new IpPermission();
        fromFunctions.setIpProtocol("tcp");
        fromFunctions.setFromPort(5432);
        fromFunctions.setToPort(5432);
        UserIdGroupPair source = new UserIdGroupPair();
        source.setGroupId("sg-functions");
        fromFunctions.setUserIdGroupPairs(List.of(source));
        database.setIpPermissions(List.of(fromFunctions));
        manager.register(member(0, database), helper(0), Map.of());
        manager.register(member(1, functions), helper(1), Map.of());
        installs.clear();

        manager.register(member(2, functions), helper(2), Map.of());

        assertEquals(Set.of(helper(0), helper(2)), written());
        assertTrue(installed.get(helper(0)).contains("ingress ip saddr 172.18.0.4 tcp dport 5432 accept"));
        List<SecurityGroupNftCompiler.Endpoint> all = List.of(member(0, database), member(1, functions), member(2, functions));
        for (int index = 0; index < 3; index++) {
            assertDecidesAsComplete(index, all.get(index), all);
        }
    }

    @Test
    void aRetirementWritesOnlyThePeersWhoseVerdictsItChanges() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroup functions = outboundOnly("sg-functions");
        SecurityGroup database = outboundOnly("sg-database");
        IpPermission fromFunctions = new IpPermission();
        fromFunctions.setIpProtocol("tcp");
        fromFunctions.setFromPort(5432);
        fromFunctions.setToPort(5432);
        UserIdGroupPair source = new UserIdGroupPair();
        source.setGroupId("sg-functions");
        fromFunctions.setUserIdGroupPairs(List.of(source));
        database.setIpPermissions(List.of(fromFunctions));
        List<SecurityGroupNftCompiler.Endpoint> all = new ArrayList<>(List.of(member(0, database)));
        for (int index = 1; index <= 8; index++) {
            all.add(member(index, functions));
        }
        for (int index = 0; index <= 8; index++) {
            manager.register(all.get(index), helper(index), Map.of());
        }
        installs.clear();

        manager.unregisterAll(List.of("eni-7", "eni-8"));

        assertEquals(Set.of(helper(0), helper(7), helper(8)), written(),
                "the two that left are closed, and only the peer that admitted them is written");
        assertEquals(3, installs.size());
        assertFalse(installed.get(helper(0)).contains("172.18.0.9"));
        assertFalse(installed.get(helper(0)).contains("172.18.0.10"));
        List<SecurityGroupNftCompiler.Endpoint> left = all.subList(0, 7);
        for (int index = 0; index < 7; index++) {
            assertDecidesAsComplete(index, all.get(index), left);
        }
    }

    /** A retired address decides as any other outside address does, so its next holder starts from nothing. */
    @Test
    void anAddressARetiredPeerHeldIsNoPeerOfTheNamespacesThatKeptTheirPolicy() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroup outbound = outboundOnly("sg-functions");
        for (int index = 0; index < 3; index++) {
            manager.register(member(index, outbound), helper(index), Map.of());
        }
        installs.clear();

        manager.unregister("eni-2");

        assertEquals(Set.of(helper(2)), written());
        String kept = installed.get(helper(0));
        String complete = SecurityGroupNftCompiler.compile(member(0, outbound),
                List.of(member(0, outbound), member(1, outbound)), Map.of(), List.of(), false);
        for (String chain : List.of("ingress", "egress", "fwd_ingress", "fwd_egress")) {
            for (SecurityGroupDecisionsTest.Packet packet : SecurityGroupDecisionsTest.PACKETS) {
                assertEquals(SecurityGroupDecisionsTest.accepts(complete, chain, "172.18.0.4", packet),
                        SecurityGroupDecisionsTest.accepts(kept, chain, "172.18.0.4", packet), chain + " " + packet);
            }
        }
    }

    /** The installed policy, written or not since the last peer came, treats every packet as the complete one does. */
    private void assertDecidesAsComplete(int index, SecurityGroupNftCompiler.Endpoint endpoint,
                                         List<SecurityGroupNftCompiler.Endpoint> all) {
        String complete = SecurityGroupNftCompiler.compile(endpoint, all, Map.of(), List.of(), false);
        for (String chain : List.of("ingress", "egress", "fwd_ingress", "fwd_egress")) {
            for (SecurityGroupNftCompiler.Endpoint peer : all) {
                for (SecurityGroupDecisionsTest.Packet packet : SecurityGroupDecisionsTest.PACKETS) {
                    assertEquals(SecurityGroupDecisionsTest.accepts(complete, chain, peer.transportAddress(), packet),
                            SecurityGroupDecisionsTest.accepts(installed.get(helper(index)), chain,
                                    peer.transportAddress(), packet),
                            helper(index) + " " + chain + " " + peer.transportAddress() + " " + packet);
                }
            }
        }
    }

    @Test
    void aReconcileStillWritesEveryNamespace() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroup outbound = outboundOnly("sg-functions");
        for (int index = 0; index < 3; index++) {
            manager.register(member(index, outbound), helper(index), Map.of());
        }
        installs.clear();

        manager.reconcileAll();

        assertEquals(Set.of(helper(0), helper(1), helper(2)), written());
        assertTrue(installed.get(helper(0)).contains("egress ip daddr 172.18.0.4 accept"),
                "a full write names every peer again");
    }

    private Set<String> written() {
        Set<String> helpers = new HashSet<>();
        installs.forEach(install -> helpers.add(install[0]));
        return helpers;
    }

    private SecurityGroupNftCompiler.Endpoint member(int index, SecurityGroup group) {
        return endpoint(index).withPolicy(Set.of(group.getGroupId()), List.of(group));
    }

    /** What CDK gives a function in a VPC: no inbound rule, and all traffic out. */
    private static SecurityGroup outboundOnly(String id) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(id);
        group.setVpcId("vpc-a");
        group.setOwnerId("111111111111");
        group.setIpPermissions(List.of());
        IpPermission all = new IpPermission();
        all.setIpProtocol("-1");
        all.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
        group.setIpPermissionsEgress(List.of(all));
        return group;
    }
}
