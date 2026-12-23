package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.ec2.net.Ec2ControlNetwork;
import io.floci.aws.testing.ManualRetryTimer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Vertx;
import jakarta.enterprise.inject.Instance;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The EC2 control network with the IMDS server it opens on its gateway: the server's own listeners, on real addresses
 * of this host, and the addresses it takes from the network.
 */
@ResourceLock(ParallelLocks.PORTS)
class Ec2ControlNetworkListenersTest {

    /** An address this host holds, as it holds its Docker networks' gateways; the API and docker0 are elsewhere. */
    private static final String GATEWAY = "127.0.0.1";
    private static final String API = "127.0.0.3";
    private static final String DOCKER0 = "127.0.0.4";
    private static final long LIMIT_SECONDS = 15;

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Vertx vertx = Vertx.vertx();
    private final DockerBridgeAddress docker0 = mock(DockerBridgeAddress.class);
    private final BridgeGatewayRelay relay = mock(BridgeGatewayRelay.class);
    private final ManualRetryTimer retries = new ManualRetryTimer();
    private int port;
    private Ec2MetadataServer imds;
    private Ec2ControlNetwork control;

    @BeforeEach
    void setUp() throws Exception {
        port = FreePorts.anyInterfacePort();
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.docker().hostOverride()).thenReturn(Optional.empty());
        when(config.dns().bridgeListenerEnabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(false);
        when(config.services().ec2().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);
        when(config.services().ec2().imdsPort()).thenReturn(port);
        when(config.services().ec2().imdsHost()).thenReturn(Optional.empty());
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().internal()).thenReturn(true);
        when(docker0.resolve()).thenReturn(Optional.of(DOCKER0));
        when(relay.relayOn(anyString(), anyCollection())).thenReturn(CompletableFuture.completedFuture(null));
        ContainerDetector detector = mock(ContainerDetector.class);
        Config mp = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(Map.of("quarkus.http.host", API), "test", 400)).build();
        Ec2MetadataBindAddresses addresses = new Ec2MetadataBindAddresses(config, mp, detector, docker0,
                mock(CurrentContainerNetworkResolver.class));
        imds = new Ec2MetadataServer(vertx, config, null, null, Clock.systemUTC(), null, null, addresses, retries);
        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        when(dns.getServerIp()).thenReturn(Optional.of(DOCKER0));
        control = new Ec2ControlNetwork(config, lifecycle(), detector, relay, dns,
                instance(() -> mock(HostListenerAddresses.class)), instance(() -> imds));
        addresses.controlNetwork = instance(() -> control);
    }

    @AfterEach
    void close() throws Exception {
        imds.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /**
     * IMDS's bind retry runs while a launch waits for IMDS on the gateway: the launch holds the network's lock and
     * needs the listeners', and the retry holds the listeners' and reads the gateway. Neither may wait for the other.
     */
    @Test
    void aBindRetryDuringALaunchDoesNotDeadlockWithIt() throws Exception {
        imds.start().get(10, TimeUnit.SECONDS);
        CountDownLatch retrying = new CountDownLatch(1);
        CompletableFuture<Void> retried = new CompletableFuture<>();
        when(relay.relayOn(anyString(), anyCollection())).thenAnswer(launching -> {
            // The retry reads this address with the listeners' lock held, and the network's gateway next.
            when(docker0.resolve()).thenAnswer(reading -> {
                retrying.countDown();
                return Optional.of(DOCKER0);
            });
            inBackground(() -> imds.syncListeners().join()).whenComplete((done, failure) -> retried.complete(null));
            assertTrue(retrying.await(10, TimeUnit.SECONDS), "the retry did not start");
            return CompletableFuture.completedFuture(null);
        });

        Ec2ControlNetwork.Placement placement = inBackground(control::require).get(LIMIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(GATEWAY, placement.gateway());
        retried.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        assertTrue(imds.listenAddresses().contains(GATEWAY));
    }

    /** Another Floci holding docker0's port keeps IMDS from docker0, which no instance here needs. */
    @Test
    void aBusyPortOnDocker0RefusesNoLaunch() throws Exception {
        try (ServerSocket held = new ServerSocket(port, 1, InetAddress.getByName(DOCKER0))) {
            assertThrows(ExecutionException.class, () -> imds.start().get(10, TimeUnit.SECONDS));

            assertEquals(GATEWAY, inBackground(control::require).get(LIMIT_SECONDS, TimeUnit.SECONDS).gateway());

            assertTrue(held.isBound());
            assertTrue(imds.listenAddresses().contains(GATEWAY));
            assertFalse(imds.listenAddresses().contains(DOCKER0));
        }
    }

    @Test
    void aBusyPortOnTheGatewayRefusesTheLaunchUntilItIsFree() throws Exception {
        imds.start().get(10, TimeUnit.SECONDS);
        try (ServerSocket held = new ServerSocket(port, 1, InetAddress.getByName(GATEWAY))) {
            assertRefused("IMDS could not listen on the EC2 control network's gateway " + GATEWAY);
            assertTrue(held.isBound());
        }

        assertEquals(GATEWAY, inBackground(control::require).get(LIMIT_SECONDS, TimeUnit.SECONDS).gateway());
    }

    @Test
    void imdsOnOneConfiguredAddressRefusesTheLaunchAndNamesTheSetting() throws Exception {
        when(config.services().ec2().imdsHost()).thenReturn(Optional.of(API));
        imds.start().get(10, TimeUnit.SECONDS);

        String refusal = assertRefused("FLOCI_SERVICES_EC2_IMDS_HOST");

        assertTrue(refusal.endsWith("EC2 IMDS server listens on " + API + " alone"), refusal);
    }

    @Test
    void imdsOnEveryAddressListensOnTheGatewayToo() throws Exception {
        when(config.services().ec2().imdsHost()).thenReturn(Optional.of("0.0.0.0"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        imds.start().get(10, TimeUnit.SECONDS);

        assertEquals(GATEWAY, inBackground(control::require).get(LIMIT_SECONDS, TimeUnit.SECONDS).gateway());
    }

    private String assertRefused(String expected) {
        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> inBackground(control::require).get(LIMIT_SECONDS, TimeUnit.SECONDS));
        String message = assertInstanceOf(IllegalStateException.class, refused.getCause()).getMessage();
        assertTrue(message.contains(expected), message);
        return message;
    }

    /** On a daemon thread, which a deadlock leaves behind without holding up the test run. */
    private static <T> CompletableFuture<T> inBackground(Supplier<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                result.complete(action.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    private ContainerLifecycleManager lifecycle() {
        Map<String, String> labels = Map.of(
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.COMPONENT_LABEL, Ec2ControlNetwork.COMPONENT);
        Network network = mock(Network.class);
        when(network.getId()).thenReturn("1f0c");
        when(network.getLabels()).thenReturn(labels);
        when(network.getOptions()).thenReturn(Map.of("com.docker.network.bridge.enable_icc", "false"));
        when(network.getInternal()).thenReturn(true);
        when(network.getEnableIPv6()).thenReturn(false);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(
                new Network.Ipam.Config().withSubnet("198.51.100.0/24").withGateway(GATEWAY)));
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(inspect.exec()).thenReturn(network);
        DockerClient docker = mock(DockerClient.class);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        return lifecycle;
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(Supplier<T> bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenAnswer(asked -> bean.get());
        return instance;
    }
}
