package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A cluster is ACTIVE once the certificate data of its node's kubeconfig has been read. Its service and its manager
 * are the real ones, over a Docker daemon whose containers answer what each test gives them.
 */
class EksClusterCertificateDataTest {

    private static final String NODE = "cid-1";
    private static final String VOLUME = "floci-eks-demo";
    private static final String KUBECONFIG = "clusters:\n- cluster:\n    certificate-authority-data: Q0E=\n";

    private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private EksClusterManager manager;
    private EksService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.EksServiceConfig eks = mock(EmulatorConfig.EksServiceConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(config.storage()).thenReturn(storage);
        when(services.eks()).thenReturn(eks);
        when(services.iam()).thenReturn(mock(EmulatorConfig.IamServiceConfig.class));
        when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(eks.apiServerBasePort()).thenReturn(6440);
        when(eks.apiServerMaxPort()).thenReturn(6499);
        when(eks.dockerNetwork()).thenReturn(Optional.empty());
        when(eks.endpointMode()).thenReturn("host");
        // The node outlives the service, as it does a Floci that is stopped.
        when(eks.keepRunningOnShutdown()).thenReturn(true);

        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(lifecycleManager.isDockerReachable()).thenReturn(true);
        when(lifecycleManager.tryVolumePresent(anyString())).thenReturn(Optional.of(false));
        when(lifecycleManager.create(any())).thenReturn(NODE);
        when(lifecycleManager.startCreated(any(), any())).thenReturn(new ContainerInfo(NODE, Map.of()));
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
        manager = spy(EksClusterManagers.create(containerBuilder, lifecycleManager, mock(ContainerDetector.class),
                portAllocator, mock(DockerHostResolver.class), mock(EcrRegistryManager.class), config,
                mock(RegionResolver.class)));
        doAnswer(invocation -> ready.get()).when(manager).isReady(any());

        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                        ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
            }
        };
        service = new EksService(storageFactory, config, new RegionResolver("us-east-1", "000000000000"), manager,
                null, new EksOidcService(storageFactory, JacksonConfig.jsonMapper()),
                mock(EksAccessEntryService.class));
    }

    @AfterEach
    void shutdown() {
        service.shutdown();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "clusters:\n- cluster:\n    certificate-authority-data:\n"})
    void aNewClusterIsActiveOnceItsCertificateDataIsRead(String unread) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName("demo");
        request.setRoleArn("arn:aws:iam::000000000000:role/eks-role");
        service.createCluster(request);
        ready.set(true);
        nodeAnswers(unread);

        service.pollClusterReadiness();

        assertCluster(ClusterStatus.CREATING, "");

        nodeAnswers(KUBECONFIG);
        service.pollClusterReadiness();

        assertCluster(ClusterStatus.ACTIVE, "Q0E=");
    }

    /**
     * A cluster an earlier version of Floci left ACTIVE without its certificate data may have the user's data on its
     * volume. Without a value, Docker doesn't say whether the volume stands.
     */
    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = true)
    void aClusterStoredActiveWithoutCertificateDataKeepsItsVolumeWhenItsNodeExits(Boolean volumeStands) {
        Cluster cluster = storeActiveClusterWithoutCertificateData();
        when(lifecycleManager.findByName(VOLUME)).thenReturn(Optional.of(survivingNode()));
        when(lifecycleManager.adopt(NODE, List.of(6443), Optional.empty()))
                .thenReturn(new ContainerInfo(NODE, Map.of(), Map.of(6443, 6440)));
        when(lifecycleManager.probeContainer(NODE)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycleManager.tryVolumePresent(VOLUME)).thenReturn(Optional.ofNullable(volumeStands));
        Map<String, String> ownLabels = manager.dataVolumeIdentity(cluster);
        when(lifecycleManager.tryVolumeLabels(VOLUME)).thenReturn(Optional.of(ownLabels));
        nodeAnswers(KUBECONFIG);
        service.init();

        manager.onNodeContainerExit(cluster, NODE, 1);

        verify(lifecycleManager, never()).removeOwnedVolumeStrict(anyString());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        assertCluster(ClusterStatus.ACTIVE, "");

        ready.set(true);
        service.pollClusterReadiness();

        assertCluster(ClusterStatus.ACTIVE, "Q0E=");
    }

    /** One created while no Docker answered is ACTIVE without certificate data too, and gets its first node now. */
    @Test
    void aClusterStoredActiveWithoutADataVolumeIsCreatingUntilItsFirstNodeIsReady() {
        storeActiveClusterWithoutCertificateData();
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.empty());
        nodeAnswers(KUBECONFIG);

        service.init();

        assertCluster(ClusterStatus.CREATING, "");

        ready.set(true);
        service.pollClusterReadiness();

        assertCluster(ClusterStatus.ACTIVE, "Q0E=");
    }

    private void nodeAnswers(String output) {
        ContainerExecStubs.completeEveryExec(dockerClient, NODE, 0L, output, "");
    }

    private void assertCluster(ClusterStatus status, String certificateData) {
        Cluster cluster = service.describeCluster("demo");
        assertEquals(status, cluster.getStatus());
        assertEquals(certificateData, cluster.getCertificateAuthority().getData());
    }

    @SuppressWarnings("unchecked")
    private Cluster storeActiveClusterWithoutCertificateData() {
        Cluster cluster = new Cluster();
        cluster.setName("demo");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/demo");
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setCreatedAt(Instant.parse("2026-12-31T10:00:00Z"));
        cluster.setCertificateAuthority(new CertificateAuthority(""));
        cluster.setDockerName(VOLUME);
        ((AccountAwareStorageBackend<Cluster>) stores.get("eks-clusters.json"))
                .putForAccount("000000000000", "us-east-1::demo", cluster);
        return cluster;
    }

    private static Container survivingNode() {
        return JacksonConfig.jsonMapper().readValue("{\"Id\":\"" + NODE + "\",\"Labels\":{\"io.floci.service\":\"eks\","
                + "\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\"}}",
                Container.class);
    }
}
