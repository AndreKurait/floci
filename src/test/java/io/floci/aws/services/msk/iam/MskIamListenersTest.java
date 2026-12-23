package io.floci.aws.services.msk.iam;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.ServerCertificateRenewal;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Where the listeners bind. The addresses are this host's loopback ones, which stand for those on MSK's network. */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MskIamListenersTest {

    private static final String ARN = "arn:aws:kafka:us-east-1:000000000000:cluster/orders/abc-1";
    private static final String NETWORK = "floci-aws-backend-msk";
    private static final MskIamListeners.Cluster CLUSTER = new MskIamListeners.Cluster(ARN,
            List.of("b-1.orders.abc123.c1.kafka.us-east-1.amazonaws.com"),
            new MskIamListeners.Broker("127.0.0.1", 1));

    @TempDir
    Path directory;

    private final BackendNetworks backendNetworks = mock(BackendNetworks.class);
    private final ContainerDetector containerDetector = mock(ContainerDetector.class);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private MskIamListeners listeners;

    @BeforeEach
    void setUp() throws Exception {
        when(backendNetworks.network(eq("msk"), any())).thenReturn(NETWORK);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        listeners = new MskIamListeners(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(MskIamAccess.class),
                backendNetworks, containerDetector, lifecycleManager, new ServerCertificateRenewal(
                        FlociCertificateAuthority.loadOrCreate(directory), new CertificateGenerator(),
                        Clock.systemUTC())) {
            @Override
            boolean isAddressOfThisHost(String address) {
                return address.startsWith("127.");
            }
        };
    }

    @AfterEach
    void close() {
        listeners.closeAll();
    }

    // Catches: a listener on every interface, or on an address of another network than the brokers'.
    @Test
    void aFlociInAContainerListensOnItsAddressOnTheBrokersNetworkOnly() throws Exception {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        network("127.0.0.0/24", "127.0.0.9");
        when(backendNetworks.flociAddressOn(NETWORK)).thenReturn(Optional.of("127.0.0.2"));

        MskIamListeners.Target target = listeners.open(CLUSTER).orElseThrow();

        assertEquals("127.0.0.2", target.host());
        assertTrue(listeners.isOpen(ARN));
        assertListensOnlyOn("127.0.0.2", target.port());
        listeners.close(ARN);
        assertFalse(listeners.isOpen(ARN));
        awaitRefused("127.0.0.2", target.port());
    }

    // Catches: a native Floci listening beyond the brokers' network, or on Docker Desktop, whose virtual machine has
    // the gateway, anywhere but on loopback.
    @Test
    void aNativeFlociListensOnTheNetworksGatewayOrOnLoopback() throws Exception {
        network("127.0.0.0/24", "127.0.0.3");
        when(backendNetworks.flociAddressOn(NETWORK)).thenReturn(Optional.empty());

        MskIamListeners.Target gateway = listeners.open(CLUSTER).orElseThrow();
        assertEquals("127.0.0.3", gateway.host());
        assertListensOnlyOn("127.0.0.3", gateway.port());

        network("192.0.2.0/24", "192.0.2.1");
        MskIamListeners.Target desktop = listeners.open(CLUSTER).orElseThrow();
        assertEquals("host.docker.internal", desktop.host());
        assertListensOnlyOn("127.0.0.1", desktop.port());
        awaitRefused("127.0.0.3", gateway.port());
    }

    // Catches: a listener opened somewhere else when Floci is not on the brokers' network, or a cluster left without
    // one failing the cluster's start.
    @Test
    void withoutAnAddressOnTheBrokersNetworkThereIsNoListener() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        network("192.0.2.0/24", "192.0.2.1");
        when(backendNetworks.flociAddressOn(NETWORK)).thenReturn(Optional.empty());
        assertEquals(Optional.empty(), listeners.open(CLUSTER));

        when(backendNetworks.flociAddressOn(NETWORK)).thenReturn(Optional.of("192.0.2.7"));
        assertEquals(Optional.empty(), listeners.open(CLUSTER), "an address that cannot be bound");

        when(docker.inspectNetworkCmd().withNetworkId(NETWORK).exec()).thenReturn(new Network());
        when(backendNetworks.flociAddressOn(NETWORK)).thenReturn(Optional.of("127.0.0.2"));
        assertEquals(Optional.empty(), listeners.open(CLUSTER), "no subnet to tell the relays by");

        when(backendNetworks.network(eq("msk"), any())).thenThrow(new IllegalStateException("no Docker"));
        assertEquals(Optional.empty(), listeners.open(CLUSTER));
        assertFalse(listeners.isOpen(ARN));
    }

    private void network(String subnet, String gateway) {
        Network network = mock(Network.class, RETURNS_DEEP_STUBS);
        Network.Ipam.Config ipam = new Network.Ipam.Config().withSubnet(subnet).withGateway(gateway);
        when(network.getIpam().getConfig()).thenReturn(List.of(ipam));
        when(docker.inspectNetworkCmd().withNetworkId(NETWORK).exec()).thenReturn(network);
    }

    /**
     * Nothing listens at the address any more. A process started at that moment by a test beside this one can hold a
     * copy of the closed socket for an instant, so the port may take one more connection.
     */
    private static void awaitRefused(String address, int port) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThrows(IOException.class, () -> new Socket(address, port).close(), address));
    }

    private static void assertListensOnlyOn(String address, int port) throws IOException {
        new Socket(address, port).close();
        for (String other : List.of("127.0.0.1", "127.0.0.2", "127.0.0.3",
                InetAddress.getLocalHost().getHostAddress())) {
            if (!other.equals(address)) {
                assertThrows(IOException.class, () -> new Socket(other, port).close(), other);
            }
        }
    }
}
