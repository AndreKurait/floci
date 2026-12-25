package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which security groups a rule change has to refresh policies for: those a protected interface holds. */
class SecurityGroupFirewallEnforcedGroupsTest extends SecurityGroupFirewallPeerFixture {
    private static final String ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";

    @Test
    void onlyAGroupAProtectedInterfaceOfItsAccountAndRegionHoldsIsEnforced() {
        SecurityGroupFirewallManager manager = manager();
        assertFalse(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-a")), "nothing is protected yet");
        manager.register(endpoint(0), helper(0), Map.of());

        assertTrue(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-a")));
        assertTrue(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-unused", "sg-a")));
        assertFalse(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-unused")));
        assertFalse(manager.enforcesAny(OTHER_ACCOUNT, REGION, Set.of("sg-a")));
        assertFalse(manager.enforcesAny(ACCOUNT, "eu-west-1", Set.of("sg-a")));

        manager.unregister(endpoint(0).eniId());
        assertFalse(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-a")), "a retired interface holds no group");
    }

    @Test
    void aRegistrationCountsWhileItWaitsBehindAPolicyPassAndTheAnswerDoesNot() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        CountDownLatch installing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeInstall = (helper, script) -> {
            installing.countDown();
            awaitUninterruptibly(release);
        };
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> first = workers.submit(() -> manager.register(endpoint(0), helper(0), Map.of()));
            awaitUninterruptibly(installing);
            // The first registration holds the monitor inside Docker I/O; the second can only queue for it.
            Future<?> second = workers.submit(() ->
                    manager.register(peer(1, OTHER_ACCOUNT, "sg-b"), helper(1), Map.of()));
            try {
                await().atMost(5, TimeUnit.SECONDS)
                        .until(() -> manager.enforcesAny(OTHER_ACCOUNT, REGION, Set.of("sg-b")));
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    assertTrue(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-a")));
                    assertFalse(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-unused")));
                }, "a rule change of an unused group must not wait for the pass");
                assertFalse(second.isDone());
            } finally {
                release.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        assertTrue(manager.enforcesAny(OTHER_ACCOUNT, REGION, Set.of("sg-b")));
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    /** The launch read its prefix lists before it waited, and the pass of the rule change can end before it is let in. */
    @Test
    void aRegistrationThatWaitedEnforcesTheRangesOfAPrefixListItsRulesNameByThen() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.policyPrefixLists(anyString(), anyString(), anyList())).thenAnswer(invocation -> {
            List<SecurityGroup> groups = invocation.getArgument(2);
            return groups.stream().flatMap(group -> group.getIpPermissions().stream())
                    .flatMap(permission -> permission.getPrefixListIds().stream())
                    .collect(Collectors.toMap(PrefixListId::getPrefixListId, list -> List.of("203.0.113.0/24")));
        });
        @SuppressWarnings("unchecked")
        Instance<Ec2Service> reference = mock(Instance.class);
        when(reference.get()).thenReturn(ec2);
        manager.ec2 = reference;
        SecurityGroupNftCompiler.Endpoint waiting = peer(1, OTHER_ACCOUNT, "sg-b");
        CountDownLatch installing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeInstall = (helper, script) -> {
            installing.countDown();
            awaitUninterruptibly(release);
        };
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> first = workers.submit(() -> manager.register(endpoint(0), helper(0), Map.of()));
            awaitUninterruptibly(installing);
            Future<?> second = workers.submit(() -> manager.register(waiting, helper(1), Map.of()));
            try {
                await().atMost(5, TimeUnit.SECONDS)
                        .until(() -> manager.enforcesAny(OTHER_ACCOUNT, REGION, Set.of("sg-b")));
                IpPermission clients = new IpPermission();
                clients.setIpProtocol("tcp");
                clients.setFromPort(443);
                clients.setToPort(443);
                clients.setPrefixListIds(List.of(new PrefixListId("pl-clients", "clients")));
                waiting.groups().getFirst().setIpPermissions(List.of(clients));
            } finally {
                release.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        assertTrue(installed.get(helper(1)).contains("203.0.113.0/24"), installed.get(helper(1)));
    }

    @Test
    void aRuleOfAnInterfaceEndpointIsInThePoliciesOfItsVpcAndAChangeRewritesThem() {
        SecurityGroupFirewallManager manager = manager();
        Ec2Service ec2 = mock(Ec2Service.class);
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-endpoint");
        IpPermission clients = new IpPermission();
        clients.setIpProtocol("-1");
        clients.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
        group.setIpPermissions(List.of(clients));
        SecurityGroupNftCompiler.Endpoint caller = endpoint(0);
        when(ec2.serviceEndpoints(ACCOUNT, REGION, caller.vpcId())).thenReturn(List.of(
                new SecurityGroupNftCompiler.ServiceEndpoint(List.of("10.0.1.21"), Set.of("sg-endpoint"),
                        List.of(group), Map.of())));
        @SuppressWarnings("unchecked")
        Instance<Ec2Service> reference = mock(Instance.class);
        when(reference.get()).thenReturn(ec2);
        manager.ec2 = reference;
        SecurityGroup own = caller.groups().getFirst();
        own.setIpPermissionsEgress(List.of(clients));
        manager.register(caller, helper(0), Map.of());
        manager.register(peer(1, OTHER_ACCOUNT, "sg-b"), helper(1), Map.of());
        String verdict = "ct original ip daddr { 10.0.1.21 } ct original proto-dst 443 counter ";
        assertTrue(installed.get(helper(0)).contains(verdict + "accept"), installed.get(helper(0)));
        assertFalse(installed.get(helper(1)).contains("10.0.1.21"), "Another VPC has no endpoint");

        group.setIpPermissions(List.of());
        manager.refreshServiceEndpoints(caller.vpcId());

        assertTrue(installed.get(helper(0)).contains(verdict + "drop"), installed.get(helper(0)));
    }

    /** Catches: a rule change with the groups of before its wait, which closes a namespace that has a newer one. */
    @Test
    void aRuleChangeKnowsTheGroupOfANamespaceThatRegisteredWhileItWaited() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint second = peer(1, ACCOUNT, "sg-new");
        manager.register(first, helper(0), Map.of());
        Map<String, SecurityGroup> groups = new ConcurrentHashMap<>();
        first.groups().forEach(group -> groups.put(group.getGroupId(), group));
        CompletableFuture<Void> change;
        // A pass holds this monitor to its end.
        synchronized (manager) {
            change = CompletableFuture.runAsync(() -> manager.refreshPolicies(ACCOUNT, REGION, () ->
                    new SecurityGroupFirewallManager.Rules(Map.copyOf(groups), Map.of())));
            assertThrows(TimeoutException.class, () -> change.get(200, TimeUnit.MILLISECONDS));
            second.groups().forEach(group -> groups.put(group.getGroupId(), group));
            manager.register(second, helper(1), Map.of());
        }

        change.get(10, TimeUnit.SECONDS);

        assertFalse(manager.enforcesAny(ACCOUNT, REGION, Set.of("sg-none")), "Every policy is settled");
    }

    /** Catches: an endpoint of a VPC in which nothing runs that waits for the policies of others and fails with them. */
    @Test
    void anInterfaceEndpointOfAnEmptyVpcWaitsForNoPass() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint caller = endpoint(0);
        manager.register(caller, helper(0), Map.of());
        CompletableFuture<Void> itsVpc;
        // A pass holds this monitor to its end.
        synchronized (manager) {
            CompletableFuture.runAsync(() -> manager.refreshServiceEndpoints("vpc-empty")).get(10, TimeUnit.SECONDS);
            itsVpc = CompletableFuture.runAsync(() -> manager.refreshServiceEndpoints(caller.vpcId()));
            assertThrows(TimeoutException.class, () -> itsVpc.get(200, TimeUnit.MILLISECONDS));
        }
        itsVpc.get(10, TimeUnit.SECONDS);
    }

    @Test
    void afterAFailedPassAnyGroupsChangeRunsOneAgainUntilOneSucceeds() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint other = peer(1, OTHER_ACCOUNT, "sg-b");
        manager.register(first, helper(0), Map.of());
        manager.register(other, helper(1), Map.of());
        SecurityGroup group = first.groups().getFirst();
        group.setIpPermissions(List.of());
        failNextInstall.add(helper(0));

        assertThrows(IllegalStateException.class, () -> manager.refreshPolicies(ACCOUNT, REGION,
                Map.of(group.getGroupId(), group), Map.of()));
        assertTrue(manager.enforcesAny(OTHER_ACCOUNT, "eu-west-1", Set.of("sg-unused")),
                "every helper is quarantined, so the next rule change of any group must restore them");

        manager.refreshPolicies(OTHER_ACCOUNT, "eu-west-1", Map.of(), Map.of());
        List<SecurityGroupNftCompiler.Endpoint> peers = List.of(first, other);
        for (int index = 0; index < peers.size(); index++) {
            assertEquals(canonical(SecurityGroupNftCompiler.compile(peers.get(index), peers, Map.of(), List.of(), false)),
                    canonical(installed.get(helper(index))));
        }
        assertFalse(manager.enforcesAny(OTHER_ACCOUNT, "eu-west-1", Set.of("sg-unused")));
    }

    /** Docker answers for no helper, so the pass ends before it writes a policy: the namespace keeps the revoked rule. */
    @Test
    void afterAPassThatFailedBeforeItWroteAnyPolicyAnyGroupsChangeRunsOneAgain() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint endpoint = endpoint(0);
        manager.register(endpoint, helper(0), Map.of());
        List<String> before = canonical(installed.get(helper(0)));
        SecurityGroup group = endpoint.groups().getFirst();
        group.setIpPermissions(List.of());
        beforeList = helpers -> {
            throw new IllegalStateException("Docker did not answer");
        };

        assertThrows(IllegalStateException.class, () -> manager.refreshPolicies(ACCOUNT, REGION,
                Map.of(group.getGroupId(), group), Map.of()));
        beforeList = helpers -> { };
        assertEquals(before, canonical(installed.get(helper(0))), "the old rule still stands");
        assertTrue(manager.enforcesAny(OTHER_ACCOUNT, "eu-west-1", Set.of("sg-unused")));

        manager.refreshPolicies(OTHER_ACCOUNT, "eu-west-1", Map.of(), Map.of());
        assertEquals(canonical(SecurityGroupNftCompiler.compile(endpoint, List.of(endpoint), Map.of(), List.of(), false)),
                canonical(installed.get(helper(0))));
        assertFalse(manager.enforcesAny(OTHER_ACCOUNT, "eu-west-1", Set.of("sg-unused")));
    }

    private SecurityGroupNftCompiler.Endpoint peer(int index, String account, String groupId) {
        SecurityGroupNftCompiler.Endpoint original = endpoint(index);
        SecurityGroup group = original.groups().getFirst();
        group.setOwnerId(account);
        group.setGroupId(groupId);
        return new SecurityGroupNftCompiler.Endpoint(account, REGION, original.vpcId(), original.eniId(),
                original.logicalAddress(), original.transportAddress(), Set.of(groupId), List.of(group));
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
