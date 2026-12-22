package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Ec2ControlNetworkTest {

    /** A gateway this host holds, as Docker gives the host its bridge's gateway. */
    private static final String GATEWAY = "127.0.0.1";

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

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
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
        dns = mock(EmbeddedDnsServer.class);
        listenerAddresses = mock(HostListenerAddresses.class);
        Instance<HostListenerAddresses> addressesInstance = mock(Instance.class);
        when(addressesInstance.isResolvable()).thenReturn(true);
        when(addressesInstance.get()).thenReturn(listenerAddresses);
        imds = mock(Ec2MetadataServer.class);
        when(imds.listenAddresses()).thenReturn(Set.of());
        when(imds.syncListeners()).thenReturn(CompletableFuture.completedFuture(null));
        Instance<Ec2MetadataServer> imdsInstance = mock(Instance.class);
        when(imdsInstance.isResolvable()).thenReturn(true);
        when(imdsInstance.get()).thenReturn(imds);
        control = new Ec2ControlNetwork(config, lifecycle, detector, relay, dns, addressesInstance, imdsInstance);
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
        verify(relay).relayOn(GATEWAY);
        verify(dns).resolverOnLocalAddress(GATEWAY);
        verify(imds).syncListeners();
        assertEquals(Optional.of(GATEWAY), control.gateway());
    }

    @Test
    void anOwnedNetworkIsAdoptedAndItsDnsListenerOpenedOnce() {
        Network found = network(owned(), "false", true);
        when(inspect.exec()).thenReturn(found);
        when(imds.listenAddresses()).thenReturn(Set.of(), Set.of(GATEWAY));

        control.require();
        control.require();

        verify(docker, never()).createNetworkCmd();
        verify(dns, times(1)).resolverOnLocalAddress(GATEWAY);
        verify(imds, times(1)).syncListeners();
    }

    @Test
    void aNetworkOfItsNameThisFlociDidNotMakeIsRefused() {
        Map<String, String> foreign = new HashMap<>(owned());
        foreign.put(ContainerStorageHelper.OWNER_LABEL, "another-floci");
        Network found = network(foreign, "false", true);
        when(inspect.exec()).thenReturn(found);

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertTrue(refused.getMessage().contains("did not make it"), refused.getMessage());
        verify(relay, never()).relayOn(anyString());
        verify(dns, never()).resolverOnLocalAddress(anyString());
        assertEquals(Optional.empty(), control.gateway());
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, false", ", true"})
    void anOwnedNetworkThatLetsItsContainersReachOneAnotherOrOutIsRefused(String icc, boolean internal) {
        Network found = network(owned(), icc, internal);
        when(inspect.exec()).thenReturn(found);

        assertThrows(IllegalStateException.class, control::require);

        verify(relay, never()).relayOn(anyString());
    }

    @Test
    void aGatewayThisHostDoesNotHoldIsRefused() {
        Network network = network(owned(), "false", true);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(
                new Network.Ipam.Config().withSubnet("192.0.2.0/24").withGateway("192.0.2.1")));
        when(inspect.exec()).thenReturn(network);

        IllegalStateException refused = assertThrows(IllegalStateException.class, control::require);

        assertTrue(refused.getMessage().contains("does not hold"), refused.getMessage());
        verify(relay, never()).relayOn(anyString());
    }

    @Test
    void dockerDesktopIsRefused() {
        when(lifecycle.isDockerDesktop()).thenReturn(true);

        assertThrows(IllegalStateException.class, control::require);

        verify(docker, never()).createNetworkCmd();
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
        verify(docker).removeNetworkCmd(control.networkName());
        verify(remove).exec();
    }

    private Map<String, String> owned() {
        return Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.COMPONENT_LABEL, Ec2ControlNetwork.COMPONENT);
    }

    private Network network(Map<String, String> labels, String icc, boolean internal) {
        String name = control.networkName();
        Network network = mock(Network.class);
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
                new Network.Ipam.Config().withSubnet("198.51.100.0/24").withGateway(GATEWAY)));
        when(network.getContainers()).thenReturn(Map.of());
        return network;
    }
}
