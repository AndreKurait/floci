package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkResponse;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListNetworksCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BackendNetworksTest {

    private static final String FLOCI = "floci-container-id";

    private final DockerClient docker = mock(DockerClient.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final List<Network> existing = new ArrayList<>();
    private final List<String> removed = new ArrayList<>();
    private final CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
    private final ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
    private final DisconnectFromNetworkCmd disconnect = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
    private BackendNetworks networks;
    private String dsql;

    @BeforeEach
    void setUp() {
        BackendNetworks.forgetLookups();
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(docker.inspectNetworkCmd()).thenAnswer(call -> {
            InspectNetworkCmd inspect = mock(InspectNetworkCmd.class);
            String[] requested = new String[1];
            when(inspect.withNetworkId(anyString())).thenAnswer(named -> {
                requested[0] = named.getArgument(0);
                return inspect;
            });
            when(inspect.exec()).thenAnswer(run -> existing.stream()
                    .filter(n -> requested[0].equals(n.getName()) || requested[0].equals(n.getId()))
                    .findFirst().orElseThrow(() -> new NotFoundException("no such network")));
            return inspect;
        });
        when(create.exec()).thenAnswer(call -> new CreateNetworkResponse());
        when(docker.createNetworkCmd()).thenReturn(create);
        when(docker.connectToNetworkCmd()).thenReturn(connect);
        when(docker.disconnectFromNetworkCmd()).thenReturn(disconnect);
        when(docker.removeNetworkCmd(anyString())).thenAnswer(call -> {
            String name = call.getArgument(0);
            removed.add(name);
            existing.removeIf(network -> name.equals(network.getName()));
            return mock(RemoveNetworkCmd.class);
        });
        ListNetworksCmd list = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(list.exec()).thenAnswer(call -> List.copyOf(existing));
        when(docker.listNetworksCmd()).thenReturn(list);
        networks = new BackendNetworks(config, lifecycle, detector, resolver);
        dsql = networks.networkName("dsql");
    }

    @AfterEach
    void forget() {
        BackendNetworks.forgetLookups();
    }

    private void inContainer(String networkMode) {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(resolver.resolveContainerId()).thenReturn(Optional.of(FLOCI));
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(inspect.getHostConfig().getNetworkMode()).thenReturn(networkMode);
        when(command.exec()).thenReturn(inspect);
        when(docker.inspectContainerCmd(FLOCI)).thenReturn(command);
    }

    private Map<String, String> ownedLabels(String service) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, BackendNetworks.COMPONENT);
        labels.put(ContainerStorageHelper.SERVICE_LABEL, service);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        return labels;
    }

    private Network network(String name, Map<String, String> labels, boolean internal, String... endpoints) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getId()).thenReturn(name + "-id");
        when(network.getLabels()).thenReturn(labels);
        when(network.getInternal()).thenReturn(internal);
        Map<String, Network.ContainerNetworkConfig> containers = new LinkedHashMap<>();
        for (String endpoint : endpoints) {
            containers.put(endpoint, new Network.ContainerNetworkConfig());
        }
        when(network.getContainers()).thenReturn(containers);
        existing.add(network);
        return network;
    }

    /** Creating stands the network up, so the inspections after it find it. */
    private void createdAs(boolean internal, String... endpoints) {
        when(create.exec()).thenAnswer(call -> {
            network(dsql, ownedLabels("dsql"), internal, endpoints);
            return new CreateNetworkResponse();
        });
    }

    @Test
    void theOptedInDockerNetworkPinsABackendWithNoNetworkMadeAndNothingJoined() {
        inContainer("compose_default");
        when(config.docker().network()).thenReturn(Optional.of("run-bridge"));
        when(config.docker().backendsOnDockerNetwork()).thenReturn(true);

        assertEquals("run-bridge", networks.network("dsql"));
        assertEquals("run-bridge", networks.network("dsql", Optional.empty()));
        assertEquals("run-bridge", networks.network("dsql", Optional.of(" ")));
        assertFalse(networks.joinsBackendNetwork(Optional.empty()),
                "a pinned network is one Floci is on already, so it joins nothing");

        verify(docker, never()).createNetworkCmd();
        verify(docker, never()).connectToNetworkCmd();
        verify(resolver, never()).membershipChanged();
    }

    @Test
    void aServicesOwnNetworkBeatsTheOptedInOne() {
        inContainer("compose_default");
        when(config.docker().network()).thenReturn(Optional.of("run-bridge"));
        when(config.docker().backendsOnDockerNetwork()).thenReturn(true);

        assertEquals("service-net", networks.network("dsql", Optional.of("service-net")));
        assertEquals(Optional.of("service-net"), networks.pinnedNetwork(Optional.of("service-net")));
        verify(docker, never()).createNetworkCmd();
        verify(docker, never()).connectToNetworkCmd();
    }

    @Test
    void theDockerNetworkAloneLeavesABackendOnItsOwnNetwork() {
        inContainer("compose_default");
        when(config.docker().network()).thenReturn(Optional.of("run-bridge"));
        when(config.docker().backendsOnDockerNetwork()).thenReturn(false);

        assertEquals(Optional.empty(), networks.pinnedNetwork(Optional.empty()),
                "floci.docker.network moves no backend without the opt-in");
        assertTrue(networks.joinsBackendNetwork(Optional.empty()));
    }

    @Test
    void withNothingPinnedFlociStillJoinsTheBackendNetwork() {
        inContainer("compose_default");
        when(config.docker().network()).thenReturn(Optional.empty());

        assertEquals(Optional.empty(), networks.pinnedNetwork(Optional.empty()));
        assertTrue(networks.joinsBackendNetwork(Optional.empty()));
    }

    @Test
    void inAContainerTheNetworkIsInternalAndFlociJoinsIt() {
        inContainer("compose_default");
        createdAs(true);

        assertEquals(dsql, networks.network("dsql"));

        verify(create).withName(dsql);
        verify(create).withDriver("bridge");
        verify(create).withInternal(true);
        verify(create).withLabels(argThat(labels ->
                BackendNetworks.COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                        && "dsql".equals(labels.get(ContainerStorageHelper.SERVICE_LABEL))
                        && ContainerStorageHelper.ownerIdentity(config)
                                .equals(labels.get(ContainerStorageHelper.OWNER_LABEL))));
        verify(connect).withNetworkId(dsql);
        verify(connect).withContainerId(FLOCI);
        verify(connect).exec();
        verify(resolver).membershipChanged();
    }

    // Catches: the network a relay publishes from made internal, which carries no published port, joined by Floci, open
    // to a container that is not a publishing relay, the service's backends among them, or carrying traffic between
    // the relays on it.
    @Test
    void thePublishingNetworkIsRoutedAndOnlyPublishingRelaysJoinItWithoutReachingEachOther() {
        inContainer("compose_default");
        String publishing = networks.networkName("msk") + "-publish";
        when(create.exec()).thenAnswer(call -> {
            network(publishing, ownedLabels("msk-publish"), false);
            return new CreateNetworkResponse();
        });

        assertEquals(publishing, networks.publishingNetwork("msk"));

        verify(create).withName(publishing);
        verify(create).withInternal(false);
        verify(create).withOptions(Map.of("com.docker.network.bridge.enable_icc", "false"));
        verify(docker, never()).connectToNetworkCmd();
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, publishing,
                () -> BackendNetworks.publisherLabels("msk"), "the relay"));
        assertThrows(IllegalArgumentException.class, () -> BackendNetworks.requireMayJoin(docker, publishing,
                () -> BackendNetworks.memberLabels("msk"), "a broker"));
        assertThrows(IllegalArgumentException.class, () -> BackendNetworks.requireMayJoin(docker, publishing,
                () -> BackendNetworks.publisherLabels("mq"), "another service's relay"));
        assertThrows(IllegalArgumentException.class,
                () -> BackendNetworks.requireMayJoin(docker, publishing, Map::of, "a workload"));

        networks.stopManagedContainers();
        assertEquals(List.of(publishing), removed);
    }

    @Test
    void nativelyTheNetworkIsRoutedAndNothingJoinsIt() {
        createdAs(false);

        assertEquals(dsql, networks.network("dsql"));

        verify(create).withInternal(false);
        verify(docker, never()).connectToNetworkCmd();
        verify(resolver, never()).membershipChanged();
    }

    @Test
    void onHostNetworkingFlociCannotJoinSoTheNetworkIsRoutedAsNatively() {
        inContainer("host");
        createdAs(false);

        networks.network("dsql");

        verify(create).withInternal(false);
        verify(docker, never()).connectToNetworkCmd();
    }

    @Test
    void inAContainerDockerCannotFindTheStartFailsNamingTheWaysOut() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(resolver.resolveContainerId()).thenReturn(Optional.of(FLOCI));
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        when(command.exec()).thenThrow(new NotFoundException("no such container"));
        when(docker.inspectContainerCmd(FLOCI)).thenReturn(command);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> networks.network("dsql"));

        assertTrue(failure.getMessage().contains(dsql) && failure.getMessage().contains("hostname")
                && failure.getMessage().contains("docker-network"), failure.getMessage());
        verify(docker, never()).createNetworkCmd();
        assertDoesNotThrow(networks::stopManagedContainers, "teardown still runs");
    }

    @Test
    void inAContainerWithoutAnIdTheStartFailsToo() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(resolver.resolveContainerId()).thenReturn(Optional.empty());

        assertThrows(IllegalStateException.class, () -> networks.network("dsql"));
        assertEquals("ops-network", networks.network("dsql", Optional.of("ops-network")), "the key still works");
    }

    @Test
    void anExistingNetworkThisFlociMadeIsUsedAsItIs() {
        inContainer("compose_default");
        network(dsql, ownedLabels("dsql"), true, FLOCI);
        when(lifecycle.networksOf(FLOCI)).thenReturn(Map.of(dsql, new ContainerNetwork()));

        assertEquals(dsql, networks.network("dsql"));

        verify(docker, never()).createNetworkCmd();
        verify(docker, never()).connectToNetworkCmd();
        assertTrue(removed.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-owner", "other-owner", "other-service", "not-a-backend"})
    void aNetworkOfTheNameThisFlociDidNotMakeForTheServiceIsRefused(String kind) {
        Map<String, String> labels = ownedLabels("dsql");
        switch (kind) {
            case "no-owner" -> labels.remove(ContainerStorageHelper.OWNER_LABEL);
            case "other-owner" -> labels.put(ContainerStorageHelper.OWNER_LABEL, "beta/4566");
            case "other-service" -> labels.put(ContainerStorageHelper.SERVICE_LABEL, "elasticache");
            default -> labels.remove(ContainerStorageHelper.COMPONENT_LABEL);
        }
        network(dsql, labels, false);

        IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> networks.network("dsql"));

        assertTrue(refusal.getMessage().contains(dsql) && refusal.getMessage().contains("docker-network"),
                refusal.getMessage());
        verify(docker, never()).createNetworkCmd();
        assertTrue(removed.isEmpty());
    }

    @Test
    void anInternalNetworkFoundNativelyWithNothingOnItIsMadeRoutedAgain() {
        network(dsql, ownedLabels("dsql"), true);
        createdAs(false);

        networks.network("dsql");

        assertEquals(List.of(dsql), removed);
        verify(create).withInternal(false);
    }

    @Test
    void aRoutedNetworkWithOnlyFlociOnItIsMadeInternalLeavingAndRejoiningIt() {
        inContainer("compose_default");
        network(dsql, ownedLabels("dsql"), false, FLOCI);
        createdAs(true);

        networks.network("dsql");

        InOrder order = inOrder(disconnect, resolver, docker, create, connect);
        order.verify(disconnect).exec();
        order.verify(resolver).membershipChanged();
        order.verify(docker).removeNetworkCmd(dsql);
        order.verify(create).exec();
        order.verify(connect).exec();
        order.verify(resolver).membershipChanged();
    }

    @Test
    void anInternalNetworkStillInUseFailsANativeStart() {
        network(dsql, ownedLabels("dsql"), true, "old-database");

        IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> networks.network("dsql"));

        assertTrue(refusal.getMessage().contains("old-database"), refusal.getMessage());
        assertTrue(removed.isEmpty());
    }

    @Test
    void aRoutedNetworkStillInUseIsKeptInAContainer() {
        inContainer("compose_default");
        network(dsql, ownedLabels("dsql"), false, "old-database");

        assertEquals(dsql, networks.network("dsql"));

        assertTrue(removed.isEmpty());
        verify(docker, never()).createNetworkCmd();
    }

    @Test
    void aBackendsPortIsOnlyExposedOnItsNetworkWhenFlociRunsInAContainer() {
        assertEquals(false, networks.exposesOnlyToItsNetwork(), "natively: published on the host's loopback");
        when(detector.isRunningInContainer()).thenReturn(true);
        assertEquals(true, networks.exposesOnlyToItsNetwork(), "in a container: reached on the backend network");
    }

    @Test
    void flociJoinsItsNetworksOnlyFromAContainerThatCanJoinNetworks() {
        assertFalse(networks.flociJoinsItsNetworks(), "natively");
        inContainer("compose_default");
        assertTrue(networks.flociJoinsItsNetworks(), "in a container on a bridge network");
        inContainer("host");
        assertFalse(networks.flociJoinsItsNetworks(), "in a container on host networking");
    }

    @Test
    void theServicesOwnKeyWinsAndMakesNoNetwork() {
        assertEquals("ops-network", networks.network("dsql", Optional.of("ops-network")));
        assertEquals(dsql, networks.networkName("dsql"));

        verify(docker, never()).createNetworkCmd();
        verify(docker, never()).inspectNetworkCmd();
    }

    @Test
    void anExhaustedAddressPoolNamesTheWaysOut() {
        when(create.exec()).thenThrow(new InternalServerErrorException(
                "could not find an available, non-overlapping IPv4 address pool among the defaults"));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> networks.network("dsql"));

        assertTrue(failure.getMessage().contains("default-address-pools")
                && failure.getMessage().contains("docker-network"), failure.getMessage());
        // The relays' publishing network has no setting of its own: the brokers' does without it.
        IllegalStateException publishing = assertThrows(IllegalStateException.class,
                () -> networks.publishingNetwork("msk"));
        assertTrue(publishing.getMessage().contains("in msk's docker-network setting"), publishing.getMessage());
    }

    @Test
    void namesFollowTheResourceNamespace() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));

        assertEquals(ContainerStorageHelper.dockerName(config, "backend-dsql"), networks.networkName("dsql"));
        assertNotEquals(dsql, networks.networkName("dsql"));
    }

    @Test
    void backendNetworksCarryNoneOfTheLabelsVpcNetworksAreFoundBy() {
        Map<String, String> labels = ownedLabels("dsql");

        assertNotEquals("ec2", labels.get(ContainerStorageHelper.SERVICE_LABEL));
        assertNotEquals("vpc-network", labels.get(ContainerStorageHelper.COMPONENT_LABEL));
        assertTrue(BackendNetworks.isBackendNetwork(labels));
    }

    @Test
    void onlyTheServicesOwnBackendJoinsItsNetwork() {
        network(dsql, ownedLabels("dsql"), false);

        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                () -> BackendNetworks.requireMayJoin(docker, dsql, () -> Map.of("io.floci.service", "lambda"),
                        "container floci-aws-lambda-fn"));
        assertTrue(refusal.getMessage().contains(dsql) && refusal.getMessage().contains("floci-aws-lambda-fn"),
                refusal.getMessage());
        assertThrows(IllegalArgumentException.class, () -> BackendNetworks.requireMayJoin(docker, dsql + "-id",
                () -> BackendNetworks.memberLabels("elasticache"), "container x"));
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, dsql,
                () -> BackendNetworks.memberLabels("dsql"), "container floci-aws-dsql-db"));
    }

    @Test
    void anyOtherNetworkIsJoinedFreelyWithoutReadingTheContainer() {
        network("compose_default", Map.of(), false);

        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, "compose_default", () -> {
            throw new AssertionError("the container's labels are read only for a backend network");
        }, "container x"));
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, "not-made-yet", Map::of, "container x"));
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, "bridge", Map::of, "container x"));
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, null, Map::of, "container x"));
    }

    @Test
    void aNetworkMissingWhenFirstLookedUpIsLookedUpAgainOnceItExists() {
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(docker, dsql, Map::of, "container x"));
        network(dsql, ownedLabels("dsql"), false);

        assertThrows(IllegalArgumentException.class,
                () -> BackendNetworks.requireMayJoin(docker, dsql, Map::of, "container x"));
    }

    @Test
    void unreadableLabelsRefuseABackendShapedNameAndLetOthersThrough() {
        DockerClient unreadable = mock(DockerClient.class);
        when(unreadable.inspectNetworkCmd()).thenThrow(new IllegalStateException("Docker is unreachable"));

        assertThrows(IllegalArgumentException.class,
                () -> BackendNetworks.requireMayJoin(unreadable, "floci-aws-backend-dsql", Map::of, "container x"));
        assertDoesNotThrow(() -> BackendNetworks.requireMayJoin(unreadable, "compose_default", Map::of, "container x"));
    }

    @Test
    void teardownRemovesTheEmptyNetworksThisFlociMadeAndKeepsOthers() {
        inContainer("compose_default");
        network(dsql, ownedLabels("dsql"), true, FLOCI);
        String cache = networks.networkName("elasticache");
        network(cache, ownedLabels("elasticache"), true, FLOCI, "valkey");
        Map<String, String> foreign = ownedLabels("aps");
        foreign.put(ContainerStorageHelper.OWNER_LABEL, "beta/4566");
        network("floci-aws-beta-backend-aps", foreign, true);

        networks.stopManagedContainers();

        assertEquals(List.of(dsql), removed);
        verify(disconnect).withContainerId(FLOCI);
        verify(resolver).membershipChanged();
    }

    @Test
    void teardownRunsAfterTheServicesThatRemoveTheBackends() {
        assertTrue(networks.teardownOrder() > 100, "after ContainerLifecycleManager's own teardown");
    }
}
