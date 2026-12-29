package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityGroupFirewallRuleRefreshTest extends SecurityGroupFirewallPeerFixture {

    @ParameterizedTest
    @CsvSource({"111111111111,us-east-1", "222222222222,us-east-1", "111111111111,us-west-2"})
    void unrelatedRuleChangesDoNotReinstallWorkingPolicies(String account, String region) {
        SecurityGroupFirewallManager manager = manager();
        for (int index = 0; index < 3; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        assertFinal(3);
        installs.clear();

        SecurityGroup attached = endpoint(0).groups().getFirst();
        SecurityGroup unrelated = peer(3, account, region, "sg-unused").groups().getFirst();
        manager.refreshPolicies(account, region,
                Map.of(attached.getGroupId(), attached, unrelated.getGroupId(), unrelated), Map.of());

        assertTrue(installs.isEmpty(), "unchanged policies must not execute Docker nft writes");
        assertFinal(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ruleChangesReinstallOnlyAffectedPolicies(boolean egress) {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, "222222222222", "us-east-1", "sg-b");
        manager.register(first, helper(0), Map.of());
        manager.register(other, helper(1), Map.of());
        String before = installed.get(helper(0));
        installs.clear();

        SecurityGroup group = first.groups().getFirst();
        if (egress) {
            group.setIpPermissionsEgress(List.of());
        } else {
            group.setIpPermissions(List.of());
        }
        manager.refreshPolicies(first.accountId(), first.region(), Map.of(group.getGroupId(), group), Map.of());

        assertEquals(List.of(helper(0)), touched());
        assertNotEquals(before, installed.get(helper(0)));
        assertPolicies(List.of(first, other), Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /** A network load balancer can have interfaces without security groups. No rule change concerns them. */
    @Test
    void ruleChangesLeaveAnInterfaceWithoutSecurityGroupsItsRules() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint grouped = peer(1, first.accountId(), first.region(), "sg-b");
        SecurityGroupNftCompiler.Endpoint open = grouped.withPolicy(Set.of(), grouped.groups());
        manager.register(first, helper(0), Map.of());
        manager.register(open, helper(1), Map.of());
        String before = installed.get(helper(1));
        installs.clear();

        SecurityGroup group = first.groups().getFirst();
        group.setIpPermissions(List.of());
        manager.refreshPolicies(first.accountId(), first.region(), Map.of(group.getGroupId(), group), Map.of());

        assertEquals(List.of(helper(0)), touched());
        assertEquals(before, installed.get(helper(1)));
        assertPolicies(List.of(first, open), Map.of());
    }

    @Test
    void prefixListChangesReplaceTheOldAddresses() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, "222222222222", "us-east-1", "sg-b");
        IpPermission ingress = tcp();
        ingress.setPrefixListIds(List.of(new PrefixListId("pl-clients", "clients")));
        SecurityGroup group = first.groups().getFirst();
        group.setIpPermissions(List.of(ingress));
        manager.register(first, helper(0), Map.of("pl-clients", List.of("192.0.2.0/24")));
        manager.register(other, helper(1), Map.of());
        assertTrue(installed.get(helper(0)).contains("192.0.2.0/24"));
        installs.clear();

        Map<String, List<String>> updated = Map.of("pl-clients", List.of("198.51.100.0/24"));
        manager.refreshPolicies(first.accountId(), first.region(), Map.of(group.getGroupId(), group), updated);

        assertEquals(List.of(helper(0)), touched());
        assertFalse(installed.get(helper(0)).contains("192.0.2.0/24"));
        assertTrue(installed.get(helper(0)).contains("198.51.100.0/24"));
        assertPolicies(List.of(first, other), updated);
    }

    @Test
    void aRuleAdmitsOnlyTheReferencedPeerInItsVpc() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint referenced = peer(1, first.accountId(), first.region(), "sg-b");
        SecurityGroupNftCompiler.Endpoint foreign = peer(2, "222222222222", first.region(), "sg-b");
        manager.register(first, helper(0), Map.of());
        manager.register(referenced, helper(1), Map.of());
        manager.register(foreign, helper(2), Map.of());
        String before = installed.get(helper(0));
        installs.clear();

        UserIdGroupPair reference = new UserIdGroupPair();
        reference.setGroupId("sg-b");
        reference.setUserId(referenced.accountId());
        IpPermission ingress = tcp();
        ingress.setUserIdGroupPairs(List.of(reference));
        SecurityGroup group = first.groups().getFirst();
        List<IpPermission> original = group.getIpPermissions();
        group.setIpPermissions(List.of(ingress));
        Map<String, SecurityGroup> groups = Map.of(group.getGroupId(), group,
                "sg-b", referenced.groups().getFirst());
        manager.refreshPolicies(first.accountId(), first.region(), groups, Map.of());

        assertEquals(List.of(helper(0)), touched());
        assertTrue(installed.get(helper(0)).contains("ip saddr 172.18.0.3 tcp dport 8080 accept"));
        assertFalse(installed.get(helper(0)).contains("ip saddr 172.18.0.4 tcp dport 8080 accept"));
        assertTrue(installed.get(helper(0)).contains("ip saddr 172.18.0.4 drop"));
        assertPolicies(List.of(first, referenced, foreign), Map.of());
        group.setIpPermissions(original);
        manager.refreshPolicies(first.accountId(), first.region(), groups, Map.of());
        assertEquals(before, installed.get(helper(0)));
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void anInstallFailureQuarantinesPeersAndTheNextRefreshRestoresTheirPolicies() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, "222222222222", "us-east-1", "sg-b");
        manager.register(first, helper(0), Map.of());
        manager.register(other, helper(1), Map.of());
        SecurityGroup group = first.groups().getFirst();
        group.setIpPermissions(List.of());
        failNextInstall.add(helper(0));

        assertThrows(IllegalStateException.class, () -> manager.refreshPolicies(
                first.accountId(), first.region(), Map.of(group.getGroupId(), group), Map.of()));
        for (int index = 0; index < 2; index++) {
            assertEquals(SecurityGroupNftCompiler.quarantineRuleset(),
                    installed.get(helper(index)));
        }
        installs.clear();
        manager.refreshPolicies(first.accountId(), first.region(), Map.of(group.getGroupId(), group), Map.of());

        assertEquals(Set.of(helper(0), helper(1)), Set.copyOf(touched()));
        assertPolicies(List.of(first, other), Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /**
     * Catches: a rule change that first tells every namespace of those that just started, and so takes as long as all
     * of their launches. A launch leaves that to a pass of its own, which waits here for the monitor.
     */
    @Test
    void aRuleChangeWritesOnlyTheNamespacesThatHoldItsGroup() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, first.accountId(), first.region(), "sg-b");
        SecurityGroupNftCompiler.Endpoint coming = peer(2, first.accountId(), first.region(), "sg-c");
        manager.register(first, helper(0), Map.of());
        manager.register(other, helper(1), Map.of());
        SecurityGroup group = first.groups().getFirst();
        IpPermission added = tcp();
        added.setIpRanges(List.of(new IpRange("203.0.113.0/24")));
        synchronized (manager) {
            manager.register(coming, helper(2), Map.of(), false);
            installs.clear();
            group.setIpPermissions(Stream.concat(group.getIpPermissions().stream(), Stream.of(added)).toList());

            manager.refreshRulesAlone(first.accountId(), first.region(), Set.of("sg-a"),
                    () -> rules(first, other, coming));

            assertEquals(List.of(helper(0)), touched());
            assertTrue(installed.get(helper(0)).contains("203.0.113.0/24"), "The rule is in force with the answer");
        }
        manager.awaitPeers(coming.eniId());
        assertPolicies(List.of(first, other, coming), Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void aRuleChangeThatCannotBeInstalledAloneIsInstalledByAWholePass() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, first.accountId(), first.region(), "sg-b");
        SecurityGroupNftCompiler.Endpoint second = endpoint(2);
        manager.register(first, helper(0), Map.of());
        manager.register(other, helper(1), Map.of());
        manager.register(second, helper(2), Map.of());
        SecurityGroup group = first.groups().getFirst();
        group.setIpPermissions(List.of());
        stoppedHelpers.add(helper(2));
        missingHelpers.add(helper(2));

        manager.refreshRules(first.accountId(), first.region(), Set.of("sg-a"), () -> rules(first, other));

        // A policy written before the instance was found gone may still name it, where that decides nothing.
        String gone = second.transportAddress();
        for (int index = 0; index < 2; index++) {
            List<String> rules = canonical(installed.get(helper(index)));
            assertTrue(rules.stream().noneMatch(rule -> rule.contains("ingress ip saddr " + gone) && rule.endsWith("accept")),
                    "Nothing comes in from the address of the ended instance");
            assertEquals(canonical(SecurityGroupNftCompiler.compile(List.of(first, other).get(index),
                            List.of(first, other), Map.of(), List.of(), false)),
                    rules.stream().filter(rule -> !rule.contains(gone + " ")).toList());
        }
        assertFalse(manager.enforcesAny(first.accountId(), first.region(), Set.of("sg-none")), "Every policy is settled");
        manager.reconcileAll();
        assertPolicies(List.of(first, other), Map.of());
    }

    @Test
    void theNextRuleChangeOpensWhatAFailedPassClosed() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, first.accountId(), first.region(), "sg-b");
        manager.register(first, helper(0), Map.of());
        manager.register(other, helper(1), Map.of());
        first.groups().getFirst().setIpPermissions(List.of());
        failNextInstall.add(helper(0));
        assertThrows(IllegalStateException.class, () -> manager.refreshPolicies(first.accountId(), first.region(),
                () -> rules(first, other)));
        assertEquals(SecurityGroupNftCompiler.quarantineRuleset(), installed.get(helper(1)));

        manager.refreshRules(first.accountId(), first.region(), Set.of("sg-a"), () -> rules(first, other));

        assertPolicies(List.of(first, other), Map.of());
    }

    /**
     * Catches: a rule change that waits until a pass has written every namespace, and a pass that puts the rules of
     * before the change back into a namespace it had planned already.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 4})
    void aRuleChangeGetsInBetweenTheWritesOfAPass(int holder) throws Exception {
        policyWriteConcurrency = 1;
        SecurityGroupFirewallManager manager = manager();
        List<SecurityGroupNftCompiler.Endpoint> all = new ArrayList<>();
        for (int index = 0; index < 6; index++) {
            all.add(peer(index, "111111111111", "us-east-1", "sg-" + index));
        }
        SecurityGroupNftCompiler.Endpoint[] each = all.toArray(SecurityGroupNftCompiler.Endpoint[]::new);
        for (int index = 0; index < 5; index++) {
            manager.register(each[index], helper(index), Map.of());
        }
        SecurityGroup group = each[holder].groups().getFirst();
        IpPermission added = tcp();
        added.setIpRanges(List.of(new IpRange("203.0.113.0/24")));
        Thread change = Thread.ofPlatform().unstarted(() -> manager.refreshRules("111111111111", "us-east-1",
                Set.of(group.getGroupId()), () -> rules(each)));
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<String> answered = new AtomicReference<>();
        beforeInstall = (helper, script) -> {
            if (helper.equals(helper(1)) && first.getAndSet(false)) {
                // The pass that tells the others of the last one has begun.
                group.setIpPermissions(List.of(added));
                change.start();
                await().atMost(10, TimeUnit.SECONDS).until(() -> change.getState() == Thread.State.WAITING);
            } else if (helper.equals(helper(2)) && change.getState() != Thread.State.NEW) {
                await().atMost(10, TimeUnit.SECONDS).until(() -> !change.isAlive());
                answered.compareAndSet(null, installed.get(helper(holder)));
            }
        };

        manager.register(each[5], helper(5), Map.of());

        assertTrue(answered.get().contains("203.0.113.0/24"), "The rule is in force with the answer");
        int since = installs.stream().map(install -> install[1]).toList().indexOf(answered.get());
        assertTrue(installs.subList(since, installs.size()).stream().filter(install -> install[0].equals(helper(holder)))
                .allMatch(install -> install[1].contains("203.0.113.0/24")), "No later write takes it back");
        assertPolicies(all, Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /**
     * Catches: a pass that starts over for each rule change it lets in, and so never ends, nor lets the newest
     * namespace in, while callers change rules without a pause.
     */
    @Test
    void aPassEndsAlthoughARuleChangeWaitsAtEachOfItsWrites() throws Exception {
        policyWriteConcurrency = 1;
        SecurityGroupFirewallManager manager = manager();
        List<SecurityGroupNftCompiler.Endpoint> all = IntStream.range(0, 12)
                .mapToObj(index -> peer(index, "111111111111", "us-east-1", "sg-" + index)).toList();
        SecurityGroupNftCompiler.Endpoint[] each = all.toArray(SecurityGroupNftCompiler.Endpoint[]::new);
        for (int index = 0; index < 11; index++) {
            manager.register(each[index], helper(index), Map.of());
        }
        SecurityGroup group = each[0].groups().getFirst();
        List<Thread> changes = new ArrayList<>();
        beforeInstall = (helper, script) -> {
            // The changes themselves write the first one's namespace only.
            if (!helper.equals(helper(0)) && changes.size() < 200) {
                IpPermission added = tcp();
                added.setIpRanges(List.of(new IpRange("203.0.113." + changes.size() + "/32")));
                group.setIpPermissions(List.of(added));
                Thread change = Thread.ofPlatform().start(() -> manager.refreshRules("111111111111", "us-east-1",
                        Set.of(group.getGroupId()), () -> rules(each)));
                changes.add(change);
                await().atMost(10, TimeUnit.SECONDS).until(() -> change.getState() == Thread.State.WAITING);
            }
        };
        installs.clear();

        manager.register(each[11], helper(11), Map.of());

        for (Thread change : changes) {
            assertTrue(change.join(Duration.ofSeconds(10)), "Each change is answered");
        }
        for (int index = 1; index < 11; index++) {
            String helper = helper(index);
            assertEquals(1, installs.stream().filter(install -> install[0].equals(helper)).count(),
                    "The pass writes each namespace once, whatever comes in between");
        }
        assertTrue(changes.size() >= 10, "A change waited at each write");
        assertPolicies(all, Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /**
     * Catches: a launch that fails because its pass never finds the rules as it left them. The callers it answers in
     * between change their groups again at once, and each of its rounds finds those changes.
     */
    @Test
    void aLaunchSucceedsWhileCallersChangeRulesWithoutAPause() throws Exception {
        policyWriteConcurrency = 1;
        SecurityGroupFirewallManager manager = manager();
        List<SecurityGroupNftCompiler.Endpoint> all = IntStream.range(0, 9)
                .mapToObj(index -> peer(index, "111111111111", "us-east-1", "sg-" + index)).toList();
        SecurityGroupNftCompiler.Endpoint[] each = all.toArray(SecurityGroupNftCompiler.Endpoint[]::new);
        for (int index = 0; index < 8; index++) {
            manager.register(each[index], helper(index), Map.of());
        }
        AtomicBoolean over = new AtomicBoolean();
        List<Thread> callers = IntStream.range(0, 6).mapToObj(index -> Thread.ofPlatform().unstarted(() -> {
            SecurityGroup group = each[index].groups().getFirst();
            for (int made = 0; !over.get(); made++) {
                IpPermission added = tcp();
                added.setIpRanges(List.of(new IpRange("203.0." + index + "." + made % 250 + "/32")));
                group.setIpPermissions(List.of(added));
                manager.refreshRules("111111111111", "us-east-1", Set.of(group.getGroupId()), () -> rules(each));
            }
        })).toList();
        AtomicBoolean begun = new AtomicBoolean();
        beforeInstall = (helper, script) -> {
            if (helper.equals(helper(7)) && !begun.getAndSet(true)) {
                callers.forEach(Thread::start);
            }
            if (begun.get()) {
                // Each has changed its group again, and waits for the answer.
                await().atMost(10, TimeUnit.SECONDS).until(() -> callers.stream().allMatch(caller ->
                        caller.getState() == Thread.State.WAITING || caller.getState() == Thread.State.TERMINATED));
            }
        };
        try {
            manager.register(each[8], helper(8), Map.of());
            manager.awaitPeers(each[8].eniId());
        } finally {
            over.set(true);
        }
        for (Thread caller : callers) {
            assertTrue(caller.join(Duration.ofSeconds(10)), "Each change is answered");
        }
        assertTrue(begun.get(), "Callers changed rules during the launch");
        assertPolicies(all, Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /** Catches: a namespace that stays open when its group was deleted and a rule change got in between a pass. */
    @Test
    void aRuleChangeInBetweenClosesTheNamespaceWhoseGroupIsGone() throws Exception {
        policyWriteConcurrency = 1;
        SecurityGroupFirewallManager manager = manager();
        List<SecurityGroupNftCompiler.Endpoint> all = IntStream.range(0, 5)
                .mapToObj(index -> peer(index, "111111111111", "us-east-1", "sg-" + index)).toList();
        for (int index = 0; index < 4; index++) {
            manager.register(all.get(index), helper(index), Map.of());
        }
        Thread change = Thread.ofPlatform().unstarted(() -> manager.refreshRules("111111111111", "us-east-1",
                Set.of("sg-1"), () -> rules(all.get(1), all.get(2), all.get(3), all.get(4))));
        AtomicReference<String> answered = new AtomicReference<>();
        beforeInstall = (helper, script) -> {
            if (helper.equals(helper(1)) && change.getState() == Thread.State.NEW) {
                change.start();
                await().atMost(10, TimeUnit.SECONDS).until(() -> change.getState() == Thread.State.WAITING);
            } else if (helper.equals(helper(3)) && change.getState() != Thread.State.NEW) {
                await().atMost(10, TimeUnit.SECONDS).until(() -> !change.isAlive());
                answered.compareAndSet(null, installed.get(helper(0)));
            }
        };

        manager.register(all.get(4), helper(4), Map.of());

        assertEquals(SecurityGroupNftCompiler.quarantineRuleset(), answered.get());
        assertEquals(SecurityGroupNftCompiler.quarantineRuleset(), installed.get(helper(0)));
    }

    /** Rules come and go while namespaces start and leave: each answer finds its own change in force. */
    @Test
    void whatARuleChangeAnsweredHoldsWhileNamespacesStartAndLeave() throws Exception {
        policyWriteConcurrency = 4;
        SecurityGroupFirewallManager manager = manager();
        List<SecurityGroupNftCompiler.Endpoint> all = new ArrayList<>();
        for (int index = 0; index < 40; index++) {
            all.add(peer(index, "111111111111", "us-east-1", "sg-" + index));
        }
        SecurityGroupNftCompiler.Endpoint[] each = all.toArray(SecurityGroupNftCompiler.Endpoint[]::new);
        for (int index = 0; index < 10; index++) {
            manager.register(each[index], helper(index), Map.of());
        }
        AtomicBoolean over = new AtomicBoolean();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> changes = IntStream.range(0, 6).mapToObj(index -> workers.submit(() -> {
                SecurityGroup group = each[index].groups().getFirst();
                List<IpPermission> without = group.getIpPermissions();
                int made = 0;
                for (; !over.get() || made < 10; made++) {
                    IpPermission added = tcp();
                    String range = "203.0." + index + "." + made % 250 + "/32";
                    added.setIpRanges(List.of(new IpRange(range)));
                    group.setIpPermissions(List.of(added));
                    manager.refreshRules("111111111111", "us-east-1", Set.of(group.getGroupId()), () -> rules(each));
                    assertTrue(installed.get(helper(index)).contains(range), "An added rule is in force");
                    group.setIpPermissions(without);
                    manager.refreshRules("111111111111", "us-east-1", Set.of(group.getGroupId()), () -> rules(each));
                    assertFalse(installed.get(helper(index)).contains(range), "A removed rule is gone");
                }
                return made;
            })).toList();
            List<Future<?>> starts = IntStream.range(10, 40).<Future<?>>mapToObj(index -> workers.submit(() -> {
                manager.register(each[index], helper(index), Map.of());
                if (index >= 30) {
                    manager.unregister(each[index].eniId());
                }
            })).toList();
            try {
                for (Future<?> start : starts) {
                    start.get(60, TimeUnit.SECONDS);
                }
            } finally {
                over.set(true);
            }
            for (Future<Integer> change : changes) {
                change.get(60, TimeUnit.SECONDS);
            }
        }
        manager.reconcileAll();
        assertPolicies(all.subList(0, 30), Map.of());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    private static SecurityGroupFirewallManager.Rules rules(SecurityGroupNftCompiler.Endpoint... endpoints) {
        return new SecurityGroupFirewallManager.Rules(Stream.of(endpoints).flatMap(each -> each.groups().stream())
                .collect(Collectors.toMap(SecurityGroup::getGroupId, group -> group)), Map.of());
    }

    /** Each change is one of another caller, whose own pass waits for this one: this pass sees the edited group. */
    @Test
    void ruleChangesDuringALaunchCutOffNoNamespace() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, "222222222222", "us-east-1", "sg-b");
        manager.register(first, helper(0), Map.of());
        SecurityGroup group = first.groups().getFirst();
        AtomicInteger port = new AtomicInteger(9000);
        beforeInstall = (helper, script) -> {
            if (port.get() < 9005) {
                IpPermission added = tcp();
                added.setFromPort(port.get());
                added.setToPort(port.getAndIncrement());
                added.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
                group.setIpPermissions(Stream.concat(group.getIpPermissions().stream(), Stream.of(added)).toList());
            }
        };

        manager.register(other, helper(1), Map.of());

        assertEquals(9005, port.get());
        assertTrue(installs.stream().noneMatch(install -> SecurityGroupNftCompiler.quarantineRuleset().equals(install[1])));
        assertPolicies(List.of(first, other), Map.of());
    }

    @Test
    void anUnrelatedRefreshStillRetiresAStoppedHelperAndItsPeerPermissions() {
        SecurityGroupFirewallManager manager = manager();
        for (int index = 0; index < 3; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        assertFinal(3);
        stoppedHelpers.add(helper(2));

        manager.refreshPolicies("222222222222", "us-east-1", Map.of(), Map.of());

        assertFinal(2);
        assertFalse(installed.get(helper(0)).contains(" 172.18.0.4 "));
        assertFalse(installed.get(helper(1)).contains(" 172.18.0.4 "));
    }

    @Test
    void explicitReconciliationStillReinstallsUnchangedPolicies() {
        SecurityGroupFirewallManager manager = manager();
        for (int index = 0; index < 2; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        installed.put(helper(0), "externally changed firewall");
        installs.clear();

        manager.reconcileAll();

        assertEquals(Set.of(helper(0), helper(1)), Set.copyOf(touched()));
        assertFinal(2);
    }

    private SecurityGroupNftCompiler.Endpoint peer(int index, String account, String region, String groupId) {
        SecurityGroupNftCompiler.Endpoint original = endpoint(index);
        SecurityGroup group = original.groups().getFirst();
        group.setOwnerId(account);
        group.setGroupId(groupId);
        return new SecurityGroupNftCompiler.Endpoint(account, region, original.vpcId(), original.eniId(),
                original.logicalAddress(), original.transportAddress(), Set.of(groupId), List.of(group));
    }

    private List<String> touched() {
        return installs.stream().map(install -> install[0]).toList();
    }

    private void assertPolicies(List<SecurityGroupNftCompiler.Endpoint> peers,
                                Map<String, List<String>> prefixLists) {
        for (int index = 0; index < peers.size(); index++) {
            assertEquals(canonical(SecurityGroupNftCompiler.compile(
                            peers.get(index), peers, prefixLists, List.of(), false)),
                    canonical(installed.get(helper(index))));
        }
    }

    private static IpPermission tcp() {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(8080);
        permission.setToPort(8080);
        return permission;
    }
}
