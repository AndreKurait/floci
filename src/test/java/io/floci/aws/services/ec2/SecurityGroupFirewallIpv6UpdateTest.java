package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.SecurityGroup;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityGroupFirewallIpv6UpdateTest extends SecurityGroupFirewallPeerFixture {
    private static final List<String> NEW_ADDRESS = List.of("2001:db8::20");

    @Test
    void addressReplacementAndRemovalPreserveNativeIdentity() throws ReflectiveOperationException {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint original = dualStackEndpoint();
        manager.register(original, helper(0), Map.of());
        List<String> addresses = new ArrayList<>(List.of("2001:db8::20", "2001:db8::21"));

        manager.updateIpv6Addresses(original.eniId(), addresses);
        addresses.clear();

        assertEquals(original.withIpv6Addresses(List.of("2001:db8::20", "2001:db8::21")),
                storedEndpoint(manager, original.eniId()));
        String updated = installed.get(helper(0));
        manager.reconcileAll();
        assertEquals(updated, installed.get(helper(0)));
        manager.updateIpv6Addresses(original.eniId(), List.of());
        assertEquals(original.withIpv6Addresses(List.of()), storedEndpoint(manager, original.eniId()));
    }

    @Test
    void failedUpdateRestoresIdentityAndQuarantinesPeersUntilRecovery() throws ReflectiveOperationException {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint original = dualStackEndpoint();
        manager.register(original, helper(0), Map.of());
        manager.register(endpoint(1), helper(1), Map.of());
        Map<String, String> before = Map.copyOf(installed);
        failNextInstall.add(helper(0));

        assertThrows(IllegalStateException.class,
                () -> manager.updateIpv6Addresses(original.eniId(), List.of("2001:db8::20")));

        assertEquals(original, storedEndpoint(manager, original.eniId()));
        for (String helper : List.of(helper(0), helper(1))) {
            assertEquals(SecurityGroupNftCompiler.quarantineRuleset(), installed.get(helper));
        }
        manager.reconcileAll();
        assertEquals(before, installed);
        manager.updateIpv6Addresses(original.eniId(), List.of("2001:db8::20"));
        assertEquals(original.withIpv6Addresses(List.of("2001:db8::20")),
                storedEndpoint(manager, original.eniId()));
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /** Catches: each load balancer whose interface got or lost an IPv6 address had every namespace written again. */
    @Test
    void aChangeOfAddressesWritesOnlyThePoliciesThatItChanges() {
        SecurityGroupFirewallManager manager = manager();
        registerFour(manager);
        assertFalse(acceptsNewAddress(helper(1)), "Its rule names an address that nobody has yet");
        installs.clear();

        manager.updateIpv6Addresses("eni-0", NEW_ADDRESS);

        assertTrue(acceptsNewAddress(helper(1)), "Its rule names the new address");
        assertTrue(written().contains(helper(1)));
        assertFalse(written().contains(helper(2)), "It has no rule for the others");
        assertComplete(manager);
        installs.clear();

        manager.updateIpv6Addresses("eni-0", List.of());

        assertFalse(acceptsNewAddress(helper(1)), "The address is gone");
        assertFalse(written().contains(helper(2)));
        assertComplete(manager);
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void aChangeOfAddressesWritesEveryPolicyAfterAFailedWrite() {
        SecurityGroupFirewallManager manager = manager();
        registerFour(manager);
        failNextInstall.add(helper(1));
        assertThrows(IllegalStateException.class, () -> manager.updateIpv6Addresses("eni-0", NEW_ADDRESS));
        assertEquals(Set.of(SecurityGroupNftCompiler.quarantineRuleset()), Set.copyOf(installed.values()));
        installs.clear();

        manager.updateIpv6Addresses("eni-0", NEW_ADDRESS);

        assertEquals(installed.keySet(), written());
        assertTrue(acceptsNewAddress(helper(1)));
        assertComplete(manager);
    }

    /** Catches: a helper that Docker started again kept its default-deny table, as Floci took its old policy as there. */
    @Test
    void aNamespaceThatStartsAgainGetsItsWholePolicy() {
        SecurityGroupFirewallManager manager = manager();
        registerFour(manager);
        String before = installed.get(helper(2));
        stoppedHelpers.add(helper(2));
        manager.restartNamespace(helper(2));
        assertEquals(SecurityGroupNftCompiler.initialRuleset(), installed.get(helper(2)));

        manager.register(alone(2), helper(2), Map.of());

        assertEquals(before, installed.get(helper(2)));
        manager.updateIpv6Addresses("eni-0", NEW_ADDRESS);
        assertEquals(before, installed.get(helper(2)));
        assertComplete(manager);
    }

    /** The namespaces outlive Floci, with the policies of the one before. */
    @Test
    void anotherFlociWritesEveryPolicyAgain() {
        registerFour(manager());
        installed.replaceAll((helper, rules) -> "of the Floci before");
        installs.clear();
        SecurityGroupFirewallManager manager = manager();

        registerFour(manager);
        manager.updateIpv6Addresses("eni-0", NEW_ADDRESS);

        assertEquals(installed.keySet(), written());
        assertFalse(installed.containsValue("of the Floci before"));
        assertTrue(acceptsNewAddress(helper(1)));
        assertComplete(manager);
    }

    /** One that changes, one with a rule for its new address, one of the first one's group and one without a rule. */
    private void registerFour(SecurityGroupFirewallManager manager) {
        manager.register(dualStackEndpoint(), helper(0), Map.of(), false);
        SecurityGroup range = new SecurityGroup();
        range.setGroupId("sg-range");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        permission.setIpv6Ranges(List.of(new Ipv6Range(NEW_ADDRESS.getFirst() + "/128")));
        range.setIpPermissions(List.of(permission));
        manager.register(endpoint(3), helper(3), Map.of(), false);
        // After the two of sg-a, so that their policies name these: one that comes later changes no verdict of theirs.
        manager.register(endpoint(1).withPolicy(Set.of("sg-range"), List.of(range)), helper(1), Map.of(), false);
        manager.register(alone(2), helper(2), Map.of());
    }

    private SecurityGroupNftCompiler.Endpoint alone(int index) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-alone");
        return endpoint(index).withPolicy(Set.of("sg-alone"), List.of(group));
    }

    private boolean acceptsNewAddress(String helper) {
        return installed.get(helper).lines().anyMatch(line ->
                line.contains(" ip6 saddr 2001:db8:1::10 ") && line.endsWith(" accept"));
    }

    private Set<String> written() {
        return installs.stream().map(install -> install[0]).collect(Collectors.toSet());
    }

    private void assertComplete(SecurityGroupFirewallManager manager) {
        Map<String, String> now = Map.copyOf(installed);
        manager.reconcileAll();
        assertEquals(now, installed, "A pass that writes every policy changes nothing");
    }

    /**
     * A rule for all of IPv6 means the VPC's addresses, so it must not reach a node by its address on Docker's network:
     * each policy with such a rule names a node that has only that one. One without any IPv6 costs no such write.
     */
    @Test
    void aNodeWithoutIpv6WritesNoOtherPolicyWhenItComesAndWhenItGoes() {
        SecurityGroupFirewallManager manager = manager();
        Set<String> others = new HashSet<>();
        for (int index = 1; index <= 5; index++) {
            manager.register(endpoint(index).withPolicy(Set.of("sg-open"), List.of(open())), helper(index), Map.of());
            others.add(helper(index));
        }
        manager.refreshPeers();
        installs.clear();

        manager.registerAll(List.of(protectedNode(20, null)));
        manager.refreshPeers();

        assertEquals(Set.of(helper(20)), written());
        installs.clear();

        manager.unregister("eni-20");
        manager.refreshPeers();

        assertFalse(written().stream().anyMatch(others::contains), () -> "It goes: " + written());
        installs.clear();

        manager.registerAll(List.of(protectedNode(21, "2001:db8:1::21")));
        manager.refreshPeers();

        assertTrue(written().containsAll(others), () -> "With an address on Docker's network: " + written());
    }

    private SecurityGroupFirewallManager.Protection protectedNode(int index, String transportIpv6Address) {
        SecurityGroupNftCompiler.Endpoint plain = endpoint(index);
        return new SecurityGroupFirewallManager.Protection(new SecurityGroupNftCompiler.Endpoint(plain.accountId(),
                plain.region(), plain.vpcId(), plain.eniId(), plain.logicalAddress(), List.of(),
                plain.transportAddress(), transportIpv6Address, Set.of("sg-node"), List.of(open()), List.of(), false,
                Set.of(), List.of(), Map.of()), helper(index), Map.of());
    }

    private static SecurityGroup open() {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-open");
        IpPermission all = new IpPermission();
        all.setIpProtocol("-1");
        all.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
        all.setIpv6Ranges(List.of(new Ipv6Range("::/0")));
        group.setIpPermissions(List.of());
        group.setIpPermissionsEgress(List.of(all));
        return group;
    }

    @Test
    void absentInterfaceDoesNotChangePolicies() {
        SecurityGroupFirewallManager manager = manager();
        installs.clear();
        manager.updateIpv6Addresses("eni-absent", List.of("2001:db8::20"));
        assertTrue(installs.isEmpty());
    }

    @Test
    void stoppedHelperIsNotResurrectedByAddressUpdate() throws ReflectiveOperationException {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint original = dualStackEndpoint();
        manager.register(original, helper(0), Map.of());
        stoppedHelpers.add(helper(0));

        manager.updateIpv6Addresses(original.eniId(), List.of("2001:db8::20"));

        Field field = SecurityGroupFirewallManager.class.getDeclaredField("endpoints");
        field.setAccessible(true);
        assertFalse(((Map<?, ?>) field.get(manager)).containsKey(original.eniId()));
    }

    private SecurityGroupNftCompiler.Endpoint dualStackEndpoint() {
        SecurityGroupNftCompiler.Endpoint original = endpoint(0);
        SecurityGroupNftCompiler.ControlConnection control =
                new SecurityGroupNftCompiler.ControlConnection("192.0.2.10", 443);
        return new SecurityGroupNftCompiler.Endpoint(original.accountId(), original.region(), original.vpcId(),
                original.eniId(), original.logicalAddress(), List.of("2001:db8::10"), original.transportAddress(),
                "2001:db8:1::10", original.groupIds(), original.groups(), List.of(control), true,
                Set.of("192.0.2.11"), List.of(), Map.of("peer.example", control));
    }

    private static SecurityGroupNftCompiler.Endpoint storedEndpoint(SecurityGroupFirewallManager manager,
                                                                    String eniId)
            throws ReflectiveOperationException {
        Field endpoints = SecurityGroupFirewallManager.class.getDeclaredField("endpoints");
        endpoints.setAccessible(true);
        Map<?, ?> stored = (Map<?, ?>) endpoints.get(manager);
        Object protectedEndpoint = stored.get(eniId);
        Method accessor = protectedEndpoint.getClass().getDeclaredMethod("endpoint");
        accessor.setAccessible(true);
        return (SecurityGroupNftCompiler.Endpoint) accessor.invoke(protectedEndpoint);
    }

}
