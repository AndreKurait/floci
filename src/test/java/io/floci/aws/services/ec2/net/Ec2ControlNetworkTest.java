package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.inithook.InitializationHooksRunner;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Startup;
import io.floci.aws.testing.ManualRetryTimer;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.ObserverMethod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.verification.VerificationMode;

import java.lang.reflect.Method;
import java.net.BindException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Ec2ControlNetworkTest {

    /** A gateway this host holds, as Docker gives the host its bridge's gateway. */
    private static final String GATEWAY = "127.0.0.1";
    private static final String OTHER_GATEWAY = "192.0.2.1";
    private static final String SUBNET = "198.51.100.0/24";
    private static final String ID = "1f0c";

    private EmulatorConfig config;
    private ContainerLifecycleManager lifecycle;
    private DockerClient docker;
    private InspectNetworkCmd inspect;
    private CreateNetworkCmd create;
    private ContainerDetector detector;
    private BridgeGatewayRelay relay;
    private EmbeddedDnsServer dns;
    private HostListenerAddresses listenerAddresses;
    private Ec2MetadataServer imds;
    private Ec2ControlNetwork control;
    private final ManualRetryTimer retries = new ManualRetryTimer();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().enabled()).thenReturn(true);
        when(config.services().ec2().imdsHost()).thenReturn(Optional.empty());
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);
        when(config.services().ec2().vpcNetworks().internal()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(false);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.port()).thenReturn(4566);
        lifecycle = mock(ContainerLifecycleManager.class);
        docker = mock(DockerClient.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        when(docker.createNetworkCmd()).thenReturn(create);
        detector = mock(ContainerDetector.class);
        relay = mock(BridgeGatewayRelay.class);
        when(relay.relayOn(anyString(), anyCollection())).thenReturn(CompletableFuture.completedFuture(null));
        dns = mock(EmbeddedDnsServer.class);
        when(dns.getServerIp()).thenReturn(Optional.of("172.17.0.1"));
        listenerAddresses = mock(HostListenerAddresses.class);
        Instance<HostListenerAddresses> addressesInstance = mock(Instance.class);
        when(addressesInstance.isResolvable()).thenReturn(true);
        when(addressesInstance.get()).thenReturn(listenerAddresses);
        imds = mock(Ec2MetadataServer.class);
        when(imds.listeningOn(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        when(imds.syncListeners()).thenReturn(CompletableFuture.completedFuture(null));
        Instance<Ec2MetadataServer> imdsInstance = mock(Instance.class);
        when(imdsInstance.isResolvable()).thenReturn(true);
        when(imdsInstance.get()).thenReturn(imds);
        control = new Ec2ControlNetwork(config, lifecycle, detector, relay, dns, addressesInstance, imdsInstance,
                address -> Set.of(GATEWAY, OTHER_GATEWAY).contains(address), retries);
    }

    @Test
    @SuppressWarnings("unchecked")
    void itIsMadeInternalWithTrafficBetweenItsContainersAndIpv6OffAndFlociListensOnItsGatewayAlone() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenThrow(new NotFoundException("absent")).thenReturn(found);

        Ec2ControlNetwork.Placement placement = control.require();

        assertEquals(new Ec2ControlNetwork.Placement(control.networkName(), GATEWAY), placement);
        verify(create).withName(control.networkName());
        verify(create).withDriver("bridge");
        verify(create).withInternal(true);
        verify(create).withEnableIpv6(false);
        verify(create).withOptions(Map.of(Ec2ControlNetwork.ICC_OPTION, "false",
                Ec2ControlNetwork.MASQUERADE_OPTION, "false"));
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(create).withLabels(labels.capture());
        assertEquals(Ec2ControlNetwork.COMPONENT, labels.getValue().get(ContainerStorageHelper.COMPONENT_LABEL));
        assertEquals(ContainerStorageHelper.ownerIdentity(config),
                labels.getValue().get(ContainerStorageHelper.OWNER_LABEL));
        verify(listenerAddresses).guardBridgeSide(GATEWAY);
        verify(relay).relayOn(GATEWAY, List.of(SUBNET));
        verify(dns).resolverOnLocalAddress(GATEWAY);
        verify(imds).listeningOn(GATEWAY);
        assertEquals(Optional.of(GATEWAY), control.gateway());
    }

    @Test
    void anOwnedNetworkIsAdoptedAndWhileItIsThereFlociKeepsItsGateway() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);

        assertEquals(control.require(), control.require());

        verify(docker, never()).createNetworkCmd();
        assertFlociLeft(never(), GATEWAY);
    }

    /**
     * {@code docker network prune} removes a network nothing is on, as the control network is until the first launch:
     * the next launch makes it again, and one with its old gateway keeps the listeners there.
     */
    @Test
    void aNetworkRemovedSinceIsMadeAgainAtTheNextLaunch() {
        Network first = network(owned(), "false", true);
        Network second = network(owned(), "false", true);
        when(second.getId()).thenReturn("2e1d");
        when(inspect.exec()).thenReturn(first).thenThrow(new NotFoundException("pruned")).thenReturn(second);
        control.require();
        verify(docker, never()).createNetworkCmd();

        assertEquals(GATEWAY, control.require().gateway());

        verify(docker).createNetworkCmd();
        verify(relay, times(2)).relayOn(GATEWAY, List.of(SUBNET));
        assertFlociLeft(never(), GATEWAY);
    }

    @Test
    void theListenersMoveToTheGatewayOfTheNetworkMadeInItsPlace() {
        Network first = network(owned(), "false", true);
        Network second = network(owned(), "false", true, "192.0.2.0/24", OTHER_GATEWAY);
        when(second.getId()).thenReturn("2e1d");
        when(inspect.exec()).thenReturn(first).thenThrow(new NotFoundException("pruned")).thenReturn(second);
        control.require();

        assertEquals(new Ec2ControlNetwork.Placement(control.networkName(), OTHER_GATEWAY), control.require());

        assertFlociLeft(times(1), GATEWAY);
        verify(listenerAddresses).guardBridgeSide(OTHER_GATEWAY);
        verify(relay).relayOn(OTHER_GATEWAY, List.of("192.0.2.0/24"));
        verify(dns).resolverOnLocalAddress(OTHER_GATEWAY);
        verify(imds).listeningOn(OTHER_GATEWAY);
        assertEquals(Optional.of(OTHER_GATEWAY), control.gateway());
    }

    /** An instance there would reach that network's containers, and Floci would answer them on its old gateway. */
    @Test
    void aNetworkAnotherPutInItsPlaceIsRefusedAndFlociLeavesItsGateway() {
        Network first = network(owned(), "false", true);
        Network foreign = network(Map.of(), "false", true);
        when(foreign.getId()).thenReturn("2e1d");
        when(inspect.exec()).thenReturn(first, foreign);
        control.require();

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertTrue(refused.getMessage().contains("did not make it"), refused.getMessage());
        assertFlociLeft(times(1), GATEWAY);
        assertEquals(Optional.empty(), control.gateway());
        verify(docker, never()).createNetworkCmd();
    }

    /** A failed read says nothing about the network, so its instances keep Floci. */
    @Test
    void aLaunchIsRefusedWhileDockerCannotBeReadAndTheListenersStay() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found).thenThrow(new IllegalStateException("Docker is unreachable"));
        control.require();

        assertThrows(IllegalStateException.class, control::require);

        assertFlociLeft(never(), GATEWAY);
        assertEquals(Optional.of(GATEWAY), control.gateway());
    }

    /** One restored at startup still learns where it reaches Floci, whichever listener is not open there yet. */
    @Test
    void anInstanceAlreadyOnItIsToldItsGatewayWithNoListenerAsked() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);

        assertEquals(new Ec2ControlNetwork.Placement(control.networkName(), GATEWAY), control.locate());
        assertEquals(GATEWAY, control.locate().gateway());

        verify(inspect, times(1)).exec();
        verify(relay, never()).relayOn(anyString(), anyCollection());
        verify(dns, never()).resolverOnLocalAddress(anyString());
        verify(imds, never()).listeningOn(anyString());
    }

    private void assertFlociLeft(VerificationMode mode, String gateway) {
        verify(relay, mode).leave(gateway);
        verify(dns, mode).leaveLocalAddress(gateway);
        verify(imds, mode).syncListeners();
    }

    @Test
    void aNetworkOfItsNameThisFlociDidNotMakeIsRefused() {
        Map<String, String> foreign = new HashMap<>(owned());
        foreign.put(ContainerStorageHelper.OWNER_LABEL, "another-floci");
        Network found = network(foreign, "false", true);
        when(inspect.exec()).thenReturn(found);

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertTrue(refused.getMessage().contains("did not make it"), refused.getMessage());
        verify(relay, never()).relayOn(anyString(), anyCollection());
        verify(dns, never()).resolverOnLocalAddress(anyString());
        assertEquals(Optional.empty(), control.gateway());
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, false", ", true"})
    void anOwnedNetworkThatLetsItsContainersReachOneAnotherOrOutIsRefused(String icc, boolean internal) {
        Network found = network(owned(), icc, internal);
        when(inspect.exec()).thenReturn(found);

        assertThrows(IllegalStateException.class, control::require);

        verify(relay, never()).relayOn(anyString(), anyCollection());
    }

    /** An instance there would have no AWS endpoint, or would send its requests to whatever holds the port. */
    @Test
    void itIsRefusedWhileTheAwsEndpointRelayCannotListenOnItsGatewayAndTriedAgain() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);
        when(relay.relayOn(GATEWAY, List.of(SUBNET)))
                .thenReturn(CompletableFuture.failedFuture(new BindException("Address already in use")))
                .thenReturn(CompletableFuture.completedFuture(null));

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertEquals("The AWS endpoint relay could not listen on the EC2 control network's gateway " + GATEWAY
                + ": Address already in use", refused.getMessage());
        assertEquals(GATEWAY, control.require().gateway());
        verify(relay, times(2)).relayOn(GATEWAY, List.of(SUBNET));
    }

    /** With imds-host on another address no launch can have metadata there, so the refusal names the setting. */
    @ParameterizedTest
    @CsvSource(nullValues = "unset", value = {"unset, IMDS could not listen",
            "127.0.0.2, 'IMDS, which floci.services.ec2.imds-host (FLOCI_SERVICES_EC2_IMDS_HOST) puts on one address,"
                    + " could not listen'"})
    void itIsRefusedWhileInstanceMetadataIsNotListeningOnItsGateway(String imdsHost, String refusal) {
        when(config.services().ec2().imdsHost()).thenReturn(Optional.ofNullable(imdsHost));
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);
        when(imds.listeningOn(GATEWAY)).thenReturn(CompletableFuture.failedFuture(new BindException("why")));

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertEquals(refusal + " on the EC2 control network's gateway " + GATEWAY + ": why", refused.getMessage());
    }

    /**
     * Instances may be running on the network already, as after a restart of Floci, and the listeners that open serve
     * them: one that cannot must not keep the others from opening. Every one is needed for a launch, so it is refused
     * with whatever kept each from opening.
     */
    @ParameterizedTest
    @ValueSource(strings = {"relay", "dns", "imds", "relay dns", "dns imds", "relay imds", "relay dns imds"})
    void eachListenerIsTriedWhateverBecomesOfTheOthersAndEveryReasonIsGiven(String failing) {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);
        cannotOpen(failing);

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        verify(relay).relayOn(GATEWAY, List.of(SUBNET));
        verify(dns).resolverOnLocalAddress(GATEWAY);
        verify(imds).listeningOn(GATEWAY);
        Map<String, String> reasons = Map.of(
                "relay", "The AWS endpoint relay could not listen on the EC2 control network's gateway " + GATEWAY
                        + ": relay port taken",
                "dns", "DNS could not listen on the EC2 control network's gateway " + GATEWAY + ": dns port taken",
                "imds", "IMDS could not listen on the EC2 control network's gateway " + GATEWAY + ": imds port taken");
        assertEquals(Stream.of(failing.split(" ")).map(reasons::get).collect(Collectors.joining("; ")),
                refused.getMessage());
    }

    private void cannotOpen(String listeners) {
        List<String> failing = List.of(listeners.split(" "));
        when(relay.relayOn(anyString(), anyCollection())).thenReturn(failing.contains("relay")
                ? CompletableFuture.failedFuture(new BindException("relay port taken"))
                : CompletableFuture.completedFuture(null));
        if (failing.contains("dns")) {
            when(dns.resolverOnLocalAddress(anyString())).thenThrow(new IllegalStateException("Cannot serve DNS",
                    new ExecutionException(new BindException("dns port taken"))));
        }
        when(imds.listeningOn(anyString())).thenReturn(failing.contains("imds")
                ? CompletableFuture.failedFuture(new BindException("imds port taken"))
                : CompletableFuture.completedFuture(null));
    }

    /** Someone who keeps instances running may launch none for days: Floci tries again for those there. */
    @Test
    void whatStartupCouldNotOpenIsTriedAgainAtGrowingWaitsWhileInstancesRunOnTheNetwork() {
        Network found = inUse(network(owned(), "false", true));
        when(inspect.exec()).thenReturn(found);
        cannotOpen("relay");

        assertEquals(1, startupWarnings().size());
        for (int i = 0; i < 6; i++) {
            retries.fire();
        }

        assertEquals(Stream.of(1, 2, 4, 8, 16, 30, 30).map(Duration::ofSeconds).toList(), retries.delays());
        verify(relay, times(7)).relayOn(GATEWAY, List.of(SUBNET));
        verify(imds, times(7)).listeningOn(GATEWAY);

        cannotOpen("nothing");
        retries.fire();

        verify(relay, times(8)).relayOn(GATEWAY, List.of(SUBNET));
        assertEquals(7, retries.delays().size(), "nothing is tried again once all three are open");
    }

    @Test
    void aFailedReadOfDockerDoesNotEndTheRetries() {
        Network found = inUse(network(owned(), "false", true));
        when(inspect.exec()).thenThrow(new IllegalStateException("Docker is unreachable")).thenReturn(found);

        assertEquals(1, startupWarnings().size());
        verify(relay, never()).relayOn(anyString(), anyCollection());
        retries.fire();

        verify(relay).relayOn(GATEWAY, List.of(SUBNET));
        assertEquals(1, retries.delays().size());
    }

    /** It says nothing about the network, so the instances there keep what did open. */
    @Test
    void aRetryThatCannotReadDockerLeavesTheListenersAlone() {
        Network found = inUse(network(owned(), "false", true));
        when(inspect.exec()).thenReturn(found);
        cannotOpen("relay");
        startupWarnings();
        when(inspect.exec()).thenThrow(new IllegalStateException("Docker is unreachable"));

        retries.fire();

        assertFlociLeft(never(), GATEWAY);
        assertEquals(Optional.of(GATEWAY), control.gateway());
        assertEquals(2, retries.delays().size());
    }

    /**
     * The next launch tries, and until then nobody needs Floci there. Once the network is gone, another may be given
     * its gateway, and with it whatever Floci had opened there.
     */
    @ParameterizedTest
    @ValueSource(strings = {"nothing on it", "gone", "another's network"})
    void nothingIsTriedAgainWithoutInstancesOnThisFlocisNetwork(String network) {
        Network found = network(owned(), "false", true);
        Network anothers = inUse(network(Map.of(), "false", true));
        when(anothers.getId()).thenReturn("2e1d");
        when(inspect.exec()).thenReturn(found);
        cannotOpen("relay");
        startupWarnings();
        assertEquals(Optional.of(GATEWAY), control.gateway());

        switch (network) {
            case "gone" -> when(inspect.exec()).thenThrow(new NotFoundException("removed"));
            case "another's network" -> when(inspect.exec()).thenReturn(anothers);
            default -> { }
        }
        retries.fire();

        verify(relay, times(1)).relayOn(anyString(), anyCollection());
        verify(docker, never()).createNetworkCmd();
        assertEquals(1, retries.delays().size());
        boolean there = "nothing on it".equals(network);
        assertFlociLeft(there ? never() : times(1), GATEWAY);
        assertEquals(there ? Optional.of(GATEWAY) : Optional.empty(), control.gateway());
    }

    @Test
    void aStoppingFlociTriesNothingAgain() {
        Network found = inUse(network(owned(), "false", true));
        when(inspect.exec()).thenReturn(found);
        cannotOpen("relay");
        startupWarnings();
        assertFalse(retries.latestCancelled());

        control.onStop(null);

        assertTrue(retries.latestCancelled());
        verify(relay, times(1)).relayOn(anyString(), anyCollection());
    }

    /** DNS opens only as Floci starts, so nothing is tried again for it alone; the others serve the instances there. */
    @Test
    void withoutFlocisDnsListenerInstancesRunningOnItStillGetTheOtherTwo() {
        Network found = inUse(network(owned(), "false", true));
        when(inspect.exec()).thenReturn(found);
        when(dns.getServerIp()).thenReturn(Optional.empty());

        List<String> warnings = startupWarnings();

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("FLOCI_DNS_BRIDGE_LISTENER_ENABLED"), warnings.toString());
        verify(relay).relayOn(GATEWAY, List.of(SUBNET));
        verify(imds).listeningOn(GATEWAY);
        verify(dns, never()).resolverOnLocalAddress(anyString());
        assertEquals(List.of(), retries.delays());
        assertEquals(GATEWAY, control.locate().gateway());
        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);
        assertTrue(refused.getMessage().contains("FLOCI_DNS_BRIDGE_LISTENER_ENABLED"), refused.getMessage());
        assertFlociLeft(never(), GATEWAY);
    }

    /**
     * Nothing is tried again for the DNS listener alone, so a launch is what finds the network gone. Another may have
     * its gateway by then, whose containers would reach what Floci opened there.
     */
    @ParameterizedTest
    @ValueSource(strings = {"gone", "another's network"})
    void withoutFlocisDnsListenerARefusedLaunchStillLeavesTheGatewayOfANetworkThatIsGone(String network) {
        Network found = inUse(network(owned(), "false", true));
        Network anothers = network(Map.of(), "false", true);
        when(anothers.getId()).thenReturn("2e1d");
        when(inspect.exec()).thenReturn(found);
        when(dns.getServerIp()).thenReturn(Optional.empty());
        startupWarnings();
        verify(relay).relayOn(GATEWAY, List.of(SUBNET));
        verify(imds).listeningOn(GATEWAY);

        if ("gone".equals(network)) {
            when(inspect.exec()).thenThrow(new NotFoundException("removed"));
        } else {
            when(inspect.exec()).thenReturn(anothers);
        }
        assertThrows(IllegalStateException.class, control::require);

        verify(docker, never()).createNetworkCmd();
        assertFlociLeft(times(1), GATEWAY);
        assertEquals(Optional.empty(), control.gateway());
        verify(relay, times(1)).relayOn(anyString(), anyCollection());
        verify(imds, times(1)).listeningOn(anyString());
    }

    private static Network inUse(Network network) {
        Network.ContainerNetworkConfig attached = mock(Network.ContainerNetworkConfig.class);
        when(network.getContainers()).thenReturn(Map.of("instance", attached));
        return network;
    }

    @Test
    void aGatewayThisHostDoesNotHoldIsRefused() {
        Network network = network(owned(), "false", true);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(
                new Network.Ipam.Config().withSubnet("203.0.113.0/24").withGateway("203.0.113.1")));
        when(inspect.exec()).thenReturn(network);

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertTrue(refused.getMessage().contains("does not hold"), refused.getMessage());
        verify(relay, never()).relayOn(anyString(), anyCollection());
    }

    @Test
    void dockerDesktopIsRefused() {
        when(lifecycle.isDockerDesktop()).thenReturn(true);

        assertThrows(IllegalStateException.class, control::require);

        verify(docker, never()).createNetworkCmd();
    }

    /**
     * With no DNS listener for containers there is no resolver to give an instance, so its launch is refused before
     * the network is made or anything listens on it, and says what to change.
     */
    @ParameterizedTest
    @CsvSource({"false, FLOCI_DNS_BRIDGE_LISTENER_ENABLED", "true, net.ipv4.ip_unprivileged_port_start=53"})
    void withoutFlocisDnsListenerItIsRefusedBeforeItIsMadeAndSaysWhatToChange(boolean enabled, String change) {
        when(config.dns().bridgeListenerEnabled()).thenReturn(enabled);
        when(dns.getServerIp()).thenReturn(Optional.empty());

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertTrue(refused.getMessage().contains(change), refused.getMessage());
        verify(docker, never()).inspectNetworkCmd();
        verify(docker, never()).createNetworkCmd();
        verify(relay, never()).relayOn(anyString(), anyCollection());
        verify(imds, never()).listeningOn(anyString());
        assertEquals(Optional.empty(), control.gateway());
    }

    @Test
    void startupWarnsOnceThatInstancesWillNotStartWithoutFlocisDnsListener() {
        when(dns.getServerIp()).thenReturn(Optional.empty());

        List<String> warnings = startupWarnings();

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().startsWith("EC2 instances on internal VPC networks will not start"),
                warnings.toString());
        assertTrue(warnings.getFirst().contains("FLOCI_DNS_BRIDGE_LISTENER_ENABLED"), warnings.toString());
    }

    /**
     * After a restart, instances running on the control network have no Floci until it is ready, and the next launch
     * may be long in coming, so startup says why at a level that shows.
     */
    @ParameterizedTest
    @ValueSource(strings = {"another's network", "relay", "dns", "imds", "docker"})
    void startupWarnsOnceOfWhateverKeepsItFromBeingReady(String missing) {
        Network found = network("another's network".equals(missing) ? Map.of() : owned(), "false", true);
        when(inspect.exec()).thenReturn(found);
        CompletableFuture<Void> refused = CompletableFuture.failedFuture(new BindException("the cause"));
        switch (missing) {
            case "relay" -> when(relay.relayOn(anyString(), anyCollection())).thenReturn(refused);
            case "dns" -> when(dns.resolverOnLocalAddress(anyString()))
                    .thenThrow(new IllegalStateException("the cause"));
            case "imds" -> when(imds.listeningOn(anyString())).thenReturn(refused);
            case "docker" -> when(inspect.exec()).thenThrow(new IllegalStateException("the cause"));
            default -> { }
        }

        List<String> warnings = startupWarnings();

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().startsWith("EC2 instances on internal VPC networks will not start"),
                warnings.toString());
        assertTrue(warnings.getFirst().contains("another's network".equals(missing) ? "did not make it" : "the cause"),
                warnings.toString());
    }

    /**
     * Where instances are not placed on the control network, a missing DNS listener costs them nothing: Floci in a
     * container joins its VPC networks, security-group enforcement and Docker Desktop keep the shared network, and
     * no internal VPC network needs another way to Floci. Without the EC2 service no instance is launched.
     */
    @ParameterizedTest
    @ValueSource(strings = {"in a container", "enforcement", "docker desktop", "not internal", "ec2 off"})
    void whereItDoesNotServeStartupMakesNothingAndWarnsOfNothing(String where) {
        when(dns.getServerIp()).thenReturn(Optional.empty());
        switch (where) {
            case "in a container" -> when(detector.isRunningInContainer()).thenReturn(true);
            case "enforcement" -> when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
            case "docker desktop" -> when(lifecycle.isDockerDesktop()).thenReturn(true);
            case "ec2 off" -> when(config.services().ec2().enabled()).thenReturn(false);
            default -> when(config.services().ec2().vpcNetworks().internal()).thenReturn(false);
        }

        assertEquals(List.of(), startupWarnings());

        assertThrows(IllegalStateException.class, control::require);
        verify(docker, never()).createNetworkCmd();
        verify(relay, never()).relayOn(anyString(), anyCollection());
        verify(dns, never()).resolverOnLocalAddress(anyString());
    }

    @Test
    void startupWithFlocisDnsListenerMakesItAndWarnsOfNothing() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);

        assertEquals(List.of(), startupWarnings());

        assertEquals(Optional.of(GATEWAY), control.gateway());
        assertEquals(List.of(), retries.delays());
    }

    private List<String> startupWarnings() {
        return LogCapture.warnings(LogCapture.captureFromThisThread(Ec2ControlNetwork.class,
                () -> control.onStart(null)));
    }

    @ParameterizedTest
    @CsvSource({
            "true, false, true, false, false, true",
            "false, false, true, false, false, false",
            "true, true, true, false, false, false",
            "true, false, false, false, false, false",
            "true, false, true, true, false, false",
            "true, false, true, false, true, false"
    })
    void itAppliesOnlyNativelyWithInternalVpcNetworksAndNoSecurityGroupEnforcement(
            boolean vpcNetworks, boolean mock, boolean internal, boolean enforcement, boolean inContainer,
            boolean applies) {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(vpcNetworks);
        when(config.services().ec2().mock()).thenReturn(mock);
        when(config.services().ec2().vpcNetworks().internal()).thenReturn(internal);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(enforcement);
        when(detector.isRunningInContainer()).thenReturn(inContainer);

        // This suite runs on Linux, as the control network needs.
        assertEquals(applies, control.applies());
    }

    @Test
    void itIsRemovedAtShutdownOnlyWhenNothingIsOnIt() {
        Network network = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(network);
        RemoveNetworkCmd remove = mock(RemoveNetworkCmd.class);
        when(docker.removeNetworkCmd(anyString())).thenReturn(remove);
        control.require();

        Network.ContainerNetworkConfig attached = mock(Network.ContainerNetworkConfig.class);
        when(network.getContainers()).thenReturn(Map.of("instance", attached));
        control.onStop(null);
        verify(docker, never()).removeNetworkCmd(anyString());

        when(network.getContainers()).thenReturn(Map.of());
        control.onStop(null);
        verify(inspect, times(2)).withNetworkId(ID);
        verify(docker).removeNetworkCmd(ID);
        verify(remove).exec();
    }

    /** Removed by its ID, which a network another made under its name since does not have. */
    @Test
    void atShutdownANetworkAnotherPutInItsPlaceIsLeftAlone() {
        Network network = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(network);
        control.require();
        InspectNetworkCmd gone = mock(InspectNetworkCmd.class);
        when(gone.exec()).thenThrow(new NotFoundException("removed"));
        when(inspect.withNetworkId(ID)).thenReturn(gone);

        control.onStop(null);

        verify(gone).exec();
        verify(docker, never()).removeNetworkCmd(anyString());
    }

    /**
     * At startup the network is ready before the instances are restored, which are told where they reach Floci there,
     * and after the emulator's own steps, which start IMDS. The beans are given in the opposite order, which any two
     * of one priority would keep.
     */
    @Test
    void atStartupItComesAfterTheEmulatorsOwnStepsAndBeforeTheInstancesAreRestored() {
        assertEquals(List.of(EmulatorLifecycle.class, Ec2ControlNetwork.class, Ec2Startup.class),
                observers(StartupEvent.class, Ec2Startup.class, Ec2ControlNetwork.class, EmulatorLifecycle.class)
                        .stream().map(Observer::bean).toList());
    }

    /**
     * Shutdown removes the network only after the instances on it have stopped, as one still attached would keep it.
     * The observers run here in the order of their priorities, as CDI runs them.
     */
    @Test
    @SuppressWarnings("unchecked")
    void atShutdownItIsRemovedAfterTheInstancesHaveStopped() throws ReflectiveOperationException {
        Network network = network(owned(), "false", true);
        Network.ContainerNetworkConfig attached = mock(Network.ContainerNetworkConfig.class);
        when(network.getContainers()).thenReturn(Map.of("instance", attached));
        when(inspect.exec()).thenReturn(network);
        RemoveNetworkCmd remove = mock(RemoveNetworkCmd.class);
        when(docker.removeNetworkCmd(ID)).thenReturn(remove);
        Ec2Service instances = mock(Ec2Service.class);
        doAnswer(stopped -> {
            when(network.getContainers()).thenReturn(Map.of());
            return null;
        }).when(instances).stopManagedContainers();
        Instance<ContainerTeardown> teardowns = mock(Instance.class);
        when(teardowns.iterator()).thenAnswer(each -> List.<ContainerTeardown>of(instances).iterator());
        Instance<ShutdownHook> noHooks = mock(Instance.class);
        when(noHooks.iterator()).thenAnswer(each -> Collections.emptyIterator());
        EmulatorLifecycle emulator = new EmulatorLifecycle(mock(StorageFactory.class), mock(ServiceRegistry.class),
                config, mock(InitializationHooksRunner.class), mock(InitLifecycleState.class), teardowns,
                mock(Instance.class), mock(Instance.class), mock(Instance.class), noHooks,
                mock(PersistentPathValidator.class));
        control.require();

        shutDown(control, emulator);

        InOrder order = inOrder(instances, docker);
        order.verify(instances).stopManagedContainers();
        order.verify(docker).removeNetworkCmd(ID);
        verify(remove).exec();
    }

    /** A bean's observer of an application event. */
    private record Observer(Class<?> bean, Method method, int priority) {}

    /** The beans' observers of {@code event}, one of each, in the order of their priorities, as CDI runs them. */
    private static List<Observer> observers(Class<?> event, Class<?>... beans) {
        List<Observer> observers = new ArrayList<>();
        for (Class<?> bean : beans) {
            for (Method method : bean.getDeclaredMethods()) {
                if (method.getParameterCount() == 1 && method.getParameterTypes()[0] == event
                        && method.getParameters()[0].isAnnotationPresent(Observes.class)) {
                    Priority priority = method.getParameters()[0].getAnnotation(Priority.class);
                    observers.add(new Observer(bean, method,
                            priority == null ? ObserverMethod.DEFAULT_PRIORITY : priority.value()));
                }
            }
        }
        assertEquals(beans.length, observers.size(), "each bean observes the event once");
        observers.sort(Comparator.comparingInt(Observer::priority));
        return observers;
    }

    /** Runs the beans' shutdown observers in the order of their priorities. */
    private static void shutDown(Object... beans) throws ReflectiveOperationException {
        Map<Class<?>, Object> byClass = Stream.of(beans).collect(Collectors.toMap(Object::getClass, bean -> bean));
        for (Observer observer : observers(ShutdownEvent.class, byClass.keySet().toArray(Class<?>[]::new))) {
            observer.method().setAccessible(true);
            observer.method().invoke(byClass.get(observer.bean()), new ShutdownEvent());
        }
    }

    private Map<String, String> owned() {
        return Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.COMPONENT_LABEL, Ec2ControlNetwork.COMPONENT);
    }

    private Network network(Map<String, String> labels, String icc, boolean internal) {
        return network(labels, icc, internal, SUBNET, GATEWAY);
    }

    private Network network(Map<String, String> labels, String icc, boolean internal, String subnet, String gateway) {
        String name = control.networkName();
        Network network = mock(Network.class);
        when(network.getId()).thenReturn(ID);
        when(network.getName()).thenReturn(name);
        when(network.getLabels()).thenReturn(labels);
        Map<String, String> options = new HashMap<>();
        if (icc != null) {
            options.put(Ec2ControlNetwork.ICC_OPTION, icc);
        }
        when(network.getOptions()).thenReturn(options);
        when(network.getInternal()).thenReturn(internal);
        when(network.getEnableIPv6()).thenReturn(false);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(
                new Network.Ipam.Config().withSubnet(subnet).withGateway(gateway)));
        when(network.getContainers()).thenReturn(Map.of());
        return network;
    }
}
