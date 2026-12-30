package io.floci.aws.services.ec2;

import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.ClosedDevices;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The device of an attached interface while no policy names it: from before Docker adds it until its own policy is
 * installed, after a restart of Floci until it is restored, and from its detach until it is gone. The primary
 * interface's groups let everything in and out, by any device their rules hold for.
 */
class SecurityGroupUnnamedDeviceTest extends SecurityGroupFirewallPeerFixture {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String HELPER = "helper-0";
    private static final String PRIMARY = "eni-0primary";
    private static final List<String> CHAINS = List.of("ingress", "egress", "forward_in", "forward_out");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final VpcRoutingManager routing = mock(VpcRoutingManager.class);
    private final Map<String, ContainerNetwork> networks = new TreeMap<>();
    private final Map<String, String> devices = new TreeMap<>();
    private SecurityGroupFirewallManager manager;

    @BeforeEach
    void aNamespaceWithTwoDevicesOfItsOwn() {
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().hotAttachAcrossAddressSpaces()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        connect("bridge", "eth0", "02:42:ac:12:00:02");
        connect(network("vpc-0home"), "eth1", "02:42:0a:01:00:0a");
        manager = manager(config, routing);
    }

    @Test
    void aDeviceIsClosedFromBeforeItIsAddedUntilItsPolicyNamesIt() {
        manager.register(primary(), HELPER, Map.of());
        assertOpen("eth3");

        manager.expectDevice(PRIMARY, "eni-0attached");

        assertClosed("eth3");
        assertOpen("eth0");
        assertOpen("eth1");
        connect(network("vpc-0customer"), "eth3", "0a:00:00:00:00:09");
        manager.reconcileAll();
        assertClosed("eth3");

        manager.attachDevice(PRIMARY, attached("eni-0attached", "vpc-0customer"), "eth3", Map.of());

        assertNamed("eth3");
        // Docker adds other devices to a running namespace, as for a public address.
        assertOpen("eth4");
        InOrder routes = inOrder(routing);
        routes.verify(routing).closeDevices(HELPER, new ClosedDevices(Set.of(), Set.of("eth0", "eth1")));
        routes.verify(routing).attachInterface(any(), any(), eq("eth3"), eq(ClosedDevices.NONE));
    }

    @Test
    void afterARestartTheFirstPolicyClosesWhatItDoesNotName() {
        // Docker reports the address it chose, not the interface's own that Floci gave the device.
        connect(network("vpc-0customer"), "eth3", "0a:00:00:00:00:09");
        networks.put(network("vpc-0customer"), new ContainerNetwork().withMacAddress("02:42:0a:02:00:09"));

        manager.register(primary(), HELPER, Map.of());

        String first = installs.getFirst()[1];
        CHAINS.forEach(chain -> assertEquals("drop", first(first, chain, "eth3"), chain));
        assertOpen("eth0");
        assertOpen("eth1");
        InOrder routes = inOrder(routing);
        routes.verify(routing).closeDevices(HELPER, new ClosedDevices(Set.of("eth3"), Set.of()));
        routes.verify(routing).register(any(), eq(HELPER), any());

        manager.attachDevice(PRIMARY, attached("eni-0attached", "vpc-0customer"), "eth3", Map.of());

        assertNamed("eth3");
        routes.verify(routing).attachInterface(any(), any(), eq("eth3"), eq(ClosedDevices.NONE));
    }

    @Test
    void aDetachedDeviceIsClosedUntilItIsGone() {
        manager.register(primary(), HELPER, Map.of());
        attach("eni-0attached", "vpc-0customer", "eth3", "0a:00:00:00:00:09");

        manager.detachDevice(PRIMARY, "eni-0attached");

        assertClosed("eth3");
        InOrder routes = inOrder(routing);
        routes.verify(routing).detachInterface(any(), eq("eni-0attached"), eq(new ClosedDevices(Set.of("eth3"), Set.of())));
        manager.settleDevices(PRIMARY, "eni-0attached");
        assertClosed("eth3");

        disconnect(network("vpc-0customer"), "eth3");
        manager.settleDevices(PRIMARY, "eni-0attached");

        // Docker gives the next device the free name.
        assertOpen("eth3");
        routes.verify(routing).closeDevices(HELPER, ClosedDevices.NONE);
    }

    /** Catches: a device that gets the routes of a gone interface, as Docker gives it the same name. */
    @Test
    void aDetachedDeviceLosesItsRoutesAlsoWhenThePolicyWithoutItIsRefused() {
        manager.register(primary(), HELPER, Map.of());
        attach("eni-0attached", "vpc-0customer", "eth3", "0a:00:00:00:00:09");
        beforeInstall = (helper, script) -> {
            // The policy that closes the namespace has none.
            if (script.contains("add rule")) {
                throw new IllegalStateException("refused");
            }
        };

        assertThrows(IllegalStateException.class, () -> manager.detachDevice(PRIMARY, "eni-0attached"));

        verify(routing).detachInterface(any(), eq("eni-0attached"),
                eq(new ClosedDevices(Set.of("eth3"), Set.of())));
        beforeInstall = (helper, script) -> { };
        manager.reconcileAll();
        assertClosed("eth3");
    }

    @Test
    void theFirstOfTwoAttachesDoesNotOpenTheOthersDevice() {
        manager.register(primary(), HELPER, Map.of());
        manager.expectDevice(PRIMARY, "eni-0attached");
        manager.expectDevice(PRIMARY, "eni-0second");
        connect(network("vpc-0customer"), "eth3", "0a:00:00:00:00:09");
        connect(network("vpc-0other"), "eth4", "0a:00:00:00:00:0a");

        manager.attachDevice(PRIMARY, attached("eni-0attached", "vpc-0customer"), "eth3", Map.of());

        assertNamed("eth3");
        assertClosed("eth4");

        manager.attachDevice(PRIMARY, attached("eni-0second", "vpc-0other"), "eth4", Map.of());

        assertNamed("eth3");
        assertNamed("eth4");
    }

    @Test
    void aDeviceWhosePolicyCannotBeInstalledStaysClosed() {
        doThrow(new IllegalStateException("no route")).when(routing).attachInterface(any(), any(), any(), any());
        manager.register(primary(), HELPER, Map.of());
        manager.expectDevice(PRIMARY, "eni-0attached");
        connect(network("vpc-0customer"), "eth3", "0a:00:00:00:00:09");

        assertThrows(IllegalStateException.class, () -> manager.attachDevice(PRIMARY,
                attached("eni-0attached", "vpc-0customer"), "eth3", Map.of()));
        manager.reconcileAll();

        assertClosed("eth3");
        manager.settleDevices(PRIMARY, "eni-0attached");
        assertClosed("eth3");
        assertOpen("eth4");
    }

    @Test
    void anExpectedDeviceNeedsAProtectedNamespace() {
        assertThrows(IllegalStateException.class, () -> manager.expectDevice(PRIMARY, "eni-0attached"));
    }

    private void attach(String eni, String vpc, String device, String address) {
        manager.expectDevice(PRIMARY, eni);
        connect(network(vpc), device, address);
        manager.attachDevice(PRIMARY, attached(eni, vpc), device, Map.of());
    }

    private void assertClosed(String device) {
        CHAINS.forEach(chain -> assertEquals("drop", first(installed.get(HELPER), chain, device), chain));
    }

    private void assertNamed(String device) {
        CHAINS.stream().map(chain -> first(installed.get(HELPER), chain, device)).filter(rule -> !rule.startsWith("ct state"))
                .forEach(rule -> assertTrue(rule.startsWith("jump attached_"), rule));
    }

    private void assertOpen(String device) {
        CHAINS.forEach(chain -> assertNotEquals("drop", first(installed.get(HELPER), chain, device), chain));
    }

    /** What the first rule of {@code chain} that holds for {@code device} does with a packet it matches. */
    private static String first(String policy, String chain, String device) {
        Pattern rule = Pattern.compile("add rule inet floci_sg " + chain + " (?:[io]ifname \"?(?<name>[\\w*]+)\"? "
                + "(?:[io]ifname != \\{ (?<open>[^}]*) } )?)?(?<verdict>.*)");
        return policy.lines().map(rule::matcher).filter(Matcher::matches)
                .filter(match -> match.group("name") == null || match.group("name").equals(device)
                        || match.group("name").equals("eth*") && device.startsWith("eth"))
                .filter(match -> match.group("open") == null || !match.group("open").contains("\"" + device + "\""))
                .findFirst().orElseThrow().group("verdict");
    }

    private void connect(String network, String device, String address) {
        networks.put(network, new ContainerNetwork().withMacAddress(address));
        devices.put(device, address);
        report();
    }

    private void disconnect(String network, String device) {
        networks.remove(network);
        devices.remove(device);
        report();
    }

    private void report() {
        containerNetworks.put(HELPER, networks);
        links.put(HELPER, devices.entrySet().stream().map(device -> "{\"ifname\":\"" + device.getKey()
                + "\",\"address\":\"" + device.getValue() + "\"}").collect(Collectors.joining(",",
                "[{\"ifname\":\"lo\",\"address\":\"00:00:00:00:00:00\"},", "]")));
    }

    private String network(String vpc) {
        return VpcNetworkManager.nativeNetworkName(config, ACCOUNT, REGION, vpc);
    }

    private SecurityGroupFirewallManager manager(EmulatorConfig config, VpcRoutingManager routing) {
        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        when(dns.getServerIp()).thenReturn(Optional.empty());
        SecurityGroupFirewallManager created = new SecurityGroupFirewallManager(docker(), mock(ContainerBuilder.class),
                lifecycle, config, dns, new PolicyWriterJournal(config));
        @SuppressWarnings("unchecked") Instance<VpcRoutingManager> instance = mock(Instance.class);
        when(instance.get()).thenReturn(routing);
        created.vpcRouting = instance;
        freshHelper(HELPER);
        return created;
    }

    private static SecurityGroupNftCompiler.Endpoint primary() {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc-0home", PRIMARY, "10.1.0.10",
                "172.18.0.2", Set.of("sg-0open"), List.of(open("vpc-0home")), Set.of("10.1.0.10"));
    }

    private static SecurityGroupNftCompiler.Endpoint attached(String eni, String vpc) {
        String address = eni.equals("eni-0second") ? "10.1.2.10" : "10.1.2.9";
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, vpc, eni, address, address, Set.of("sg-0open"),
                List.of(open(vpc)), List.of(), false, Set.of(address), List.of(), Map.of());
    }

    private static SecurityGroup open(String vpc) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-0open");
        group.setVpcId(vpc);
        group.setOwnerId(ACCOUNT);
        group.setIpPermissions(List.of(everything()));
        group.setIpPermissionsEgress(List.of(everything()));
        return group;
    }

    private static IpPermission everything() {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("-1");
        permission.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
        return permission;
    }
}
