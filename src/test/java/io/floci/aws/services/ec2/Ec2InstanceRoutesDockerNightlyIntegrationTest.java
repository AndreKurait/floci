package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VpcRoutes#script} run by {@link SecurityGroupFirewallManager#runInNamespace} in a real network
 * namespace: an instance's own, as without security group enforcement, and a firewall helper's, as with it.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class Ec2InstanceRoutesDockerNightlyIntegrationTest {

    /** Where the namespace reaches "Floci" in these tests: an address none of the first routes covers. */
    private static final List<String> FLOCI = List.of("192.0.2.200");

    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    @BeforeEach
    void requireLinuxDocker() {
        DockerAvailability.assumeLinuxDocker(docker);
    }

    @Test
    void routesAreProgrammedIntoAnInstancesOwnNamespaceAndReconciled() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String network = null;
        String guest = null;
        String target = null;
        try {
            docker.createNetworkCmd().withName("floci-routes-" + suffix).exec();
            network = "floci-routes-" + suffix;
            guest = sleeper("floci-routes-guest-" + suffix, network);
            target = sleeper("floci-routes-target-" + suffix, network);

            assertRoutesProgrammedAndReconciled(guest, address(target, network));
        } finally {
            remove(guest);
            remove(target);
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    /**
     * A container's hosts file and resolver file are its own to write, and the route script's to read. The addresses
     * Floci guards don't come from them: an entry for a Floci name keeps no route out, and a name taken out of them
     * removes none.
     */
    @Test
    void whatAnInstanceWritesInItsOwnFilesDecidesNoRoute() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String network = null;
        String guest = null;
        String target = null;
        try {
            docker.createNetworkCmd().withName("floci-routes-" + suffix).exec();
            network = "floci-routes-" + suffix;
            guest = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                    .withName("floci-routes-guest-" + suffix)
                    .withNetworkMode(network)
                    .withExtraHost("floci.test", "192.0.2.200")
                    .withHostDockerInternalOnLinux()
                    .withEntrypoint(List.of("sleep"))
                    .withCmd(List.of("600"))
                    .build()).containerId();
            target = sleeper("floci-routes-target-" + suffix, network);
            String gateway = address(target, network);
            List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.99.0.0/16", gateway, "i-target"));
            List<String> dockerHost = addressesInHostsFile(guest, "host.docker.internal");
            assertEquals(1, dockerHost.size());

            inGuest(guest, "echo '10.99.0.1 floci.test host.docker.internal' > /etc/hosts");
            assertEquals(List.of("10.99.0.1"), addressesInHostsFile(guest, "floci.test"));
            assertEquals(List.of("192.0.2.200"), firewall.addressesOf("floci.test", guest, null));
            assertEquals(dockerHost, firewall.addressesOf("host.docker.internal", guest, null));
            assertRoutes(guest, due, "10.99.0.0/16 via " + gateway + " dev eth0");

            inGuest(guest, "echo '127.0.0.1 localhost' > /etc/hosts; echo 'nameserver 127.0.0.2' > /etc/resolv.conf");
            assertRoutes(guest, due, "10.99.0.0/16 via " + gateway + " dev eth0");
            assertEquals(List.of(), firewall.addressesOf("nothing.invalid", guest, null));
        } finally {
            remove(guest);
            remove(target);
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    private void assertRoutes(String guest, List<VpcRoutes.Entry> due, String expected) {
        ContainerExec.Result programmed = firewall.runInNamespace(guest,
                VpcRoutes.script(due, firewall.addressesOf("floci.test", guest, null)), 60);
        assertEquals(0, programmed.exitCode(), programmed.summary());
        assertEquals(expected, flociRoutes(guest));
    }

    private List<String> addressesInHostsFile(String guest, String name) {
        return inGuest(guest, "awk '/" + name + "/ {print $1}' /etc/hosts").lines().toList();
    }

    private String inGuest(String guest, String script) {
        ContainerExec.Result result = ContainerExec.run(docker, guest, new String[]{"sh", "-c", script}, 30);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().trim();
    }

    @Test
    void routesAreProgrammedIntoAFirewallHelpersNamespace() {
        Assumptions.assumeTrue(firewall.enabled());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String network = null;
        SecurityGroupFirewallManager.Namespace namespace = null;
        String target = null;
        try {
            docker.createNetworkCmd().withName("floci-routes-" + suffix).exec();
            network = "floci-routes-" + suffix;
            namespace = firewall.createNamespace("ec2", "routes-" + suffix, "000000000000", "us-east-1",
                    Optional.of(network), Map.of());
            target = sleeper("floci-routes-target-" + suffix, network);

            assertRoutesProgrammedAndReconciled(namespace.helperId(), address(target, network));
        } finally {
            remove(target);
            if (namespace != null) {
                firewall.removeProtectedNamespaceStrict("routes-" + suffix);
            }
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    /**
     * A route through {@code gateway} is programmed with Floci's protocol; a later run without it deletes it, and
     * leaves a route the guest added itself, even to a destination Floci is then asked to route. A route covering
     * where the namespace reaches Floci, or its default gateway, is left out, and a Floci name that doesn't resolve
     * there fails the run closed. A route without a gateway is set as a blackhole and deleted like the others.
     */
    private void assertRoutesProgrammedAndReconciled(String namespaceOwner, String gateway) {
        ContainerExec.Result programmed = firewall.runInNamespace(namespaceOwner,
                VpcRoutes.script(List.of(new VpcRoutes.Entry("10.99.0.0/16", gateway, "i-target"),
                        new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target")), FLOCI), 60);
        assertEquals(0, programmed.exitCode(), programmed.summary());
        assertEquals("10.99.0.0/16 via " + gateway + " dev eth0\n192.0.2.7 via " + gateway + " dev eth0",
                flociRoutes(namespaceOwner));

        ContainerExec.Result guestsOwn = firewall.runInNamespace(namespaceOwner,
                "ip route add 10.98.0.0/16 via " + gateway, 30);
        assertEquals(0, guestsOwn.exitCode(), guestsOwn.summary());

        ContainerExec.Result reconciled = firewall.runInNamespace(namespaceOwner,
                VpcRoutes.script(List.of(new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target")), FLOCI), 60);
        assertEquals(0, reconciled.exitCode(), reconciled.summary());
        assertEquals("192.0.2.7 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));
        assertEquals("10.98.0.0/16 via " + gateway + " dev eth0",
                firewall.runInNamespace(namespaceOwner, "ip -4 route show 10.98.0.0/16", 30).stdout().trim());

        // A destination the guest routes itself is kept as the guest set it, and reported.
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.98.0.0/16", gateway, "i-target"),
                new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target"));
        ContainerExec.Result kept = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(due, FLOCI), 60);
        assertEquals(0, kept.exitCode(), kept.summary());
        // Its stdout and stderr lines, in either order.
        assertEquals(Stream.of("kept the route to 10.98.0.0/16 that is not Floci's", "set the route to 192.0.2.7/32")
                .sorted().toList(), kept.stdout().trim().lines().sorted().toList());
        assertEquals(List.of(due.get(1)), VpcRoutes.setBy(due, kept.stdout()));
        assertEquals("192.0.2.7 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));

        // A route whose target can't take the traffic is a blackhole, and goes like the others once it is not due.
        ContainerExec.Result blackholed = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(List.of(
                new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target"),
                new VpcRoutes.Entry("10.96.0.0/16", null, "i-stopped")), FLOCI), 60);
        assertEquals(0, blackholed.exitCode(), blackholed.summary());
        assertEquals("blackhole 10.96.0.0/16\n192.0.2.7 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));
        ContainerExec.Result unblackholed = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(List.of(
                new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target")), FLOCI), 60);
        assertEquals(0, unblackholed.exitCode(), unblackholed.summary());
        assertEquals("192.0.2.7 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));

        // Routes covering where the namespace reaches Floci, or its default gateway, are left out; a name that doesn't
        // resolve fails closed, and Floci's routes go.
        String defaultGateway = firewall.runInNamespace(namespaceOwner,
                "ip -4 route show default | awk '{print $3}'", 30).stdout().trim();
        ContainerExec.Result guarded = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(List.of(
                new VpcRoutes.Entry("192.0.2.0/24", gateway, "i-target"),
                new VpcRoutes.Entry(defaultGateway + "/32", gateway, "i-target"),
                new VpcRoutes.Entry("10.99.0.0/16", gateway, "i-target")), FLOCI), 60);
        assertEquals(0, guarded.exitCode(), guarded.summary());
        assertEquals(Stream.of("left out the route to 192.0.2.0/24: it covers an address the namespace reaches Floci at",
                "left out the route to " + defaultGateway + "/32: it covers an address the namespace reaches Floci at",
                "set the route to 10.99.0.0/16").sorted().toList(),
                guarded.stdout().trim().lines().sorted().toList());
        assertEquals("10.99.0.0/16 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));

        // A blackhole inside the namespace's own network is set around the default gateway: nothing else in it answers.
        List<VpcRoutes.Entry> firstAddresses = List.of(new VpcRoutes.Entry(
                Cidr4.parse(defaultGateway + "/29").orElseThrow().toString(), null, null));
        ContainerExec.Result around = firewall.runInNamespace(namespaceOwner,
                VpcRoutes.script(firstAddresses, FLOCI), 60);
        assertEquals(0, around.exitCode(), around.summary());
        assertEquals(firstAddresses, VpcRoutes.setBy(firstAddresses, around.stdout()), around.summary());
        assertEquals(0, firewall.runInNamespace(namespaceOwner, "ip -4 route get " + defaultGateway, 30).exitCode());
        ContainerExec.Result dropped = firewall.runInNamespace(namespaceOwner, "ip -4 route get " + gateway, 30);
        assertNotEquals(0, dropped.exitCode(), dropped.summary());

        // The first route through a router whose address that blackhole covers is set, and the router is answered again.
        // Its device takes what the network's own does, less an IP header, whatever the kernel could tell of the route.
        assertEquals(0, firewall.runInNamespace(namespaceOwner, "ip link set dev eth0 mtu 1400", 30).exitCode());
        List<VpcRoutes.Entry> routed = List.of(firstAddresses.get(0),
                new VpcRoutes.Entry("10.97.0.0/16", gateway, null, true));
        ContainerExec.Result tunnelled = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(routed, FLOCI), 60);
        assertEquals(0, tunnelled.exitCode(), tunnelled.summary());
        assertEquals(routed, VpcRoutes.setBy(routed, tunnelled.stdout()), tunnelled.summary());
        String peer = firewall.runInNamespace(namespaceOwner, "ip -4 route get 10.97.0.1", 30).stdout();
        assertTrue(peer.contains("dev " + VpcRoutes.tunnelDevice(gateway) + " "), peer);
        String device = firewall.runInNamespace(namespaceOwner, "ip link show dev " + VpcRoutes.tunnelDevice(gateway), 30)
                .stdout();
        assertTrue(device.contains(" mtu 1380 "), device);
        assertEquals(0, firewall.runInNamespace(namespaceOwner, "ip -4 route get " + gateway, 30).exitCode());

        // A more specific route keeps its range, on a second run as well, when its own gateway is in the blackhole.
        String inner = defaultGateway.substring(0, defaultGateway.lastIndexOf('.'));
        List<VpcRoutes.Entry> nested = List.of(firstAddresses.get(0),
                new VpcRoutes.Entry(inner + ".4/30", gateway, "i-target"));
        for (int i = 0; i < 2; i++) {
            ContainerExec.Result both = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(nested, FLOCI), 60);
            assertEquals(0, both.exitCode(), both.summary());
            assertEquals(nested, VpcRoutes.setBy(nested, both.stdout()), both.summary());
            String through = firewall.runInNamespace(namespaceOwner, "ip -4 route get " + inner + ".6", 30).stdout();
            assertTrue(through.contains("via " + gateway + " "), through);
            assertNotEquals(0, firewall.runInNamespace(namespaceOwner, "ip -4 route get " + gateway, 30).exitCode());
        }

        // Failing closed drops the routes through a gateway, keeps the blackholes, which only drop traffic, and sets
        // no new one, which unchecked could cover Floci's addresses.
        ContainerExec.Result blackholeSet = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(List.of(
                new VpcRoutes.Entry("10.99.0.0/16", gateway, "i-target"),
                new VpcRoutes.Entry("10.95.0.0/16", null, "i-stopped")), FLOCI), 60);
        assertEquals(0, blackholeSet.exitCode(), blackholeSet.summary());
        ContainerExec.Result unresolved = firewall.runInNamespace(namespaceOwner, VpcRoutes.script(List.of(
                new VpcRoutes.Entry("10.99.0.0/16", gateway, "i-target"),
                new VpcRoutes.Entry("10.95.0.0/16", null, "i-stopped"),
                new VpcRoutes.Entry("10.94.0.0/16", null, "i-stopped")), List.of("nothing.invalid")), 60);
        assertEquals(3, unresolved.exitCode(), unresolved.summary());
        assertEquals("blackhole 10.95.0.0/16", flociRoutes(namespaceOwner));
    }

    private String flociRoutes(String namespaceOwner) {
        ContainerExec.Result routes = firewall.runInNamespace(namespaceOwner,
                "ip -4 route show proto " + VpcRoutes.ROUTE_PROTOCOL, 30);
        assertEquals(0, routes.exitCode(), routes.summary());
        return routes.stdout().trim().replaceAll(" +\n", "\n").replaceAll(" +$", "");
    }

    private String sleeper(String name, String network) {
        return lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName(name)
                .withNetworkMode(network)
                .withEntrypoint(List.of("sleep"))
                .withCmd(List.of("600"))
                .build()).containerId();
    }

    private String address(String container, String network) {
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get(network)
                .getIpAddress();
    }

    private void remove(String container) {
        if (container != null) {
            lifecycle.removeIfExists(container);
        }
    }
}
