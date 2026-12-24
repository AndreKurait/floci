package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.msk.iam.MskIamListeners;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.Iam;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.Sasl;
import io.floci.aws.services.msk.model.Scram;
import io.floci.aws.services.msk.model.Unauthenticated;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ResourceLock(ParallelLocks.PORTS)
class RedpandaManagerTest {

    private static final int KAFKA_PORT = 9092;
    private static final String NETWORK = "floci-aws-backend-msk";
    private static final String PUBLISHING_NETWORK = "floci-aws-backend-msk-publish";
    private static final String BROKER = "floci-aws-msk-abc123";
    private static final String HOST_RELAY = BROKER + "-host-listener";

    @Mock
    private ContainerLifecycleManager lifecycleManager;
    @Mock
    private ContainerLogStreamer logStreamer;
    @Mock
    private ContainerDetector containerDetector;
    @Mock
    private RegionResolver regionResolver;
    @Mock
    private PortAllocator portAllocator;
    @Mock
    private EmulatorConfig config;
    @Mock
    private DockerHostResolver dockerHostResolver;
    @Mock
    private EmbeddedDnsServer embeddedDnsServer;
    @Mock
    private BackendNetworks backendNetworks;
    @Mock
    private MskBrokerAddresses brokerAddresses;

    @TempDir
    Path tempDir;

    RedpandaManager manager;

    private ContainerBuilder containerBuilder;
    private HttpServer adminServer;

    @BeforeEach
    void setUp() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MskServiceConfig msk = mock(EmulatorConfig.MskServiceConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);

        lenient().when(config.services()).thenReturn(services);
        lenient().when(services.msk()).thenReturn(msk);
        lenient().when(docker.network()).thenReturn(Optional.empty());
        lenient().when(msk.defaultImage()).thenReturn("redpandadata/redpanda:v26.3.1");
        lenient().when(msk.kafkaHostPortBase()).thenReturn(9300);
        lenient().when(msk.kafkaHostPortMax()).thenReturn(9399);
        lenient().when(config.docker()).thenReturn(docker);
        lenient().when(docker.logMaxSize()).thenReturn("10m");
        lenient().when(docker.logMaxFile()).thenReturn("3");
        lenient().when(config.storage()).thenReturn(storage);
        lenient().when(storage.hostPersistentPath()).thenReturn(tempDir.toAbsolutePath().toString());

        lenient().when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        // A container a cluster's record names, by its ID, is this Floci's.
        lenient().when(lifecycleManager.ownContainerId(argThat(id -> id != null && !id.startsWith("floci-")), any()))
                .thenAnswer(call -> Optional.of(call.getArgument(0)));
        // The real retry loop, driven by the stubbed allocate() and verified release().
        lenient().when(portAllocator.allocateAndStart(eq(9300), eq(9399), any())).thenCallRealMethod();

        containerBuilder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        manager = managerOn(lifecycleManager);
        // MSK's own backend network, which the broker publishes from, as when Floci runs natively.
        lenient().when(backendNetworks.network("msk", Optional.empty())).thenReturn(NETWORK);
        lenient().when(backendNetworks.networkName("msk")).thenReturn(NETWORK);
        lenient().when(backendNetworks.pinnedNetwork(Optional.empty())).thenReturn(Optional.empty());

        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        lenient().when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        // A cluster's Region is read from its ARN, as RegionResolver reads it, falling back to the default above.
        lenient().when(regionResolver.regionOf(any())).thenCallRealMethod();
        lenient().when(regionResolver.getAccountId()).thenReturn("000000000000");
        lenient().when(regionResolver.getDefaultAccountId()).thenReturn("000000000000");
    }

    private RedpandaManager managerOn(ContainerLifecycleManager lifecycle) {
        return new RedpandaManager(containerBuilder, lifecycle, logStreamer, containerDetector,
                config, regionResolver, portAllocator, JacksonConfig.jsonMapper(), backendNetworks,
                brokerAddresses);
    }

    @AfterEach
    void tearDown() {
        if (adminServer != null) {
            adminServer.stop(0);
        }
    }

    @Test
    void aPersistedVolumeNameIsMountedVerbatim() {
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerInfo("container-1",
                        Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("h", KAFKA_PORT))));
        when(config.storage().hostPersistentPath()).thenReturn("");
        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName("floci-aws-msk-abc123");

        manager.startContainer(cluster);

        verify(lifecycleManager).ensureOwnedVolume("floci-aws-msk-abc123", Map.of());
        verify(lifecycleManager, never()).ensureVolume(any());
        assertEquals("floci-aws-msk-abc123", cluster.getDockerVolumeName(),
                "a persisted volume name must never be rewritten");
    }

    @Test
    void aPreUpgradeClusterMountsItsLegacyVolumeAndKeepsThatName() {
        // No persisted name means a record written before the field existed, so the cluster's
        // data lives in the legacy-prefixed volume. Mounting the current name would silently
        // start an empty broker and strand every topic.
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerInfo("container-2",
                        Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("h", KAFKA_PORT))));
        when(config.storage().hostPersistentPath()).thenReturn("");
        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName(null);

        manager.startContainer(cluster);

        verify(lifecycleManager).ensureOwnedVolume("floci-msk-abc123", Map.of());
        verify(lifecycleManager, never()).ensureOwnedVolume(eq("floci-aws-msk-abc123"), any());
        assertEquals("floci-msk-abc123", cluster.getDockerVolumeName(),
                "the legacy name must be backfilled onto the record, not recomputed each start");
    }

    @Test
    void deletingAPreUpgradeClusterRemovesItsLegacyVolume() {
        when(config.storage().mode()).thenReturn("memory");
        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName(null);

        manager.removeClusterStorage(cluster);

        verify(lifecycleManager).removeOwnedVolume("floci-msk-abc123");
    }

    /** Floci runs in a container that joins MSK's backend network, which is internal then. */
    private void inContainerOnMsksNetwork() {
        lenient().when(containerDetector.isRunningInContainer()).thenReturn(true);
        lenient().when(backendNetworks.joinsBackendNetwork(Optional.empty())).thenReturn(true);
        lenient().when(backendNetworks.publishingNetwork("msk")).thenReturn(PUBLISHING_NETWORK);
        lenient().when(lifecycleManager.ownContainerId(eq(HOST_RELAY), any())).thenReturn(Optional.of("relay-1"));
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        lenient().when(config.services().ec2()).thenReturn(ec2);
        lenient().when(ec2.socatImage()).thenReturn("alpine/socat:1.8.0.3");
    }

    /** {@code floci.docker.backends-on-docker-network} puts the brokers on {@code floci.docker.network}. */
    private void pinnedTo(String network) {
        when(backendNetworks.pinnedNetwork(Optional.empty())).thenReturn(Optional.of(network));
        lenient().when(backendNetworks.network("msk", Optional.empty())).thenReturn(network);
    }

    private void pinnedToNothing() {
        lenient().when(backendNetworks.pinnedNetwork(Optional.empty())).thenReturn(Optional.empty());
        when(backendNetworks.network("msk", Optional.empty())).thenReturn(NETWORK);
    }

    /** What the broker advertises for its VPC listener, after its others. */
    private String vpcListener() {
        return ",vpc://" + MskBrokerAddresses.brokerHost(newCluster(), 1) + ":9092";
    }

    private MskCluster newCluster() {
        MskCluster cluster = new MskCluster("arn:aws:kafka:us-east-1:000000000000:cluster/test-cluster/abc", "test-cluster", "3.6.0");
        cluster.setVolumeId("abc123");
        return cluster;
    }

    private int startFakeAdminServer() throws Exception {
        adminServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        adminServer.createContext("/v1/status/ready", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        adminServer.createContext("/ready", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        adminServer.start();
        return adminServer.getAddress().getPort();
    }

    private MskCluster clusterWithAdminPort(int adminHostPort) {
        when(lifecycleManager.resolveEndpoint("container-id", RedpandaManager.ADMIN_PORT, NETWORK))
                .thenReturn(new EndpointInfo("localhost", adminHostPort));
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:19092");
        return cluster;
    }

    @Test
    void createScramUser() throws Exception {
        int port = startFakeAdminServer();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        adminServer.createContext("/v1/security/users", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] users = "[]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, users.length);
                exchange.getResponseBody().write(users);
                exchange.close();
                return;
            }
            method.set(exchange.getRequestMethod());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        manager.createUser(clusterWithAdminPort(port), "alice", "password");

        assertEquals("POST", method.get());
        assertEquals(Map.of("username", "alice", "password", "password", "algorithm", "SCRAM-SHA-512"),
                JacksonConfig.jsonMapper().readValue(body.get(), Map.class));
    }

    @Test
    void createScramUserUpdatesExistingUser() throws Exception {
        int port = startFakeAdminServer();
        AtomicReference<String> updatePath = new AtomicReference<>();
        AtomicReference<String> updateBody = new AtomicReference<>();
        AtomicReference<String> updateMethod = new AtomicReference<>();
        adminServer.createContext("/v1/security/users", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] users = "[\"alice /+\"]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, users.length);
                exchange.getResponseBody().write(users);
            } else {
                updateMethod.set(exchange.getRequestMethod());
                updatePath.set(exchange.getRequestURI().getRawPath());
                updateBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });

        manager.createUser(clusterWithAdminPort(port), "alice /+", "new-password");

        assertEquals("/v1/security/users/alice%20%2F%2B", updatePath.get());
        assertEquals("PUT", updateMethod.get());
        assertEquals("new-password", JacksonConfig.jsonMapper().readTree(updateBody.get()).get("password").stringValue());
    }

    @Test
    void createScramUserSurfacesBrokerErrorsWithoutLeakingResponse() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] users = "[]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, users.length);
                exchange.getResponseBody().write(users);
                exchange.close();
                return;
            }
            byte[] body = "sensitive-password".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        AwsException error = assertThrows(AwsException.class,
                () -> manager.createUser(clusterWithAdminPort(port), "alice", "sensitive-password"));

        assertEquals("InternalServerErrorException", error.getErrorCode());
        assertFalse(error.getMessage().contains("sensitive-password"));
    }

    @Test
    void deleteScramUser() throws Exception {
        int port = startFakeAdminServer();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        adminServer.createContext("/v1/security/users", exchange -> {
            path.set(exchange.getRequestURI().getRawPath());
            method.set(exchange.getRequestMethod());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        manager.deleteUser(clusterWithAdminPort(port), "alice /+");

        assertEquals("DELETE", method.get());
        assertEquals("/v1/security/users/alice%20%2F%2B", path.get());
    }

    @Test
    void deleteScramUserToleratesAlreadyDeletedUser() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        assertDoesNotThrow(() -> manager.deleteUser(clusterWithAdminPort(port), "alice"));
    }

    @Test
    void checkScramUserExistsReturnsTrueWhenPresent() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            byte[] users = "[\"alice\", \"bob\"]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, users.length);
            exchange.getResponseBody().write(users);
            exchange.close();
        });

        MskCluster cluster = clusterWithAdminPort(port);
        assertTrue(manager.listUsers(cluster).contains("alice"));
    }

    @Test
    void checkScramUserExistsReturnsFalseWhenUserNotFound() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            byte[] users = "[\"bob\"]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, users.length);
            exchange.getResponseBody().write(users);
            exchange.close();
        });

        MskCluster cluster = clusterWithAdminPort(port);
        assertFalse(manager.listUsers(cluster).contains("alice"));
    }

    @Test
    void deleteScramUserReportsBrokerFailure() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        MskCluster cluster = clusterWithAdminPort(port);
        AwsException error = assertThrows(AwsException.class, () -> manager.deleteUser(cluster, "alice"));
        assertEquals("InternalServerErrorException", error.getErrorCode());
    }

    @Test
    void sendAdminRequestRejectsClusterWithoutBroker() {
        AwsException error = assertThrows(AwsException.class, 
            () -> manager.sendAdminRequest(newCluster(), "/v1/security/users", "GET", null));
        assertEquals("ServiceUnavailableException", error.getErrorCode());
    }
    
    @Test
    void adminRequestsReportMissingBrokerWhenEndpointResolutionFails() {
        when(lifecycleManager.resolveEndpoint("container-fail", RedpandaManager.ADMIN_PORT, NETWORK))
                .thenThrow(new NotFoundException("container not found"));

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-fail");
        cluster.setBootstrapBrokers("localhost:19092");

        assertFalse(manager.isReady(cluster));
        AwsException error = assertThrows(AwsException.class, () -> manager.deleteUser(cluster, "alice"));
        assertEquals("ServiceUnavailableException", error.getErrorCode());
        assertEquals("Cluster has no backing Kafka broker.", error.getMessage());
    }

    @Test
    void isReadyPollsTheCorrectAdminReadinessPathInNativeMode() throws Exception {
        int adminHostPort = startFakeAdminServer();

        when(lifecycleManager.resolveEndpoint("container-id", RedpandaManager.ADMIN_PORT, NETWORK))
                .thenReturn(new EndpointInfo("localhost", adminHostPort));

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:19092");

        assertTrue(manager.isReady(cluster),
                "isReady() should report ready once /v1/status/ready answers 200; "
                        + "if it regresses to polling /ready (which always 404s), this assertion fails");
    }

    @Test
    void adminBaseUrlResolvesFromThePersistedContainerIdOnTheBrokersNetworkAfterRestart() {
        pinnedTo("floci-net");
        when(lifecycleManager.resolveEndpoint("container-460", RedpandaManager.ADMIN_PORT, "floci-net"))
                .thenReturn(new EndpointInfo("172.18.0.9", RedpandaManager.ADMIN_PORT));

        // A cluster record as a killed Floci left it: still CREATING, with a host-form bootstrap
        // string, and nothing in this freshly constructed manager's memory about its container.
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-460");
        cluster.setBootstrapBrokers("localhost:9300");

        assertEquals("http://172.18.0.9:9644", manager.adminBaseUrl(cluster),
                "readiness must not depend on in-memory state or on the bootstrap string's format");
    }

    @Test
    void isReadyReportsNotReadyWhenTheContainerIsGone() {
        when(lifecycleManager.resolveEndpoint("container-461", RedpandaManager.ADMIN_PORT, NETWORK))
                .thenThrow(new NotFoundException("No such container: container-461"));

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-461");
        cluster.setBootstrapBrokers("172.18.0.10:9092");

        assertFalse(manager.isReady(cluster),
                "a failed endpoint lookup must not escape into the readiness poller, "
                        + "which would abandon its pass over the remaining clusters");
    }

    // Catches: a natively run broker advertising only the host's address, which a sibling container (a scraper's
    // Kafka exporter) cannot follow after bootstrapping.
    @Test
    void nativeModeAdvertisesTheInternalListenerBesideThePreAllocatedLocalhostAddress() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);

        ContainerInfo info = new ContainerInfo("container-123",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        manager.startContainer(newCluster());

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();

        assertEquals("internal://0.0.0.0:9092,host://0.0.0.0:9093,vpc://0.0.0.0:9094",
                spec.cmd().get(spec.cmd().indexOf("--kafka-addr") + 1));
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertTrue(flagIndex >= 0, "cmd should contain --advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:54321" + vpcListener(),
                spec.cmd().get(flagIndex + 1));

        assertEquals(Integer.valueOf(54321), spec.portBindings().get(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
        assertFalse(spec.portBindings().containsKey(KAFKA_PORT), "the internal listener stays on the Docker network");
        assertTrue(spec.exposedPorts().contains(KAFKA_PORT));
        // The default bridge has no DNS for it: rpk in the broker follows the internal listener's metadata there.
        assertTrue(spec.extraHosts().contains("floci-aws-msk-abc123:127.0.0.1"), String.valueOf(spec.extraHosts()));
    }

    // Catches: a broker published on one specific address advertising localhost, where its port does not answer,
    // so a client that bootstrapped fine is sent somewhere it cannot connect.
    @Test
    void aBrokerPublishedOnOneAddressAdvertisesThatAddress() {
        when(lifecycleManager.defaultPublishedHostIp()).thenReturn("192.168.1.20");
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321).thenReturn(9301);
        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("native",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("192.168.1.20", 54321))));
        manager.startContainer(newCluster());
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("in-container",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.5", KAFKA_PORT))));
        manager.startContainer(newCluster());

        verify(lifecycleManager, times(2)).createAndStart(specCaptor.capture());
        List<String> nativeCmd = specCaptor.getAllValues().get(0).cmd();
        List<String> containerCmd = specCaptor.getAllValues().get(1).cmd();
        assertEquals("internal://floci-aws-msk-abc123:9092,host://192.168.1.20:54321" + vpcListener(),
                nativeCmd.get(nativeCmd.indexOf("--advertise-kafka-addr") + 1));
        assertEquals("internal://floci-aws-msk-abc123:9092,host://192.168.1.20:9301" + vpcListener(),
                containerCmd.get(containerCmd.indexOf("--advertise-kafka-addr") + 1));
    }

    @Test
    void aPinnedNetworkInContainerModeAdvertisesContainerNameOnInternalListenerAndHostPortOnHostListener() {
        pinnedTo("floci-net");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);

        ContainerInfo info = new ContainerInfo("container-456",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.5", KAFKA_PORT)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();

        int listenIndex = spec.cmd().indexOf("--kafka-addr");
        assertTrue(listenIndex >= 0, "cmd should contain --kafka-addr");
        assertEquals("internal://0.0.0.0:9092,host://0.0.0.0:9093,vpc://0.0.0.0:9094", spec.cmd().get(listenIndex + 1));
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertTrue(flagIndex >= 0, "cmd should contain --advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:9301" + vpcListener(),
                spec.cmd().get(flagIndex + 1));

        assertFalse(spec.portBindings().containsKey(KAFKA_PORT),
                "the internal listener stays on the Docker network");
        assertEquals(Integer.valueOf(9301), spec.portBindings().get(RedpandaManager.KAFKA_HOST_LISTENER_PORT),
                "the host listener is published so clients on the Docker host can reach the broker");
        assertTrue(spec.exposedPorts().contains(KAFKA_PORT));
        assertTrue(spec.exposedPorts().contains(RedpandaManager.ADMIN_PORT));
        assertFalse(Files.exists(tempDir.resolve("msk").resolve("test-cluster")),
                "container mode must not create host directories from inside the emulator container");

        assertEquals("floci-aws-msk-abc123:9092", cluster.getBootstrapBrokers(),
                "without a bootstrap hostname, GetBootstrapBrokers names the internal listener the way the "
                        + "broker advertises it, not by the container IP");
    }

    @Test
    void aPinnedNetworkInContainerModeListsBothListenersWhenBootstrapHostnameIsSet() {
        pinnedTo("floci-net");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.of("kafka.local"));
        when(portAllocator.allocate(9300, 9399)).thenReturn(9302);

        ContainerInfo info = new ContainerInfo("container-457",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.6", KAFKA_PORT)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://kafka.local:9302" + vpcListener(),
                spec.cmd().get(flagIndex + 1));
        assertEquals("floci-aws-msk-abc123:9092,kafka.local:9302", cluster.getBootstrapBrokers(),
                "both listeners are listed, the internal one first, so host and sibling-container "
                        + "clients can each discover the broker");
    }

    @Test
    void aPinnedNetworkInContainerModeTreatsBlankBootstrapHostnameAsUnset() {
        pinnedTo("floci-net");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.of("  "));
        when(portAllocator.allocate(9300, 9399)).thenReturn(9305);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("container-459",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.8", KAFKA_PORT))));

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:9305" + vpcListener(),
                spec.cmd().get(flagIndex + 1));
        assertEquals("floci-aws-msk-abc123:9092", cluster.getBootstrapBrokers());
    }

    @Test
    void containerModeReleasesHostListenerPortWhenStartFails() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9303);
        when(lifecycleManager.createAndStart(any())).thenThrow(new RuntimeException("boom"));

        assertThrows(RuntimeException.class, () -> manager.startContainer(newCluster()));

        verify(portAllocator).release(9303);
    }

    @Test
    void releasesHostPortWhenVolumeSetupFailsBeforeStart() {
        when(config.storage().hostPersistentPath()).thenReturn("");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9306);
        doThrow(new RuntimeException("Docker unreachable"))
                .when(lifecycleManager).ensureOwnedVolume("floci-aws-msk-abc123", Map.of());

        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName("floci-aws-msk-abc123");

        assertThrows(RuntimeException.class, () -> manager.startContainer(cluster));

        verify(portAllocator).release(9306);
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void aClusterVolumeThatIsNotThisFlocisIsNotMountedAndTheHostPortIsReleased() {
        when(config.storage().hostPersistentPath()).thenReturn("");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9307);
        doThrow(new IllegalStateException("held by a volume Floci did not create"))
                .when(lifecycleManager).ensureOwnedVolume("floci-aws-msk-abc123", Map.of());

        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName("floci-aws-msk-abc123");

        assertThrows(IllegalStateException.class, () -> manager.startContainer(cluster));

        verify(lifecycleManager, never()).createAndStart(any());
        verify(portAllocator).release(9307);
    }

    @Test
    void tryStartContainerReportsUnavailableWhenNoDaemonAnswers() {
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new RuntimeException("java.net.SocketException: No such file or directory"));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);

        assertFalse(manager.tryStartContainer(newCluster()));
    }

    @Test
    void tryStartContainerPropagatesFailuresWhileTheDaemonIsReachable() {
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new RuntimeException("no such image: redpandadata/redpanda:v26.3.1"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> manager.tryStartContainer(newCluster()));
        assertEquals("no such image: redpandadata/redpanda:v26.3.1", failure.getMessage());
    }

    @Test
    void movesToTheNextHostPortWhenDockerReportsTheChosenOneInUse() {
        // From inside a container, allocate() cannot see a host process holding a port, so the
        // collision only shows up when Docker tries to bind it.
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9307, 9308);
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new RuntimeException("listen tcp4 0.0.0.0:9307: bind: address already in use"))
                .thenReturn(new ContainerInfo("container-461",
                        Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.9", KAFKA_PORT))));

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager, times(2)).createAndStart(specCaptor.capture());
        ContainerSpec retried = specCaptor.getAllValues().get(1);
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:9308" + vpcListener(),
                retried.cmd().get(retried.cmd().indexOf("--advertise-kafka-addr") + 1),
                "the listener args are rebuilt for the new port");
        assertEquals(Integer.valueOf(9308), retried.portBindings().get(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
        assertEquals("container-461", cluster.getContainerId());
        verify(portAllocator).release(9307);
        verify(portAllocator, never()).release(9308);
    }

    @Test
    void stopContainerInContainerModeReleasesHostListenerPort() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9304);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("container-458",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.7", KAFKA_PORT))));

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);
        manager.stopContainer(cluster);

        verify(lifecycleManager).stopAndRemove("container-458", null);
        verify(portAllocator).release(9304);
    }

    @Test
    void startContainerLabelsContainerWithResourceIdentity() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        ContainerInfo info = new ContainerInfo("container-456",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.5", KAFKA_PORT)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        manager.startContainer(newCluster());

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        assertEquals(
                Map.of("io.floci", "aws",
                        "io.floci.service", "msk",
                        "io.floci.resource-id", "test-cluster",
                        "io.floci.account", "000000000000",
                        "io.floci.region", "us-east-1",
                        ContainerStorageHelper.OWNER_LABEL, "0",
                        "io.floci.backend-network", "msk"),
                specCaptor.getValue().labels());
    }

    @Test
    void startContainerUsesAccountAwareLogsAndScopedHostPath() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);

        ContainerInfo info = new ContainerInfo("container-789",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        manager.startContainer(newCluster());

        verify(logStreamer).attachPolledForAccount(eq("000000000000"), eq("container-789"),
                eq("/aws/msk/cluster/test-cluster"), eq("log-stream"), eq("us-east-1"),
                eq("msk:test-cluster"));
        verify(lifecycleManager).createAndStart(specCaptor.capture());
        String hostPath = specCaptor.getValue().binds().get(0).getPath().toString();
        assertTrue(hostPath.contains("000000000000"));
        assertTrue(hostPath.contains("us-east-1"));
    }

    @Test
    void startContainerReusesLegacyHostPathWhenScopedPathIsMissing() throws Exception {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);
        Files.createDirectories(tempDir.resolve("msk").resolve("test-cluster"));

        MskCluster cluster = newCluster();
        cluster.setResourceRegion(null);
        ContainerInfo info = new ContainerInfo("container-legacy",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        assertEquals(tempDir.resolve("msk").resolve("test-cluster").toAbsolutePath(),
                Path.of(specCaptor.getValue().binds().get(0).getPath()).toAbsolutePath());
    }

    @Test
    void startContainerDoesNotReuseLegacyPathForScopedCluster() throws Exception {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);
        Files.createDirectories(tempDir.resolve("msk").resolve("test-cluster"));

        MskCluster cluster = newCluster();
        cluster.setResourceRegion("us-east-1");
        ContainerInfo info = new ContainerInfo("container-scoped",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        assertTrue(Path.of(specCaptor.getValue().binds().get(0).getPath()).toAbsolutePath()
                .toString().contains("000000000000"));
        assertTrue(Path.of(specCaptor.getValue().binds().get(0).getPath()).toAbsolutePath()
                .toString().contains("us-east-1"));
    }

    // Catches: a sibling container sent to a broker name its network does not resolve, with no address to map it to.
    @Test
    void aSiblingReachesTheBrokerByTheNameItAdvertisesAtItsAddressOnTheirNetwork() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-1");
        when(lifecycleManager.resolveContainerNetworkIp("container-1", NETWORK)).thenReturn("172.17.0.4");

        RedpandaManager.SiblingBroker broker = manager.siblingBroker(cluster).orElseThrow();

        assertEquals("floci-aws-msk-abc123:9092", broker.bootstrap());
        assertEquals("172.17.0.4", broker.address());
        cluster.setContainerId(null);
        assertTrue(manager.siblingBroker(cluster).isEmpty(), "no broker runs, so there is nothing to reach");
    }

    // Catches: a relay forwarding to the address of a broker, which Docker gives to another cluster's once that broker
    // is gone, where the name stays the broker's own; or to a name on Docker's default bridge, which resolves none.
    @Test
    void aRelayForwardsToTheBrokersNameExceptWhereNamesDoNotResolve() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-1");
        when(lifecycleManager.resolveContainerNetworkIp(eq("container-1"), any())).thenReturn("172.17.0.4");

        assertEquals(BROKER, manager.siblingBroker(cluster).orElseThrow().relayTarget());

        pinnedTo("compose_default");
        assertEquals(BROKER, manager.siblingBroker(cluster).orElseThrow().relayTarget());

        pinnedTo("bridge");
        assertEquals("172.17.0.4", manager.siblingBroker(cluster).orElseThrow().relayTarget());
    }

    // Catches: a stopped or removed broker answered with a blank address, which a hosts entry cannot hold, and a Docker
    // failure taken for a broker that does not run.
    @Test
    void aStoppedOrRemovedBrokerIsNoneWhileDockerFailuresPropagate() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-1");
        when(lifecycleManager.resolveContainerNetworkIp("container-1", NETWORK)).thenReturn("")
                .thenThrow(new NotFoundException("No such container: container-1"))
                .thenThrow(new IllegalStateException("Docker does not answer"));

        assertTrue(manager.siblingBroker(cluster).isEmpty(), "a stopped container has no address");
        assertTrue(manager.siblingBroker(cluster).isEmpty(), "a removed container runs no broker");
        assertThrows(IllegalStateException.class, () -> manager.siblingBroker(cluster));
    }

    @Test
    void stopContainerReleasesAllocatedKafkaHostPort() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:54321");

        manager.stopContainer(cluster);

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(54321);
    }

    // Catches: a purge that ends while a closed account's broker or its data is still there, with no record of either.
    @Test
    void purgeFailsUntilDockerConfirmsTheBrokerAndItsVolumeRemoved() {
        when(config.storage().mode()).thenReturn("memory");
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        doThrow(new IllegalStateException("Docker is busy")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("container-id", null);

        assertThrows(IllegalStateException.class, () -> manager.purge(cluster));
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(anyString());

        manager.purge(cluster);
        verify(lifecycleManager).removeOwnedVolumeStrict(anyString());
    }

    @Test
    void aMonitoredClusterAlsoWaitsForItsNodeExporterImage() {
        EmulatorConfig.MskServiceConfig msk = config.services().msk();
        when(msk.nodeExporterImage()).thenReturn("prom/node-exporter:v1.13.1");
        lenient().when(lifecycleManager.needsImagePull("prom/node-exporter:v1.13.1")).thenReturn(true);
        MskCluster cluster = newCluster();
        assertFalse(manager.needsImagePull(cluster));

        cluster.setOpenMonitoring(MskBrokerAddressesTest.nodeExporterInBroker());

        assertTrue(manager.needsImagePull(cluster));
        manager.pullImages(cluster);
        verify(lifecycleManager).pullImage("prom/node-exporter:v1.13.1");
    }

    // Catches: a node exporter on its own network, where the broker's address does not reach it, on another port than
    // MSK's open monitoring serves it on, or labelled so it is taken for the broker.
    @Test
    void theNodeExporterAnswersOnTheBrokersAddressOnOpenMonitoringsPort() {
        EmulatorConfig.MskServiceConfig msk = config.services().msk();
        when(msk.nodeExporterImage()).thenReturn("prom/node-exporter:v1.13.1");
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("exporter-1", Map.of()));
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");

        assertEquals("exporter-1", manager.startNodeExporter(cluster));

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();
        assertEquals("prom/node-exporter:v1.13.1", spec.image());
        assertEquals("container:broker-1", spec.networkMode());
        assertEquals(List.of("--web.listen-address=:11002"), spec.cmd());
        assertEquals("node-exporter", spec.labels().get(ContainerStorageHelper.COMPONENT_LABEL));
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-msk-abc123-node-exporter"), eq(true),
                any());
    }

    // Catches: a broker removed from under the node exporter sharing its network namespace, or the exporter left behind.
    @Test
    void stopContainerRemovesTheNodeExporterBeforeTheBroker() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");
        cluster.setNodeExporterContainerId("exporter-1");
        cluster.setBootstrapBrokers("localhost:54321");

        manager.stopContainer(cluster);

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).stopAndRemove("exporter-1", null);
        order.verify(lifecycleManager).stopAndRemove("broker-1", null);
        assertNull(cluster.getNodeExporterContainerId());
    }

    // ── MSK's backend network ────────────────────────────────────────────────────────────

    // Catches: a broker on a network a workload's container is on, or one whose backend network refuses it.
    @Test
    void theBrokerIsOnMsksBackendNetworkAlone() {
        lenient().when(config.docker().network()).thenReturn(Optional.of("floci-net"));
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 9301))));

        manager.startContainer(newCluster());

        ContainerSpec broker = onlyStarted();
        assertEquals(NETWORK, broker.networkMode());
        assertEquals(List.of(), broker.joinedNetworks());
        assertEquals("msk", broker.labels().get(BackendNetworks.MEMBER_LABEL));
    }

    // Catches: a natively run broker publishing a port beside its host listener, or its unauthenticated admin API
    // beyond the host's loopback.
    @Test
    void nativelyOnlyTheHostListenerIsPublishedBeyondLoopback() {
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 9301))));

        manager.startContainer(newCluster());

        ContainerSpec broker = onlyStarted();
        assertEquals(Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, 9301, RedpandaManager.ADMIN_PORT, 0),
                broker.portBindings());
        assertEquals(Set.of(RedpandaManager.ADMIN_PORT), Set.copyOf(broker.loopbackPortBindings()));
    }

    // Catches: a broker's admin API published where a Floci whose Docker daemon is reached over SSH cannot dial it.
    @Test
    void theAdminPortFollowsFlocisOwnListenerWhereALoopbackPublishIsOutOfReach() {
        when(lifecycleManager.loopbackPortsOutOfReach()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("remote", 9301))));

        manager.startContainer(newCluster());

        ContainerSpec broker = onlyStarted();
        assertTrue(broker.portBindings().containsKey(RedpandaManager.ADMIN_PORT));
        assertTrue(broker.loopbackPortBindings().isEmpty(), String.valueOf(broker.loopbackPortBindings()));
    }

    // Catches: a host listener's relay that forwards or publishes another port, forwards elsewhere, routes between its
    // networks, or is on a network besides the brokers' and the one it publishes from; a relay whose port binds another
    // host address than a broker's own publish would; and a broker that publishes a port itself then, or may join the
    // relays' publishing network.
    @Test
    void inAContainerARelayPublishesTheHostListenerAndNothingElse() {
        inContainerOnMsksNetwork();
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("relay-1", Map.of()),
                new ContainerInfo("broker-1", Map.of()));
        MskCluster cluster = newCluster();

        manager.startContainer(cluster);

        ArgumentCaptor<ContainerSpec> started = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(2)).createAndStart(started.capture());
        ContainerSpec relay = started.getAllValues().get(0);
        assertEquals(HOST_RELAY, relay.name());
        assertEquals("alpine/socat:1.8.0.3", relay.image());
        assertEquals(List.of("socat"), relay.entrypoint());
        assertEquals(List.of(SocatTcpRelay.listen(9093), SocatTcpRelay.connect(BROKER, 9093)), relay.cmd());
        assertEquals(Map.of(9093, 9301), relay.portBindings());
        assertBindsWhereFlocisOwnPortDoes(relay);
        assertEquals(PUBLISHING_NETWORK, relay.networkMode());
        assertEquals(List.of(NETWORK), relay.joinedNetworks());
        assertEquals(Map.of("net.ipv4.ip_forward", "0"), relay.linuxOptions().networkSysctls());
        assertEquals("msk", relay.labels().get(BackendNetworks.MEMBER_LABEL));
        assertEquals("msk-publish", relay.labels().get(BackendNetworks.PUBLISHER_LABEL));
        assertEquals("host-listener", relay.labels().get(ContainerStorageHelper.COMPONENT_LABEL));
        ContainerSpec broker = started.getAllValues().get(1);
        assertFalse(broker.labels().containsKey(BackendNetworks.PUBLISHER_LABEL), String.valueOf(broker.labels()));
        assertEquals(NETWORK, broker.networkMode());
        assertEquals(Map.of(), broker.portBindings());
        assertEquals("broker-1", cluster.getContainerId());
    }

    // Catches: a broker served in its VPC also published on the Docker host, where every container that reaches the
    // host reaches it whatever its VPC, though GetBootstrapBrokers does not say so; or its create waiting on a relay it
    // has not got.
    @Test
    void inAContainerABrokerServedInItsVpcHasNoHostListener() {
        inContainerOnMsksNetwork();
        when(brokerAddresses.inVpc(any())).thenReturn(true);
        lenient().when(lifecycleManager.needsImagePull("alpine/socat:1.8.0.3")).thenReturn(true);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1", Map.of()));
        MskCluster cluster = newCluster();
        cluster.setBootstrapBrokers("localhost:9300");

        assertFalse(manager.needsImagePull(cluster));
        manager.startContainer(cluster);

        ContainerSpec broker = onlyStarted();
        assertEquals(BROKER, broker.name());
        assertEquals("internal://0.0.0.0:9092,vpc://0.0.0.0:9094",
                broker.cmd().get(broker.cmd().indexOf("--kafka-addr") + 1));
        assertEquals("internal://" + BROKER + ":9092" + vpcListener(),
                broker.cmd().get(broker.cmd().indexOf("--advertise-kafka-addr") + 1));
        assertEquals(Map.of(), broker.portBindings());
        assertFalse(broker.exposedPorts().contains(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
        verify(backendNetworks, never()).publishingNetwork(any());
        verifyNoInteractions(portAllocator);

        assertNull(cluster.getBootstrapBrokers(), "an earlier start's host listener is not reported");
        assertTrue(manager.isOutOfReach(cluster), "nothing serves it yet");
        manager.reportInVpc(cluster, List.of("b-1.orders:9092"), List.of());
        assertEquals("b-1.orders:9092", cluster.getBootstrapBrokers());
        assertFalse(manager.isOutOfReach(cluster));
    }

    // Catches: a host listener that was asked for by its hostname left out, or a native Floci's clients on the Docker
    // host, or the ones on a network the operator chose, losing theirs.
    @Test
    void aBrokerServedInItsVpcKeepsAHostListenerWhereItIsAskedFor() {
        inContainerOnMsksNetwork();
        // Lenient, as each case below decides before the broker's VPC is asked about.
        lenient().when(brokerAddresses.inVpc(any())).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("any",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 9301))));
        MskCluster cluster = newCluster();

        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.of("kafka.local"));
        manager.startContainer(cluster);
        assertEquals("kafka.local:9301", cluster.getBootstrapBrokers());

        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.empty());
        pinnedTo("compose_default");
        when(backendNetworks.joinsBackendNetwork(Optional.empty())).thenReturn(false);
        manager.startContainer(cluster);
        assertEquals(BROKER + ":9092", cluster.getBootstrapBrokers());

        pinnedToNothing();
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        manager.startContainer(cluster);
        assertEquals("localhost:9301", cluster.getBootstrapBrokers());

        ArgumentCaptor<ContainerSpec> started = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(4)).createAndStart(started.capture());
        assertEquals(List.of(HOST_RELAY, BROKER, BROKER, BROKER),
                started.getAllValues().stream().map(ContainerSpec::name).toList());
        for (int publisher : List.of(0, 2, 3)) {
            assertEquals(9301, started.getAllValues().get(publisher).portBindings()
                    .get(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
        }
    }

    // Catches: brokers left on the shared network's setting, or on MSK's own network, when MSK's names another.
    @Test
    void msksOwnDockerNetworkSettingPlacesTheBroker() {
        Optional<String> named = Optional.of("compose_default");
        when(config.services().msk().dockerNetwork()).thenReturn(named);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(backendNetworks.pinnedNetwork(named)).thenReturn(named);
        when(backendNetworks.network("msk", named)).thenReturn("compose_default");
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1", Map.of()));
        MskCluster cluster = newCluster();

        manager.startContainer(cluster);

        assertEquals("compose_default", onlyStarted().networkMode());
        assertEquals(BROKER + ":9092", cluster.getBootstrapBrokers());
        manager.siblingBroker(cluster);
        verify(lifecycleManager).resolveContainerNetworkIp("broker-1", "compose_default");
    }

    /** No address of its own for the host listener's port, so Docker gets {@code PublishedPortAddress}'s for it. */
    private static void assertBindsWhereFlocisOwnPortDoes(ContainerSpec publisher) {
        assertEquals(Map.of(), publisher.portBindingHostIps());
        assertFalse(publisher.loopbackPortBindings().contains(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
    }

    // Catches: one cluster's published port forwarded to another cluster's broker, as two accounts' of one name.
    @Test
    void eachClustersHostRelayForwardsToItsOwnBroker() {
        inContainerOnMsksNetwork();
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301, 9302);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("any", Map.of()));
        MskCluster neighbour = new MskCluster("arn:aws:kafka:us-east-1:111111111111:cluster/test-cluster/def",
                "test-cluster", "3.6.0");
        neighbour.setVolumeId("def456");

        manager.startContainer(newCluster());
        manager.startContainer(neighbour);

        ArgumentCaptor<ContainerSpec> started = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(4)).createAndStart(started.capture());
        List<ContainerSpec> specs = started.getAllValues();
        assertNotEquals(specs.get(1).name(), specs.get(3).name());
        for (int relay : List.of(0, 2)) {
            assertEquals(List.of(SocatTcpRelay.listen(9093), SocatTcpRelay.connect(specs.get(relay + 1).name(), 9093)),
                    specs.get(relay).cmd());
        }
    }

    private static MskCluster withAuthentication(MskCluster cluster, Boolean scram, Boolean iam,
                                                 Boolean unauthenticated) {
        ClientAuthentication authentication = new ClientAuthentication();
        authentication.setSasl(new Sasl());
        if (scram != null) {
            authentication.getSasl().setScram(new Scram());
            authentication.getSasl().getScram().setEnabled(scram);
        }
        if (iam != null) {
            authentication.getSasl().setIam(new Iam());
            authentication.getSasl().getIam().setEnabled(iam);
        }
        if (unauthenticated != null) {
            authentication.setUnauthenticated(new Unauthenticated());
            authentication.getUnauthenticated().setEnabled(unauthenticated);
        }
        cluster.setClientAuthentication(authentication);
        return cluster;
    }

    private String listenersOf(MskCluster cluster) {
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 9301))));

        manager.startContainer(cluster);

        List<String> cmd = onlyStarted().cmd();
        return cmd.get(cmd.indexOf("--kafka-addr") + 1);
    }

    // Catches: a cluster with SCRAM on and unauthenticated access off, or left unset, that answers a client without
    // credentials at an address clients are given; and one whose bridge, on MSK's own network, cannot read it.
    @ParameterizedTest
    @CsvSource(value = {"null,null", "null,false", "true,null", "false,false"}, nullValues = "null")
    void aClusterThatTakesOnlyScramClientsAsksForSaslOnEveryListenerClientsAreGiven(Boolean iam,
                                                                                    Boolean unauthenticated) {
        MskCluster cluster = withAuthentication(newCluster(), true, iam, unauthenticated);

        assertEquals("internal://0.0.0.0:9092,host://0.0.0.0:9093|sasl,vpc://0.0.0.0:9094|sasl",
                listenersOf(cluster));
        assertEquals(Optional.of(BROKER + ":9092"), manager.internalBootstrap(cluster));
    }

    // Catches: the one listener the clients of a broker without a host listener are given left without SASL.
    @Test
    void aBrokerWithoutAHostListenerAsksForSaslAtItsVpcAddresses() {
        inContainerOnMsksNetwork();
        when(brokerAddresses.inVpc(any())).thenReturn(true);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1", Map.of()));

        manager.startContainer(withAuthentication(newCluster(), true, null, null));

        List<String> cmd = onlyStarted().cmd();
        assertEquals("internal://0.0.0.0:9092,vpc://0.0.0.0:9094|sasl", cmd.get(cmd.indexOf("--kafka-addr") + 1));
    }

    // Catches: SASL asked of the clients of a cluster that lets them in without, or that has no SCRAM users.
    @ParameterizedTest
    @CsvSource(value = {"true,null,true", "false,null,null", "null,true,null", "null,null,null"}, nullValues = "null")
    void aClusterThatAlsoTakesOtherClientsAsksForNoSasl(Boolean scram, Boolean iam, Boolean unauthenticated) {
        assertEquals("internal://0.0.0.0:9092,host://0.0.0.0:9093,vpc://0.0.0.0:9094",
                listenersOf(withAuthentication(newCluster(), scram, iam, unauthenticated)));
    }

    // Catches: Floci passing an IAM client's requests on to a listener that asks for SASL, or to one it does not reach
    // where it runs.
    @Test
    void flociReachesAnIamClustersBrokerOnAListenerThatAsksForNoCredentials() {
        RedpandaManager.SiblingBroker named = new RedpandaManager.SiblingBroker(BROKER, 9092, "172.30.0.4", true);
        MskCluster iam = withAuthentication(newCluster(), null, true, null);
        MskCluster both = withAuthentication(newCluster(), true, true, null);
        iam.setBootstrapBrokers("localhost:9301");
        both.setBootstrapBrokers("localhost:9302");

        assertEquals(Optional.of(new MskIamListeners.Broker("localhost", 9301)), manager.brokerForIam(iam, named));
        assertEquals(Optional.of(new MskIamListeners.Broker("172.30.0.4", 9092)), manager.brokerForIam(both, named),
                "the host listener asks for SCRAM");
        assertEquals(Optional.empty(), manager.brokerForIam(withAuthentication(newCluster(), true, false, null), named),
                "no IAM");

        inContainerOnMsksNetwork();
        assertEquals(Optional.of(new MskIamListeners.Broker(BROKER, 9092)), manager.brokerForIam(iam, named));
        assertEquals(Optional.of(new MskIamListeners.Broker(BROKER, 9092)), manager.brokerForIam(both, named));

        pinnedTo("floci-net");
        assertEquals(Optional.of(new MskIamListeners.Broker(BROKER, 9092)), manager.brokerForIam(iam, named));
        assertEquals(Optional.empty(), manager.brokerForIam(both, named), "every listener asks for SCRAM");
    }

    // Catches: a cluster taken for one that checks IAM clients alone while it lets others in, or the other way round.
    @ParameterizedTest
    @CsvSource(value = {"null,true,null,true", "false,true,false,true", "true,true,null,false", "null,true,true,false",
            "null,false,null,false", "true,null,null,false", "null,null,null,false"}, nullValues = "null")
    void aClusterRequiresIamWhereItTakesNothingElse(Boolean scram, Boolean iam, Boolean unauthenticated,
                                                    boolean required) {
        assertEquals(required, RedpandaManager.requiresIam(withAuthentication(newCluster(), scram, iam,
                unauthenticated)));
        assertFalse(RedpandaManager.requiresIam(newCluster()));
    }

    // Catches: a cluster only IAM clients reach taken for one without a broker, or an address of an earlier start kept.
    @Test
    void aClusterOnlyIamClientsReachIsInReach() {
        inContainerOnMsksNetwork();
        when(brokerAddresses.inVpc(any())).thenReturn(true);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1", Map.of()));
        MskCluster cluster = withAuthentication(newCluster(), null, true, null);
        manager.startContainer(cluster);
        assertTrue(manager.isOutOfReach(cluster));

        manager.reportInVpc(cluster, List.of(), List.of("b-1.orders:9098", "b-2.orders:9098"));

        assertNull(cluster.getBootstrapBrokers());
        assertEquals("b-1.orders:9098,b-2.orders:9098", cluster.getBootstrapBrokersSaslIam());
        assertFalse(manager.isOutOfReach(cluster));
        manager.startContainer(cluster);
        assertNull(cluster.getBootstrapBrokersSaslIam());
    }

    // Catches: a listener open to every container on the network the brokers are pinned to, which clients are given
    // there, left without SASL; and a bridge started for it that could only be refused.
    @Test
    void onAPinnedNetworkTheInternalListenerAsksForSaslTooAndNoBridgeReadsIt() {
        pinnedTo("floci-net");
        MskCluster cluster = withAuthentication(newCluster(), true, null, null);

        assertEquals("internal://0.0.0.0:9092|sasl,host://0.0.0.0:9093|sasl,vpc://0.0.0.0:9094|sasl",
                listenersOf(cluster));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> manager.internalBootstrap(cluster));
        assertTrue(refused.getMessage().contains("floci.services.msk.docker-network"), refused.getMessage());
        assertTrue(refused.getMessage().contains("floci.docker.backends-on-docker-network"), refused.getMessage());
    }

    // Catches: the admin API, which makes the users a SCRAM cluster's broker checks, or another of its listeners that
    // asks for no credentials, answering outside the broker's container, on the network it is on or a published port;
    // and one of them moved for a cluster without SCRAM, whose admin API Floci calls over the network.
    @ParameterizedTest
    @CsvSource(value = {"false,null,null", "false,null,true", "true,null,null", "true,floci-net,null",
            "true,floci-net,true"}, nullValues = "null")
    void whatCouldChangeAScramClustersUsersAnswersOnlyInItsBrokersContainer(boolean inContainer, String pinned,
                                                                            Boolean unauthenticated) {
        if (inContainer) {
            inContainerOnMsksNetwork();
        }
        if (pinned != null) {
            pinnedTo(pinned);
            when(backendNetworks.joinsBackendNetwork(Optional.empty())).thenReturn(false);
        }
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("any",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 9301))));

        manager.startContainer(withAuthentication(newCluster(), true, null, unauthenticated));
        manager.startContainer(newCluster());

        ArgumentCaptor<ContainerSpec> started = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, atLeast(2)).createAndStart(started.capture());
        List<ContainerSpec> brokers = started.getAllValues().stream()
                .filter(container -> BROKER.equals(container.name())).toList();
        assertEquals(2, brokers.size());
        List<String> onLoopback = List.of("--set", "redpanda.admin=[{\"address\":\"127.0.0.1\",\"port\":9644}]",
                "--rpc-addr", "127.0.0.1:33145", "--pandaproxy-addr", "127.0.0.1:8082",
                "--schema-registry-addr", "127.0.0.1:8081");
        List<String> scram = brokers.getFirst().cmd();
        assertEquals(onLoopback, scram.subList(scram.size() - onLoopback.size(), scram.size()));
        assertEquals(Set.of(KAFKA_PORT, RedpandaManager.KAFKA_VPC_LISTENER_PORT,
                RedpandaManager.KAFKA_HOST_LISTENER_PORT), reachablePorts(brokers.getFirst()));

        assertFalse(brokers.getLast().cmd().contains("--set"), String.valueOf(brokers.getLast().cmd()));
        assertTrue(reachablePorts(brokers.getLast()).contains(RedpandaManager.ADMIN_PORT));
    }

    private static Set<Integer> reachablePorts(ContainerSpec container) {
        Set<Integer> ports = new HashSet<>(container.exposedPorts());
        ports.addAll(container.portBindings().keySet());
        ports.addAll(container.loopbackPortBindings());
        return ports;
    }

    private MskCluster runningScramCluster() {
        MskCluster cluster = withAuthentication(newCluster(), true, null, null);
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:9301");
        return cluster;
    }

    // Catches: Floci calling a SCRAM cluster's admin API over the network, where it does not answer; a password in an
    // argument of the command, which Docker reports in its events; and an answer read as another status or body.
    @Test
    void flociManagesAScramClustersUsersFromInsideItsBrokersContainer() {
        DockerClient docker = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        List<List<String>> envs = new ArrayList<>();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "container-id", List.of(0L),
                "[\"alice /+\"]\n200", "", envs);
        MskCluster cluster = runningScramCluster();

        assertTrue(manager.isReady(cluster));
        assertEquals(Set.of("alice /+"), manager.listUsers(cluster));
        assertEquals(List.of(), envs);
        manager.createUser(cluster, "alice /+", "pass \"word\"");
        manager.deleteUser(cluster, "alice /+");

        assertEquals(List.of(
                List.of("curl", "--silent", "--noproxy", "*", "--max-time", "1", "--globoff", "--path-as-is",
                        "--request", "GET", "--write-out", "\n%{http_code}",
                        "http://127.0.0.1:9644/v1/status/ready"),
                List.of("curl", "--silent", "--noproxy", "*", "--max-time", "5", "--globoff", "--path-as-is",
                        "--request", "GET", "--write-out", "\n%{http_code}",
                        "http://127.0.0.1:9644/v1/security/users"),
                List.of("curl", "--silent", "--noproxy", "*", "--max-time", "5", "--globoff", "--path-as-is",
                        "--request", "GET", "--write-out", "\n%{http_code}",
                        "http://127.0.0.1:9644/v1/security/users"),
                List.of("sh", "-c", "printf %s \"$FLOCI_ADMIN_BODY\" | \"$@\"", "sh",
                        "curl", "--silent", "--noproxy", "*", "--max-time", "5", "--globoff", "--path-as-is",
                        "--request", "PUT", "--write-out", "\n%{http_code}",
                        "--header", "Content-Type: application/json", "--data-binary", "@-",
                        "http://127.0.0.1:9644/v1/security/users/alice%20%2F%2B"),
                List.of("curl", "--silent", "--noproxy", "*", "--max-time", "5", "--globoff", "--path-as-is",
                        "--request", "DELETE", "--write-out", "\n%{http_code}",
                        "http://127.0.0.1:9644/v1/security/users/alice%20%2F%2B")), commands);
        String body = envs.getFirst().getFirst();
        assertTrue(body.startsWith("FLOCI_ADMIN_BODY="), "the variable the command reads");
        assertEquals(Map.of("username", "alice /+", "password", "pass \"word\"", "algorithm", "SCRAM-SHA-512"),
                JacksonConfig.jsonMapper().readValue(body.substring(body.indexOf('=') + 1), Map.class));
        assertEquals(1, envs.size(), "only the request that has a body is given one");
        verify(lifecycleManager, never()).resolveEndpoint(any(), anyInt(), any());
    }

    // Catches: a request that got no answer, or an HTTP error, read as a success; and the answer, which can hold a
    // password, in the error.
    @ParameterizedTest
    @CsvSource({"7,'\n000',ServiceUnavailableException", "127,'curl: not found',ServiceUnavailableException",
            "0,'no status',ServiceUnavailableException", "0,'secret\n500',InternalServerErrorException"})
    void aScramClustersAdminRequestWithoutASuccessfulAnswerFails(long exitCode, String output, String error) {
        DockerClient docker = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        ContainerExecStubs.completeEveryExec(docker, "container-id", exitCode, output, "secret");
        MskCluster cluster = runningScramCluster();

        assertFalse(manager.isReady(cluster));
        AwsException failure = assertThrows(AwsException.class, () -> manager.deleteUser(cluster, "alice"));
        assertEquals(error, failure.getErrorCode());
        assertFalse(failure.getMessage().contains("secret"), failure.getMessage());
    }

    // Catches: a broker container that is gone reported as anything but a cluster without a broker.
    @Test
    void aScramClusterWhoseContainerIsGoneIsNotReadyAndTakesNoUsers() {
        DockerClient docker = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(docker.execCreateCmd("container-id")).thenThrow(new NotFoundException("container not found"));
        MskCluster cluster = runningScramCluster();

        assertFalse(manager.isReady(cluster));
        AwsException failure = assertThrows(AwsException.class, () -> manager.deleteUser(cluster, "alice"));
        assertEquals("ServiceUnavailableException", failure.getErrorCode());
        assertEquals("Cluster has no backing Kafka broker.", failure.getMessage());
    }

    // Catches: a relay left holding a host port for a broker that did not start.
    @Test
    void aBrokerThatDoesNotStartTakesItsHostRelayWithIt() {
        inContainerOnMsksNetwork();
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("relay-1", Map.of()))
                .thenThrow(new IllegalStateException("no broker"));

        assertThrows(IllegalStateException.class, () -> manager.startContainer(newCluster()));

        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        verify(portAllocator).release(9301);
    }

    // Catches: a published relay left listening on the Docker host by a create that failed, as Docker did not remove it
    // then, or did run it though its start failed: no cluster names it once the create is undone.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHostRelayAFailedCreateLeftIsStoppedAndRemovedByTheRetry(boolean relayStarted) {
        inContainerOnMsksNetwork();
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        if (relayStarted) {
            when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("relay-1", Map.of()))
                    .thenThrow(new IllegalStateException("no broker"));
        } else {
            when(lifecycleManager.createAndStart(any())).thenThrow(new IllegalStateException("start reply lost"));
        }
        doThrow(new IllegalStateException("Docker is busy")).when(lifecycleManager).removeIfExistsStrict("relay-1");
        MskCluster failed = newCluster();

        assertThrows(IllegalStateException.class, () -> manager.startContainer(failed));
        verify(lifecycleManager).stop("relay-1", 0);
        manager.stopContainer(failed);
        verify(lifecycleManager, times(2)).stop("relay-1", 0);

        doNothing().when(lifecycleManager).removeIfExistsStrict("relay-1");
        doReturn(new ContainerInfo("any", Map.of())).when(lifecycleManager).createAndStart(any());
        MskCluster retry = newCluster();
        retry.setVolumeId("def456");
        manager.startContainer(retry);
        manager.startContainer(retry);

        verify(lifecycleManager, times(3)).removeIfExistsStrict("relay-1");
    }

    // Catches: a stopping cluster still published while its node exporter and broker go.
    @Test
    void aStoppingClusterWithdrawsItsHostRelayFirst() {
        inContainerOnMsksNetwork();
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");
        cluster.setNodeExporterContainerId("exporter-1");

        manager.stopContainer(cluster);

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeIfExistsStrict("relay-1");
        order.verify(lifecycleManager).stopAndRemove("exporter-1", null);
        order.verify(lifecycleManager).stopAndRemove("broker-1", null);
    }

    // Catches: a broker left running because Docker could not say which container is Floci's own, which only decides
    // whether a relay publishes it.
    @Test
    void aStoppingClustersBrokerIsRemovedWhateverDockerSaysOfFlocisContainer() {
        inContainerOnMsksNetwork();
        lenient().when(backendNetworks.joinsBackendNetwork(any()))
                .thenThrow(new IllegalStateException("Docker is busy"));
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");

        manager.stopContainer(cluster);

        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        verify(lifecycleManager).stopAndRemove("broker-1", null);
    }

    // Catches: a relay an earlier Floci left holding the name or the host port its cluster's next one needs.
    @Test
    void aStartRemovesTheHostRelayAnEarlierFlociLeft() {
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("broker-1",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 9301))));

        manager.startContainer(newCluster());

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq(HOST_RELAY), eq(true), any());
        order.verify(lifecycleManager).createAndStart(any());
    }

    // Catches: a start that removes a container this Floci did not make, or the undoing of that start that does.
    @ParameterizedTest
    @ValueSource(strings = {HOST_RELAY, BROKER})
    void aStartFailsOnAnotherFlocisContainerUnderItsNamesAndNothingRemovesIt(String name) {
        inContainerOnMsksNetwork();
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "msk");
        RedpandaManager onSharedDaemon = managerOn(SharedDaemon.lifecycleOn(docker));
        MskCluster copied = newCluster();
        copied.setContainerId(SharedDaemon.HELD_ID);

        SharedDaemon.assertRefusesToStart(docker, name, () -> onSharedDaemon.startContainer(newCluster()));
        onSharedDaemon.stopContainer(newCluster());
        SharedDaemon.assertRefusesToStart(docker, name, () -> onSharedDaemon.startContainer(copied));
    }

    // Catches: a stop, a change of settings or a closed account's purge that removes the running broker or node
    // exporter of the Floci whose state was copied to this one.
    @Test
    void anotherFlocisContainersThatACopiedRecordNamesStay() {
        when(config.storage().mode()).thenReturn("memory");
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(BROKER, "msk");
        RedpandaManager onSharedDaemon = managerOn(SharedDaemon.lifecycleOn(docker));
        MskCluster monitored = newCluster();
        monitored.setNodeExporterContainerId(SharedDaemon.HELD_ID);
        MskCluster copied = newCluster();
        copied.setContainerId(SharedDaemon.HELD_ID);

        SharedDaemon.assertLeavesAlone(docker, SharedDaemon.HELD_ID, () -> onSharedDaemon.stopContainer(monitored));
        SharedDaemon.assertLeavesAlone(docker, SharedDaemon.HELD_ID, () -> onSharedDaemon.stopContainer(copied));
        onSharedDaemon.requireStopped(copied);
        onSharedDaemon.purge(copied);

        verify(docker, never()).stopContainerCmd(anyString());
        verify(docker, never()).removeContainerCmd(anyString());
    }

    // Catches: settings stored for a broker that Docker did not confirm removed.
    @Test
    void aBrokerMustBeConfirmedRemovedBeforeItsSettingsChange() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");
        doThrow(new IllegalStateException("Docker is busy")).doNothing()
                .when(lifecycleManager).removeIfExistsStrict("broker-1");

        assertThrows(IllegalStateException.class, () -> manager.requireStopped(cluster));
        manager.requireStopped(cluster);
    }

    @Test
    void aNodeExporterDoesNotReplaceAnotherFlocisContainer() {
        String name = BROKER + "-node-exporter";
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "msk");

        SharedDaemon.assertRefusesToStart(docker, name,
                () -> managerOn(SharedDaemon.lifecycleOn(docker)).startNodeExporter(newCluster()));
    }

    // Catches: a stop that removes a host listener's relay this Floci did not make.
    @Test
    void aStopLeavesAnotherFlocisContainerUnderItsHostRelaysName() {
        inContainerOnMsksNetwork();
        lenient().when(lifecycleManager.ownContainerId(eq(HOST_RELAY), any())).thenReturn(Optional.empty());
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");

        manager.stopContainer(cluster);

        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).stop(anyString(), anyInt());
        verify(lifecycleManager).stopAndRemove("broker-1", null);
    }

    // Catches: a restart after an update that fails on the broker this Floci itself left before it set owner labels.
    @Test
    void aStartRemovesTheBrokerItsRecordNamesFromBeforeOwnerLabels() {
        DockerClient docker = SharedDaemon.holding(BROKER, Map.of(ContainerStorageHelper.SERVICE_LABEL, "msk"));
        when(portAllocator.allocate(9300, 9399)).thenThrow(new IllegalStateException("no port left"));
        MskCluster recorded = newCluster();
        recorded.setContainerId(SharedDaemon.HELD_ID);

        // Past the leftover, the start ends at its port.
        IllegalStateException ended = assertThrows(IllegalStateException.class,
                () -> managerOn(SharedDaemon.lifecycleOn(docker)).startContainer(recorded));

        assertEquals("no port left", ended.getMessage());
        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    // Catches: a client given an address only the brokers' network reaches, or not given one it can reach.
    @Test
    void theBootstrapBrokersAreTheOnesAClientReaches() {
        List<String> inVpc = List.of("b-1.orders:9092", "b-2.orders:9092");
        inContainerOnMsksNetwork();
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("container-1", Map.of()));
        MskCluster cluster = newCluster();

        manager.startContainer(cluster);
        assertEquals("localhost:9301", cluster.getBootstrapBrokers(), "served nowhere else");
        manager.reportInVpc(cluster, List.of(), List.of());
        assertEquals("localhost:9301", cluster.getBootstrapBrokers(), "no broker is served in its VPC");

        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.of("kafka.local"));
        manager.startContainer(cluster);
        manager.reportInVpc(cluster, inVpc, List.of());
        assertEquals("b-1.orders:9092,b-2.orders:9092,kafka.local:9301", cluster.getBootstrapBrokers());
    }

    // Catches: natively, the host's address moved from the front, where Floci and callers that read one entry find it,
    // or the port it holds not released once the brokers' names in their VPC follow it.
    @Test
    void nativelyTheHostListenerStaysFirstAndItsPortIsReleased() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");
        cluster.setBootstrapBrokers("localhost:54321");

        manager.reportInVpc(cluster, List.of("b-1.orders:9092"), List.of());
        assertEquals("localhost:54321,b-1.orders:9092", cluster.getBootstrapBrokers());

        manager.stopContainer(cluster);
        verify(portAllocator).release(54321);
        verify(portAllocator, never()).release(9092);
    }

    @Test
    void aBridgeOnTheBrokersNetworkBootstrapsFromTheInternalListenerOnceABrokerRuns() {
        MskCluster cluster = newCluster();
        assertTrue(manager.internalBootstrap(cluster).isEmpty());

        cluster.setContainerId("broker-1");

        assertEquals(Optional.of(BROKER + ":9092"), manager.internalBootstrap(cluster));
    }

    // Catches: the first cluster's create waiting on the download of its host relay's image.
    @Test
    void aClusterWithAHostRelayAlsoWaitsForTheRelaysImage() {
        inContainerOnMsksNetwork();
        lenient().when(lifecycleManager.needsImagePull("alpine/socat:1.8.0.3")).thenReturn(true);

        assertTrue(manager.needsImagePull(newCluster()));
        manager.pullImages(newCluster());

        verify(lifecycleManager).pullImage("alpine/socat:1.8.0.3");
    }

    private ContainerSpec onlyStarted() {
        ArgumentCaptor<ContainerSpec> started = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(started.capture());
        return started.getValue();
    }

    // Catches: a listing taken from another field than the one rpk prints the name in, or output that is no JSON list,
    // or a list with an entry naming nothing, read as a broker with nothing (or less) in it, which would leave what the
    // missing entry names undecided by the policy.
    @Test
    void whatRpkListsIsReadByTheFieldNamingEachEntry() {
        assertEquals(Optional.of(List.of("__consumer_offsets", "orders")), RedpandaManager.names(
                JacksonConfig.jsonMapper(), "[{\"name\":\"__consumer_offsets\",\"partitions\":3,\"replicas\":1},"
                        + "{\"name\":\"orders\",\"partitions\":1,\"replicas\":1}]", "name"));
        assertEquals(Optional.of(List.of("payments-g1")), RedpandaManager.names(JacksonConfig.jsonMapper(),
                "[{\"broker\":0,\"group\":\"payments-g1\",\"state\":\"Empty\",\"type\":\"classic\"}]", "group"));
        assertEquals(Optional.of(List.of()), RedpandaManager.names(JacksonConfig.jsonMapper(), "[]", "group"));
        for (String output : List.of("", "unable to connect", "{\"name\":\"orders\"}", "null",
                "[{\"name\":\"orders\"},{\"partitions\":1}]", "[{\"name\":\"orders\"},{\"name\":7}]", "[\"orders\"]")) {
            assertEquals(Optional.empty(), RedpandaManager.names(JacksonConfig.jsonMapper(), output, "name"), output);
        }
    }
}
