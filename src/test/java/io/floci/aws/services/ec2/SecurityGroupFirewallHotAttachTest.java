package io.floci.aws.services.ec2;

import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Isolated address spaces with hot attach: a customer interface attached to an instance is enforced with its
 * own security groups on its own device of the instance's protected namespace, and its VPC's peers admit it.
 */
class SecurityGroupFirewallHotAttachTest extends SecurityGroupFirewallPeerFixture {

    private static final String HOME = "111111111111";
    private static final String CUSTOMER = "222222222222";
    private static final String REGION = "us-east-1";

    private static SecurityGroup group(String id, String vpc, String owner) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(id);
        group.setVpcId(vpc);
        group.setOwnerId(owner);
        IpPermission members = new IpPermission();
        members.setIpProtocol("-1");
        UserIdGroupPair self = new UserIdGroupPair();
        self.setGroupId(id);
        members.setUserIdGroupPairs(List.of(self));
        group.setIpPermissions(List.of(members));
        IpPermission egress = new IpPermission();
        egress.setIpProtocol("-1");
        egress.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
        group.setIpPermissionsEgress(List.of(egress));
        return group;
    }

    private final SecurityGroup homeGroup = group("sg-0home", "vpc-0home", HOME);
    private final SecurityGroup customerGroup = group("sg-0customer", "vpc-0customer", CUSTOMER);

    private EmulatorConfig config(boolean hotAttach) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().hotAttachAcrossAddressSpaces()).thenReturn(hotAttach);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        return config;
    }

    private SecurityGroupFirewallManager manager(EmulatorConfig config) {
        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        when(dns.getServerIp()).thenReturn(Optional.empty());
        return new SecurityGroupFirewallManager(docker(), mock(ContainerBuilder.class), lifecycle, config, dns,
                new PolicyWriterJournal(config));
    }

    private void register(SecurityGroupFirewallManager manager, EmulatorConfig config,
                          SecurityGroupNftCompiler.Endpoint endpoint, String helper) {
        containerNetworks.put(helper, Map.of(VpcNetworkManager.nativeNetworkName(config, endpoint.accountId(),
                endpoint.region(), endpoint.vpcId()), new ContainerNetwork()));
        freshHelper(helper);
        manager.register(endpoint, helper, Map.of());
    }

    private SecurityGroupNftCompiler.Endpoint primary() {
        return new SecurityGroupNftCompiler.Endpoint(HOME, REGION, "vpc-0home", "eni-0primary", "10.1.0.10",
                "172.18.0.2", Set.of("sg-0home"), List.of(homeGroup), Set.of("10.1.0.10"));
    }

    private SecurityGroupNftCompiler.Endpoint client() {
        return new SecurityGroupNftCompiler.Endpoint(CUSTOMER, REGION, "vpc-0customer", "eni-0client",
                "172.31.5.20", "172.18.0.3", Set.of("sg-0customer"), List.of(customerGroup), Set.of("172.31.5.20"));
    }

    private SecurityGroupNftCompiler.Endpoint attached(String vpc) {
        return attached(CUSTOMER, vpc);
    }

    private SecurityGroupNftCompiler.Endpoint attached(String account, String vpc) {
        return new SecurityGroupNftCompiler.Endpoint(account, REGION, vpc, "eni-0attached", "172.31.5.9",
                "172.31.5.9", Set.of("sg-0customer"), List.of(customerGroup), List.of(), false,
                Set.of("172.31.5.9"), List.of(), Map.of());
    }

    private static List<String> withoutAttachment(String script) {
        return script.lines().filter(line -> !line.contains("attached_") && !line.contains("\"eth2\"")
                && !line.contains("172.31.5.9")).toList();
    }

    @Test
    void anAttachedInterfacesGroupsAreEnforcedUntilItsDeviceIsDetached() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-a");
        assertFalse(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0customer")));

        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
        assertTrue(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0customer")));
        assertFalse(manager.enforcesAny(HOME, REGION, Set.of("sg-0customer")));

        manager.detachDevice("eni-0primary", "eni-0attached");
        assertFalse(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0customer")));
    }

    /** A change by an account that has a record of the interface as well, but not the one it was attached from. */
    @Test
    void anotherAccountsChangeLeavesAnAttachedInterfaceAsItIs() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        register(manager, config, client(), "helper-1");
        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
        Map<String, String> before = Map.copyOf(installed);
        SecurityGroup others = new SecurityGroup();
        others.setGroupId("sg-0others");
        Map<String, SecurityGroup> groups = Map.of("sg-0others", others);

        for (String eni : List.of("eni-0attached", "eni-0primary")) {
            manager.updateGroups("333333333333", eni, Set.of("sg-0others"), groups, Map.of());
            manager.updateGroups("333333333333", eni, Set.of("sg-0absent"), groups, Map.of());
            manager.updateIpv6Addresses("333333333333", eni, List.of("2001:db8::30"));
        }
        manager.reconcileAll();
        assertEquals(before, installed);
        assertFalse(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0others")));

        manager.updateIpv6Addresses(CUSTOMER, "eni-0attached", List.of("2001:db8::30"));
        assertNotEquals(before, installed);
        manager.updateGroups(CUSTOMER, "eni-0attached", Set.of("sg-0others"), groups, Map.of());
        assertTrue(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0others")));
    }

    @Test
    void attachedIpv6UpdateRollsBackFailureAndPreservesDevice() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        register(manager, config, client(), "helper-1");
        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
        Map<String, String> before = Map.copyOf(installed);
        failNextInstall.add("helper-0");

        assertThrows(IllegalStateException.class,
                () -> manager.updateIpv6Addresses("eni-0attached", List.of("2001:db8::30")));
        manager.reconcileAll();
        assertEquals(before, installed);

        manager.updateIpv6Addresses("eni-0attached", List.of("2001:db8::30"));
        assertEquals(Optional.of("eth2"), manager.attachedDevice("eni-0primary", "eni-0attached"));
        Map<String, String> changed = Map.copyOf(installed);
        manager.reconcileAll();
        assertEquals(changed, installed);
        manager.updateIpv6Addresses("eni-0attached", List.of());
        assertEquals(before, installed);
    }

    @Test
    void anAttachedInterfaceGetsItsOwnGroupsOnItsOwnDeviceAndItsVpcPeersAdmitIt() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        register(manager, config, client(), "helper-1");
        // The client changes no verdict of the primary interface, so only a full write names it there.
        manager.reconcileAll();
        String before = installed.get("helper-0");
        assertFalse(installed.get("helper-1").contains("172.31.5.9"));

        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());

        String namespace = installed.get("helper-0");
        assertTrue(namespace.contains("add rule inet floci_sg ingress iifname \"eth2\" jump attached_eni_0attached_ingress\n"
                + "add rule inet floci_sg ingress iifname \"eth2\" drop\n"), namespace);
        assertTrue(namespace.contains("add rule inet floci_sg attached_eni_0attached_ingress ip saddr 172.31.5.20 accept"));
        assertTrue(namespace.contains("add rule inet floci_sg attached_eni_0attached_egress ip daddr 172.31.5.20 accept"));
        // The primary interface's rules are the same, apart from the new peer's own drops.
        assertEquals(before.lines().toList(), withoutAttachment(namespace));
        assertTrue(installed.get("helper-1").contains("add rule inet floci_sg ingress ip saddr 172.31.5.9 accept"));
        assertEquals(Optional.of("eth2"), manager.attachedDevice("eni-0primary", "eni-0attached"));
        assertEquals(List.of(), violations);

        int beforeDetach = installs.size();
        manager.detachDevice("eni-0primary", "eni-0attached");

        String detached = installed.get("helper-0");
        assertFalse(detached.contains("jump attached_"), detached);
        // The first install after the detach flushes the device's chains; later ones no longer name them.
        assertTrue(List.copyOf(installs).subList(beforeDetach, installs.size()).stream()
                .filter(install -> "helper-0".equals(install[0])).findFirst().orElseThrow()[1]
                .contains("flush chain inet floci_sg attached_eni_0attached_ingress\n"
                        + "flush chain inet floci_sg attached_eni_0attached_egress\n"
                        + "add chain inet floci_sg attached_eni_0attached_fwd_ingress\n"
                        + "add chain inet floci_sg attached_eni_0attached_fwd_egress\n"
                        + "flush chain inet floci_sg attached_eni_0attached_fwd_ingress\n"
                        + "flush chain inet floci_sg attached_eni_0attached_fwd_egress\n"));
        assertFalse(installed.get("helper-1").contains("172.31.5.9"));
        assertEquals(Optional.empty(), manager.attachedDevice("eni-0primary", "eni-0attached"));
    }

    /** Catches: a namespace of no concern that is written for each attachment, so that hundreds of them delay it. */
    @Test
    void attachingAndDetachingWriteOnlyTheNamespacesTheDeviceConcerns() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        register(manager, config, client(), "helper-1");
        register(manager, config, new SecurityGroupNftCompiler.Endpoint(HOME, REGION, "vpc-0elsewhere", "eni-0elsewhere",
                "10.9.0.10", "172.18.0.4", Set.of("sg-0elsewhere"),
                List.of(group("sg-0elsewhere", "vpc-0elsewhere", HOME)), Set.of("10.9.0.10")), "helper-2");
        installs.clear();

        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());

        assertEquals(Set.of("helper-0", "helper-1"), helpersWritten());
        assertTrue(installed.get("helper-0").contains("jump attached_eni_0attached_ingress"));
        assertTrue(installed.get("helper-1").contains("ip saddr 172.31.5.9 accept"));
        installs.clear();

        manager.detachDevice("eni-0primary", "eni-0attached");

        assertEquals(Set.of("helper-0", "helper-1"), helpersWritten());
        assertFalse(installed.get("helper-0").contains("jump attached_"));
        assertFalse(installed.get("helper-1").contains("172.31.5.9"));
        assertEquals(List.of(), violations);
    }

    private Set<String> helpersWritten() {
        return List.copyOf(installs).stream().map(install -> install[0]).collect(Collectors.toSet());
    }

    @Test
    void aRuleChangeReachesTheNamespaceThatHoldsTheGroupOnlyOnAnAttachedDevice() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
        IpPermission added = new IpPermission();
        added.setIpProtocol("-1");
        added.setIpRanges(List.of(new IpRange("203.0.113.0/24")));
        customerGroup.setIpPermissions(List.of(added));

        manager.refreshRules(CUSTOMER, REGION, Set.of("sg-0customer"), () -> new SecurityGroupFirewallManager.Rules(
                Map.of("sg-0customer", customerGroup), Map.of()));

        assertTrue(installed.get("helper-0").contains("203.0.113.0/24"), installed.get("helper-0"));
    }

    /**
     * A rule change asks who enforces the group once its rules are stored. A device that waits for its policy does, or
     * the change would be over before that policy, which was given what the old rules name.
     */
    @Test
    void aRuleChangedWhileADeviceWaitsForItsPolicyIsInForceOnIt() throws Exception {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        AtomicReference<Thread> opening = new AtomicReference<>();
        CountDownLatch writing = new CountDownLatch(1);
        beforeInstall = (helper, script) -> writing.countDown();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> opened;
            synchronized (manager) {
                opened = workers.submit(() -> {
                    opening.set(Thread.currentThread());
                    manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
                });
                awaitBlockedOrDone(opening, opened);
                customerGroup.setIpPermissions(List.of(fromPrefixList()));
                assertTrue(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0customer")));
            }
            // The device has the monitor before the change asks for it. The next test has the other order.
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            Future<?> changed = workers.submit(() -> manager.refreshRules(CUSTOMER, REGION, Set.of("sg-0customer"),
                    this::changedRules));
            opened.get(5, TimeUnit.SECONDS);
            changed.get(5, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }

        assertTrue(installed.get("helper-0").contains("203.0.113.0/24"), installed.get("helper-0"));
        assertEquals(List.of(), violations);
        manager.detachDevice("eni-0primary", "eni-0attached");
        assertFalse(manager.enforcesAny(CUSTOMER, REGION, Set.of("sg-0customer")));
    }

    /** The refresh of the change ends before the device is let in, so it does not find the device. */
    @Test
    void aDeviceThatWaitedEnforcesTheRangesOfAPrefixListItsRulesNameByThen() throws Exception {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.policyPrefixLists(CUSTOMER, REGION, List.of(customerGroup)))
                .thenAnswer(invocation -> changedRules().prefixLists());
        @SuppressWarnings("unchecked")
        Instance<Ec2Service> reference = mock(Instance.class);
        when(reference.get()).thenReturn(ec2);
        manager.ec2 = reference;
        register(manager, config, primary(), "helper-0");
        AtomicReference<Thread> opening = new AtomicReference<>();
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            Future<?> opened;
            synchronized (manager) {
                opened = workers.submit(() -> {
                    opening.set(Thread.currentThread());
                    manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
                });
                awaitBlockedOrDone(opening, opened);
                customerGroup.setIpPermissions(List.of(fromPrefixList()));
                manager.refreshRulesAlone(CUSTOMER, REGION, Set.of("sg-0customer"), this::changedRules);
                assertFalse(opened.isDone());
            }
            opened.get(5, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }

        assertTrue(installed.get("helper-0").contains("203.0.113.0/24"), installed.get("helper-0"));
        assertEquals(List.of(), violations);
    }

    private static IpPermission fromPrefixList() {
        IpPermission added = new IpPermission();
        added.setIpProtocol("-1");
        added.setPrefixListIds(List.of(new PrefixListId("pl-0new", null)));
        return added;
    }

    private SecurityGroupFirewallManager.Rules changedRules() {
        return new SecurityGroupFirewallManager.Rules(Map.of("sg-0customer", customerGroup),
                Map.of("pl-0new", List.of("203.0.113.0/24")));
    }

    /** Catches: a deleted group of an attached interface that keeps the change from every other namespace. */
    @Test
    void aDeletedGroupOfAnAttachedInterfaceClosesOnlyTheNamespaceThatHoldsItsDevice() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        register(manager, config, client(), "helper-1");
        SecurityGroup deleted = group("sg-0deleted", "vpc-0customer", CUSTOMER);
        manager.attachDevice("eni-0primary", attached("vpc-0customer").withPolicy(Set.of("sg-0deleted"),
                List.of(deleted)), "eth2", Map.of());
        customerGroup.setIpPermissions(List.of());

        manager.refreshPolicies(CUSTOMER, REGION, Map.of("sg-0customer", customerGroup), Map.of());

        assertEquals(SecurityGroupNftCompiler.quarantineRuleset(), installed.get("helper-0"));
        String changed = installed.get("helper-1");
        assertTrue(changed.contains("add rule inet floci_sg egress"), changed);
        assertFalse(changed.contains("add rule inet floci_sg ingress ip saddr 172.31.5.20 accept"), changed);

        manager.detachDevice("eni-0primary", "eni-0attached");

        String opened = installed.get("helper-0");
        assertTrue(opened.contains("add rule inet floci_sg egress"), opened);
        assertFalse(opened.contains("jump attached_"), opened);
        assertEquals(List.of(), violations);
    }

    @Test
    void withTheSettingOffNothingIsAttachedAndNoPolicyChanges() {
        EmulatorConfig config = config(false);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        String before = installed.get("helper-0");
        int installs = this.installs.size();

        assertThrows(IllegalStateException.class,
                () -> manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of()));

        assertEquals(before, installed.get("helper-0"));
        assertEquals(installs, this.installs.size());
    }

    @Test
    void anAttachedInterfaceNeedsAProtectedPrimaryAnotherVpcAndAFreeDevice() {
        EmulatorConfig config = config(true);
        SecurityGroupFirewallManager manager = manager(config);
        register(manager, config, primary(), "helper-0");
        assertThrows(IllegalStateException.class,
                () -> manager.attachDevice("eni-0unknown", attached("vpc-0customer"), "eth2", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> manager.attachDevice("eni-0primary", attached(HOME, "vpc-0home"), "eth2", Map.of()));
        manager.attachDevice("eni-0primary", attached("vpc-0customer"), "eth2", Map.of());
        SecurityGroupNftCompiler.Endpoint second = new SecurityGroupNftCompiler.Endpoint(CUSTOMER, REGION,
                "vpc-0other", "eni-0second", "172.30.5.9", "172.30.5.9", Set.of("sg-0customer"),
                List.of(customerGroup), List.of(), false, Set.of("172.30.5.9"), List.of(), Map.of());
        assertThrows(IllegalStateException.class,
                () -> manager.attachDevice("eni-0primary", second, "eth2", Map.of()));
    }
}
