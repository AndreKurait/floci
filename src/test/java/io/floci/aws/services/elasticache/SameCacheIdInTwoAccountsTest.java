package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A cache id is taken within one account alone, so a cache that another account creates, fails to create, deletes or
 * restores under the same id leaves the first one's container and proxy as they are.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SameCacheIdInTwoAccountsTest {

    private static final String FIRST = "000000000000";
    private static final String SECOND = "111111111111";
    private static final String THIRD = "222222222222";

    /** The containers that run, by name, each as the account and the resource its labels name. */
    private final Map<String, String> running = new ConcurrentHashMap<>();
    private final Map<String, String> nameById = new ConcurrentHashMap<>();
    private final Set<String> proxies = ConcurrentHashMap.newKeySet();
    private final AtomicInteger started = new AtomicInteger();
    private final Map<String, AccountAwareStorageBackend<?>> stores = new ConcurrentHashMap<>();
    private final RequestContext caller = new RequestContext();
    private final ContainerLogStreamer logs = mock(ContainerLogStreamer.class);
    private ServerSocket cache;
    private boolean startsFail;
    private ElastiCacheService service;
    private ElastiCacheMemcachedService memcached;

    @BeforeEach
    void start() throws IOException {
        cache = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread server = new Thread(this::answerReadinessProbes);
        server.setDaemon(true);
        server.start();
        startFloci();
    }

    @AfterEach
    void stop() throws IOException {
        cache.close();
    }

    @Test
    void aReplicationGroupRunsBesideAnotherAccountsOfTheSameId() {
        as(FIRST, () -> service.createReplicationGroup(group("orders")));
        as(SECOND, () -> service.createReplicationGroup(group("orders")));
        assertRunning(FIRST + "/orders", SECOND + "/orders");
        assertEquals(2, proxies.size(), proxies::toString);

        as(SECOND, () -> service.deleteReplicationGroup("orders"));
        assertRunning(FIRST + "/orders");
        assertEquals(1, proxies.size(), proxies::toString);
    }

    @Test
    void aFailedCreateLeavesAnotherAccountsCacheOfTheSameIdRunning() {
        as(FIRST, () -> service.createReplicationGroup(group("orders")));
        as(FIRST, () -> service.createReplicationGroup(clusterModeGroup("shards")));
        as(FIRST, () -> service.createCacheCluster(cluster("sessions", "redis")));
        as(FIRST, () -> memcached.createCacheCluster(cluster("pages", "memcached")));
        List<String> before = List.copyOf(running.values());
        Set<String> proxiesBefore = Set.copyOf(proxies);

        startsFail = true;
        as(SECOND, () -> assertThrows(IllegalStateException.class,
                () -> service.createReplicationGroup(group("orders"))));
        as(SECOND, () -> assertThrows(IllegalStateException.class,
                () -> service.createReplicationGroup(clusterModeGroup("shards"))));
        as(SECOND, () -> assertThrows(IllegalStateException.class,
                () -> service.createCacheCluster(cluster("sessions", "redis"))));
        as(SECOND, () -> assertThrows(IllegalStateException.class,
                () -> memcached.createCacheCluster(cluster("pages", "memcached"))));

        assertRunning(before.toArray(String[]::new));
        assertEquals(proxiesBefore, proxies);
    }

    @Test
    void theNodesOfAClusterModeGroupRunBesideAnotherAccountsOfTheSameId() {
        as(FIRST, () -> service.createReplicationGroup(clusterModeGroup("shards")));
        as(SECOND, () -> service.createReplicationGroup(clusterModeGroup("shards")));
        assertRunning(FIRST + "/shards-0001-001", FIRST + "/shards-0002-001",
                SECOND + "/shards-0001-001", SECOND + "/shards-0002-001");
        assertEquals(4, proxies.size(), proxies::toString);
        assertEquals(4, service.runningGroups().stream().flatMap(group -> group.nodes().stream())
                .map(ElastiCacheService.EngineNode::proxyKey).filter(proxies::contains).distinct().count());

        as(FIRST, () -> service.deleteReplicationGroup("shards"));
        assertRunning(SECOND + "/shards-0001-001", SECOND + "/shards-0002-001");
        assertEquals(2, proxies.size(), proxies::toString);
    }

    @Test
    void aCacheClusterRunsBesideAnotherAccountsOfTheSameId() {
        as(FIRST, () -> service.createCacheCluster(cluster("sessions", "redis")));
        as(SECOND, () -> service.createCacheCluster(cluster("sessions", "redis")));
        assertRunning(FIRST + "/sessions", SECOND + "/sessions");
        assertEquals(2, proxies.size(), proxies::toString);

        as(FIRST, () -> service.deleteCacheCluster("sessions"));
        assertRunning(SECOND + "/sessions");
        assertEquals(1, proxies.size(), proxies::toString);
    }

    @Test
    void aMemcachedClusterRunsBesideAnotherAccountsOfTheSameId() {
        as(FIRST, () -> memcached.createCacheCluster(cluster("pages", "memcached")));
        as(SECOND, () -> memcached.createCacheCluster(cluster("pages", "memcached")));
        assertRunning(FIRST + "/pages", SECOND + "/pages");

        as(SECOND, () -> memcached.deleteCacheCluster("pages"));
        assertRunning(FIRST + "/pages");
    }

    /** Floci takes an id AWS would not, so one that begins like another account's cache is still a cache of its own. */
    @Test
    void anIdThatBeginsWithAnAccountIsNotTheOtherAccountsCache() {
        as(SECOND, () -> service.createReplicationGroup(group("orders")));
        as(FIRST, () -> service.createReplicationGroup(group(SECOND + "_orders")));
        assertRunning(FIRST + "/" + SECOND + "_orders", SECOND + "/orders");

        as(FIRST, () -> service.deleteReplicationGroup(SECOND + "_orders"));
        assertRunning(SECOND + "/orders");
        assertEquals(1, proxies.size(), proxies::toString);
    }

    @Test
    void theLogOfACacheGoesToItsOwnAccountUnderItsOwnId() {
        as(SECOND, () -> service.createReplicationGroup(group("orders")));
        as(SECOND, () -> memcached.createCacheCluster(cluster("pages", "memcached")));

        verify(logs).attachPolledForAccount(eq(SECOND), anyString(), eq("/aws/elasticache/cluster/orders/engine-log"),
                any(), eq("us-east-1"), anyString());
        verify(logs).attachPolledForAccount(eq(SECOND), anyString(), eq("/aws/elasticache/cluster/pages/engine-log"),
                any(), eq("us-east-1"), anyString());
    }

    /** An IAM token names the cache by the id its owner knows. */
    @Test
    void theProxyOfAnotherAccountsCacheTakesTokensForItsOwnId() {
        ElastiCacheProxyManager manager = spy(new ElastiCacheProxyManager(null, null));
        doNothing().when(manager).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any(), anyString());

        manager.startProxy(SECOND + "_orders", AuthMode.IAM, 16379, "127.0.0.1", 6379, null);

        verify(manager).startProxy(eq(SECOND + "_orders"), eq(AuthMode.IAM), eq(16379), eq("127.0.0.1"), eq(6379),
                isNull(), eq("orders"));
    }

    @Test
    void closingAnAccountStopsItsOwnCachesAlone() {
        for (String account : List.of(FIRST, SECOND, THIRD)) {
            as(account, () -> service.createReplicationGroup(group("orders")));
            as(account, () -> service.createReplicationGroup(clusterModeGroup("shards")));
            as(account, () -> service.createCacheCluster(cluster("sessions", "redis")));
            as(account, () -> memcached.createCacheCluster(cluster("pages", "memcached")));
        }

        service.purgeAccount(SECOND);
        memcached.purgeAccount(SECOND);

        assertRunning(FIRST + "/orders", FIRST + "/shards-0001-001", FIRST + "/shards-0002-001",
                FIRST + "/sessions", FIRST + "/pages",
                THIRD + "/orders", THIRD + "/shards-0001-001", THIRD + "/shards-0002-001",
                THIRD + "/sessions", THIRD + "/pages");
        assertEquals(8, proxies.size(), proxies::toString);
    }

    @Test
    void theCachesOfEveryAccountComeBackAfterARestart() {
        for (String account : List.of(FIRST, SECOND)) {
            as(account, () -> service.createReplicationGroup(group("orders")));
            as(account, () -> service.createReplicationGroup(clusterModeGroup("shards")));
            as(account, () -> service.createCacheCluster(cluster("sessions", "redis")));
        }
        running.clear();
        proxies.clear();
        startFloci();

        service.restorePersistedRuntime().join();

        assertRunning(FIRST + "/orders", FIRST + "/shards-0001-001", FIRST + "/shards-0002-001", FIRST + "/sessions",
                SECOND + "/orders", SECOND + "/shards-0001-001", SECOND + "/shards-0002-001", SECOND + "/sessions");
        assertEquals(8, proxies.size(), proxies::toString);
    }

    /**
     * A version that named every account's containers after the cache alone left one behind when it did not shut down:
     * the first account's cache can be running in it, so the second account's comes back beside it.
     */
    @Test
    void aCacheOfAnEarlierVersionComesBackBesideTheContainerThatHasItsBareId() {
        as(SECOND, () -> service.createReplicationGroup(group("orders")));
        running.clear();
        proxies.clear();
        running.put("floci-aws-valkey-orders", FIRST + "/orders of an earlier version");
        startFloci();

        service.restorePersistedRuntime().join();

        assertRunning(FIRST + "/orders of an earlier version", SECOND + "/orders");
        assertEquals("floci-aws-valkey-orders", running.entrySet().stream()
                .filter(container -> container.getValue().startsWith(FIRST)).findFirst().orElseThrow().getKey());
    }

    private void assertRunning(String... caches) {
        assertEquals(List.of(caches).stream().sorted().toList(), running.values().stream().sorted().toList());
    }

    private void as(String account, Runnable request) {
        caller.setAccountId(account);
        try {
            request.run();
        } finally {
            caller.setAccountId(FIRST);
        }
    }

    /** A Floci over the stores and the Docker daemon of this test: a new one is Floci restarted. */
    private void startFloci() {
        caller.setAccountId(FIRST);
        @SuppressWarnings("unchecked")
        Instance<RequestContext> callers = mock(Instance.class);
        when(callers.get()).thenReturn(caller);
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any())).thenAnswer(inv -> stores.computeIfAbsent(
                inv.getArgument(1), file -> new AccountAwareStorageBackend<>(new InMemoryStorage<>(), callers, FIRST)));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elasticache().proxyBasePort()).thenReturn(16379);
        when(config.services().elasticache().proxyMaxPort()).thenReturn(16399);
        when(config.services().elasticache().defaultImage()).thenReturn("valkey/valkey:8");
        when(config.services().elasticache().defaultMemcachedImage()).thenReturn("memcached:1.6");
        when(config.services().elasticache().dockerNetwork()).thenReturn(Optional.empty());
        when(config.services().elasticache().containerMemoryMb()).thenReturn(Optional.empty());
        when(config.services().elasticache().containerCpuUnits()).thenReturn(Optional.empty());
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        RegionResolver regions = new RegionResolver("us-east-1", FIRST);
        ContainerLifecycleManager docker = docker();
        ContainerBuilder containers = containers();
        ElastiCacheMemcachedContainerManager memcachedContainers = new ElastiCacheMemcachedContainerManager(containers,
                docker, logs, mock(ContainerDetector.class), config, regions);
        ElastiCacheProvisioningIds provisioningIds = new ElastiCacheProvisioningIds();
        service = new ElastiCacheService(new ElastiCacheContainerManager(containers, docker,
                logs, mock(ContainerDetector.class), config, regions,
                mock(BackendNetworks.class)), memcachedContainers, proxyManager(), mock(ValkeyClusterFormation.class),
                storage, config, mock(Ec2Service.class), regions, mock(KmsService.class),
                mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));
        memcached = new ElastiCacheMemcachedService(memcachedContainers, storage, config, provisioningIds, regions);
    }

    private ElastiCacheProxyManager proxyManager() {
        ElastiCacheProxyManager manager = mock(ElastiCacheProxyManager.class);
        doAnswer(inv -> proxies.add(inv.getArgument(0))).when(manager)
                .startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
        doAnswer(inv -> proxies.remove(inv.<String>getArgument(0))).when(manager).stopProxy(anyString());
        return manager;
    }

    /** Builds specifications whose image is the container's name, for {@link #docker} to run it under. */
    private ContainerBuilder containers() {
        ContainerBuilder containers = mock(ContainerBuilder.class);
        when(containers.newContainer(anyString())).thenAnswer(newContainer -> {
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
            Map<String, String> identity = new ConcurrentHashMap<>();
            when(builder.withName(anyString())).thenAnswer(inv -> {
                identity.put("name", inv.getArgument(0));
                return builder;
            });
            when(builder.withLabels(any())).thenAnswer(inv -> {
                identity.putAll(inv.<Map<String, String>>getArgument(0));
                return builder;
            });
            when(builder.build()).thenAnswer(inv -> {
                nameById.put(identity.get("name"),
                        identity.get("io.floci.account") + "/" + identity.get("io.floci.resource-id"));
                return new ContainerSpec(identity.get("name"));
            });
            return builder;
        });
        return containers;
    }

    private ContainerLifecycleManager docker() {
        ContainerLifecycleManager docker = mock(ContainerLifecycleManager.class);
        when(docker.isDockerReachable()).thenReturn(true);
        when(docker.createAndStartEphemeral(any())).thenAnswer(inv -> {
            if (startsFail) {
                throw new IllegalStateException("the image does not run");
            }
            String name = inv.<ContainerSpec>getArgument(0).image();
            assertTrue(running.putIfAbsent(name, nameById.get(name)) == null, name + " is in use");
            String id = "container-" + started.incrementAndGet();
            nameById.put(id, name);
            EndpointInfo endpoint = new EndpointInfo("127.0.0.1", cache.getLocalPort());
            return new ContainerInfo(id, Map.of(6379, endpoint, 11211, endpoint));
        });
        doAnswer(inv -> running.remove(inv.<String>getArgument(0))).when(docker)
                .removeIfFlociCreatedExistsStrict(anyString(), anyBoolean(), any());
        when(docker.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean()))
                .thenAnswer(inv -> running.remove(nameById.get(inv.<String>getArgument(0))) != null);
        doAnswer(inv -> running.remove(nameById.get(inv.<String>getArgument(0)))).when(docker)
                .stopAndRemoveStrict(any(), any(), anyInt(), anyBoolean());
        return docker;
    }

    private void answerReadinessProbes() {
        while (!cache.isClosed()) {
            try (Socket probe = cache.accept()) {
                byte[] request = new byte[1024];
                int length = probe.getInputStream().read(request);
                boolean version = new String(request, 0, Math.max(length, 0), StandardCharsets.UTF_8)
                        .startsWith("version");
                probe.getOutputStream().write((version ? "VERSION 1.6.0\r\n" : "+PONG\r\n")
                        .getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // The probe or the test has ended.
            }
        }
    }

    private static ElastiCacheService.CreateReplicationGroupRequest group(String id) {
        return new ElastiCacheService.CreateReplicationGroupRequest(id, "test", AuthMode.NO_AUTH, null, "us-east-1",
                null, null, null, null, null, null, null, null, null, null, null, null,
                ReplicationGroupSettings.defaults(), Map.of(), null, null);
    }

    private static ElastiCacheService.CreateReplicationGroupRequest clusterModeGroup(String id) {
        return new ElastiCacheService.CreateReplicationGroupRequest(id, "test", AuthMode.NO_AUTH, null, "us-east-1",
                "valkey", "8.2", "cache.t4g.micro", "default.valkey8.cluster.on", null, null, 2, 0, null, false,
                null, null, ReplicationGroupSettings.defaults(), Map.of(), null, null);
    }

    private static ElastiCacheService.CreateCacheClusterRequest cluster(String id, String engine) {
        return new ElastiCacheService.CreateCacheClusterRequest(id, engine, null, null, 1, null, AuthMode.NO_AUTH,
                null, null, null, null, null, null, null, null, null, null, null, "us-east-1", Map.of());
    }
}
