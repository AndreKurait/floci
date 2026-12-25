package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.SecurityGroup;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A namespace can outlast its security group: that of a failed launch whose container Docker does not remove. */
class SecurityGroupFirewallDeletedGroupTest extends SecurityGroupFirewallPeerFixture {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String CLOSED = SecurityGroupNftCompiler.quarantineRuleset();

    @Test
    void aGroupDeletedWhileARuleChangeWaitsClosesOnlyTheNamespacesOfItsMembers() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint changed = member(0, "sg-changed");
        SecurityGroupNftCompiler.Endpoint leftover = member(1, "sg-deleted");
        SecurityGroupNftCompiler.Endpoint other = member(2, "sg-other");
        register(manager, changed, leftover, other);
        String before = installed.get(helper(2));
        Map<String, SecurityGroup> groups = new ConcurrentHashMap<>(groupsOf(changed, leftover, other));
        CompletableFuture<Void> change;
        // A pass holds this monitor to its end.
        synchronized (manager) {
            change = CompletableFuture.runAsync(() -> manager.refreshPolicies(ACCOUNT, REGION, () ->
                    new SecurityGroupFirewallManager.Rules(Map.copyOf(groups), Map.of())));
            assertThrows(TimeoutException.class, () -> change.get(200, TimeUnit.MILLISECONDS));
            groups.remove("sg-deleted");
            changed.groups().getFirst().setIpPermissions(List.of());
            installs.clear();
        }

        change.get(10, TimeUnit.SECONDS);

        assertEquals(CLOSED, installed.get(helper(1)));
        assertPolicy(changed, 0, changed, leftover, other);
        assertEquals(before, installed.get(helper(2)));
        assertEquals(List.of(helper(0), helper(1)), installs.stream().map(install -> install[0]).sorted().toList(),
                "Each of the two is written once, and no other");
        assertFalse(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-none")), "Every policy is settled");
    }

    @Test
    void itStaysClosedInLaterPassesUntilItGetsAnotherGroup() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint stays = member(0, "sg-stays");
        SecurityGroupNftCompiler.Endpoint leftover = member(1, "sg-deleted");
        register(manager, stays, leftover);
        Map<String, SecurityGroup> groups = groupsOf(stays);
        manager.refreshPolicies(ACCOUNT, REGION, groups, Map.of());
        assertEquals(CLOSED, installed.get(helper(1)));
        installs.clear();

        SecurityGroupNftCompiler.Endpoint later = member(2, "sg-later");
        register(manager, later);
        manager.updateIpv6Addresses(leftover.eniId(), List.of("2001:db8::10"));
        manager.reconcileAll();
        manager.refreshPolicies(ACCOUNT, REGION, groupsOf(stays, later), Map.of());

        assertTrue(installs.stream().filter(install -> install[0].equals(helper(1)))
                .allMatch(install -> install[1].equals(CLOSED)), "It was opened again");

        manager.updateGroups(leftover.eniId(), Set.of("sg-stays"), groups, Map.of());

        SecurityGroupNftCompiler.Endpoint moved = leftover.withIpv6Addresses(List.of("2001:db8::10"))
                .withPolicy(Set.of("sg-stays"), stays.groups());
        assertPolicy(moved, 1, stays, moved, later);
        assertPolicy(stays, 0, stays, moved, later);
    }

    @Test
    void aMemberOfAnotherGroupThatStaysIsClosedToo() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint stays = member(0, "sg-stays");
        SecurityGroupNftCompiler.Endpoint leftover = member(1, "sg-deleted");
        SecurityGroupNftCompiler.Endpoint both = leftover.withPolicy(Set.of("sg-stays", "sg-deleted"),
                List.of(stays.groups().getFirst(), leftover.groups().getFirst()));
        register(manager, stays, both);

        manager.refreshPolicies(ACCOUNT, REGION, groupsOf(stays), Map.of());

        assertEquals(CLOSED, installed.get(helper(1)));
        assertPolicy(stays, 0, stays, both);
    }

    @Test
    void aNamespaceThatCannotBeClosedIsStoppedAndClosesNoOther() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint stays = member(0, "sg-stays");
        register(manager, stays, member(1, "sg-deleted"));
        failNextInstall.add(helper(1));
        installs.clear();

        manager.refreshPolicies(ACCOUNT, REGION, groupsOf(stays), Map.of());

        assertEquals(Set.of(helper(1)), stoppedHelpers);
        assertPolicy(stays, 0, stays);
        assertTrue(installs.stream().noneMatch(install -> install[1].equals(CLOSED)), "Another namespace was closed");
    }

    @Test
    void aNamespaceIsNotRegisteredWithoutTheRulesOfItsGroups() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint endpoint = member(0, "sg-a").withPolicy(Set.of("sg-a"), List.of());

        assertThrows(IllegalArgumentException.class, () -> manager.register(endpoint, helper(0), Map.of()));

        assertEquals(CLOSED, installed.get(helper(0)));
    }

    private void register(SecurityGroupFirewallManager manager, SecurityGroupNftCompiler.Endpoint... members) {
        for (SecurityGroupNftCompiler.Endpoint member : members) {
            manager.register(member, "helper-" + member.eniId().substring("eni-".length()), Map.of());
        }
    }

    /** An interface with a group of its own, which nothing else refers to. */
    private SecurityGroupNftCompiler.Endpoint member(int index, String groupId) {
        SecurityGroupNftCompiler.Endpoint original = endpoint(index);
        original.groups().getFirst().setGroupId(groupId);
        return original.withPolicy(Set.of(groupId), original.groups());
    }

    private static Map<String, SecurityGroup> groupsOf(SecurityGroupNftCompiler.Endpoint... members) {
        return Arrays.stream(members).flatMap(member -> member.groups().stream())
                .collect(Collectors.toMap(SecurityGroup::getGroupId, group -> group));
    }

    private void assertPolicy(SecurityGroupNftCompiler.Endpoint target, int index,
                              SecurityGroupNftCompiler.Endpoint... all) {
        List<SecurityGroupNftCompiler.Endpoint> peers = Arrays.stream(all)
                .sorted(Comparator.comparing(SecurityGroupNftCompiler.Endpoint::eniId)).toList();
        assertEquals(canonical(SecurityGroupNftCompiler.compile(target, peers, Map.of(), List.of(), false)),
                canonical(installed.get(helper(index))));
    }
}
