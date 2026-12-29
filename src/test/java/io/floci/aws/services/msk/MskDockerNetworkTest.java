package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MSK while Floci runs in a container that has a hostname of its own, as a compose file's {@code hostname:} gives it.
 * Floci finds its own container by the ID Docker otherwise makes the hostname, so it cannot join a backend network
 * then. {@code floci.services.msk.docker-network} names a network Floci is on already.
 */
class MskDockerNetworkTest {

    private static final String HOSTNAME = "my-floci";
    private static final String COMPOSE_NETWORK = "compose_default";

    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.MskServiceConfig msk = mock(EmulatorConfig.MskServiceConfig.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final DockerClient docker = mock(DockerClient.class);
    private final RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
    private final StorageFactory storageFactory = mock(StorageFactory.class);
    private final AccountAwareStorageBackend<MskCluster> clusters = AccountAwareStorageBackend.inMemory("000000000000");
    private RedpandaManager redpandaManager;

    @BeforeEach
    void flociInAContainerDockerDoesNotKnowByItsHostname() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DockerConfig dockerConfig = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(services);
        when(services.msk()).thenReturn(msk);
        when(config.docker()).thenReturn(dockerConfig);
        when(config.storage()).thenReturn(storage);
        when(storage.hostPersistentPath()).thenReturn("");
        when(msk.defaultImage()).thenReturn("redpandadata/redpanda");
        when(dockerConfig.logMaxSize()).thenReturn("10m");
        when(dockerConfig.logMaxFile()).thenReturn("3");
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                "msk-clusters.json".equals(invocation.getArgument(1)) ? clusters
                        : AccountAwareStorageBackend.inMemory("000000000000"));

        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        CurrentContainerNetworkResolver ownContainer = mock(CurrentContainerNetworkResolver.class);
        when(ownContainer.resolveContainerId()).thenReturn(Optional.of(HOSTNAME));
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(lifecycleManager.isDockerReachable()).thenReturn(true);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenThrow(new NotFoundException("no such container"));
        when(docker.inspectContainerCmd(HOSTNAME)).thenReturn(inspect);
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocateAndStart(anyInt(), anyInt(), any())).thenCallRealMethod();
        when(portAllocator.allocate(anyInt(), anyInt())).thenReturn(9301);

        EmbeddedDnsServer dnsServer = mock(EmbeddedDnsServer.class);
        when(dnsServer.getServerIp()).thenReturn(Optional.empty());
        redpandaManager = new RedpandaManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), dnsServer), lifecycleManager,
                mock(ContainerLogStreamer.class), containerDetector, config, regionResolver, portAllocator,
                JacksonConfig.jsonMapper(),
                new BackendNetworks(config, lifecycleManager, containerDetector, ownContainer),
                mock(MskBrokerAddresses.class));
    }

    /** A Floci that starts on the clusters stored so far. */
    private MskService startedFloci() {
        return new MskService(storageFactory, config, regionResolver, redpandaManager,
                mock(MskBrokerAddresses.class), mock(MskClusterKeys.class));
    }

    // Catches: a Floci with a hostname of its own that creates no cluster, or fails its stored ones as it restarts,
    // though MSK's setting names a network it is on.
    @Test
    void theNamedNetworkCreatesAClusterAndRestartsAStoredOne() {
        when(msk.dockerNetwork()).thenReturn(Optional.of(COMPOSE_NETWORK));
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1", Map.of()),
                new ContainerInfo("broker-2", Map.of()));

        MskCluster created = startedFloci().createCluster("orders");
        assertEquals("broker-1", created.getContainerId());
        created.setState(ClusterState.ACTIVE);
        clusters.putForAccount("000000000000", created.getClusterArn(), created);

        startedFloci().restorePersistedRuntime().join();
        MskCluster restarted = clusters.getForAccount("000000000000", created.getClusterArn()).orElseThrow();
        assertEquals("broker-2", restarted.getContainerId());
        assertEquals(ClusterState.REBOOTING_BROKER, restarted.getState(), "ACTIVE once the broker answers");

        ArgumentCaptor<ContainerSpec> brokers = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(2)).createAndStart(brokers.capture());
        for (ContainerSpec broker : brokers.getAllValues()) {
            assertEquals(COMPOSE_NETWORK, broker.networkMode());
            assertEquals(List.of(), broker.joinedNetworks());
        }
        assertEquals(brokers.getAllValues().getFirst().name() + ":9092", restarted.getBootstrapBrokers());
        verify(docker, never()).createNetworkCmd();
        verify(docker, never()).connectToNetworkCmd();
    }

    // Catches: a failure that does not name MSK's setting as the way out.
    @Test
    void withoutTheSettingTheFailureNamesIt() {
        when(msk.dockerNetwork()).thenReturn(Optional.empty());

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> startedFloci().createCluster("orders"));

        assertTrue(failure.getMessage().contains("msk's docker-network setting"), failure.getMessage());
        verify(lifecycleManager, never()).createAndStart(any(ContainerSpec.class));
        assertTrue(clusters.scan(key -> true).isEmpty(), "no cluster is stored");
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any(), eq(0));
    }
}
