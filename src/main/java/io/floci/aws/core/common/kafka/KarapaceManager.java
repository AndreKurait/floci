package io.floci.aws.core.common.kafka;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.Sleeper;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerHostResolver;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Starts, on demand, a Karapace REST Proxy sidecar fronting a Kafka {@code bootstrap.servers}
 * target, so Pipes can poll a Kafka source over plain HTTP ({@link KafkaRestClient}) instead
 * of embedding {@code kafka-clients} in Floci itself. See #2916.
 *
 * <p>One container is started per distinct target and reused for the life of this process:
 * {@link #ensureStarted} is safe to call concurrently, including repeatedly for the same target
 * (multiple Pipes reading the same cluster share one Karapace instance).
 *
 * <p>The proxy asks its callers for no credentials, so the ones that front an MSK cluster's broker
 * ({@link #ensureStartedForMsk}) are where the broker is: on MSK's backend network
 * ({@link BackendNetworks}), which no workload's container joins, and on no other. Those for a
 * broker the user runs are on {@code floci.docker.network}, where they reach it, and never
 * front an MSK cluster: the two kinds are told apart even for the same address.
 */
@ApplicationScoped
public class KarapaceManager implements ContainerTeardown, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(KarapaceManager.class);
    private static final int REST_PORT = 8082;
    private static final String MSK = "msk";
    static final Duration READY_TIMEOUT = Duration.ofSeconds(30);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final PortAllocator portAllocator;
    private final DockerHostResolver dockerHostResolver;
    private final BackendNetworks backendNetworks;
    private final Duration readyTimeout;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final Map<Target, URI> restBaseUriByTarget = new ConcurrentHashMap<>();
    private final Map<Target, ManagedContainer> containersByTarget = new ConcurrentHashMap<>();
    /** The accounts purged since Floci started or was last reset, whose clusters no proxy starts for any more. */
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();
    private final Object lifecycleLock = new Object();
    private int activeStarts;
    private CompletableFuture<Void> startsDrained = CompletableFuture.completedFuture(null);
    private CompletableFuture<Void> teardown;

    private record ManagedContainer(String id, int hostPort) {
    }

    /**
     * What a proxy fronts.
     *
     * @param bootstrapServers the brokers' addresses, as the proxy's container reaches them
     * @param msk              whether they are an MSK cluster's, on MSK's backend network
     * @param accountId        the MSK cluster's account; null for brokers the user runs, which are no account's
     */
    private record Target(String bootstrapServers, boolean msk, String accountId) {

        /** Names the proxy's container; an MSK cluster's is never that of another broker at the same address. */
        String key() {
            return Digests.sha256Hex(msk ? MSK + ":" + bootstrapServers : bootstrapServers).substring(0, 16);
        }
    }

    @Inject
    KarapaceManager(ContainerBuilder containerBuilder,
                    ContainerLifecycleManager lifecycleManager,
                    ContainerDetector containerDetector,
                    EmulatorConfig config,
                    PortAllocator portAllocator,
                    DockerHostResolver dockerHostResolver,
                    BackendNetworks backendNetworks) {
        this(containerBuilder, lifecycleManager, containerDetector, config, portAllocator, dockerHostResolver,
                backendNetworks, READY_TIMEOUT, System::nanoTime, Thread::sleep);
    }

    KarapaceManager(ContainerBuilder containerBuilder,
                    ContainerLifecycleManager lifecycleManager,
                    ContainerDetector containerDetector,
                    EmulatorConfig config,
                    PortAllocator portAllocator,
                    DockerHostResolver dockerHostResolver,
                    BackendNetworks backendNetworks,
                    Duration readyTimeout) {
        this(containerBuilder, lifecycleManager, containerDetector, config, portAllocator, dockerHostResolver,
                backendNetworks, readyTimeout, System::nanoTime, Thread::sleep);
    }

    /** For tests that decide when the readiness timeout runs out: the elapsed-time source and the pause. */
    KarapaceManager(ContainerBuilder containerBuilder,
                    ContainerLifecycleManager lifecycleManager,
                    ContainerDetector containerDetector,
                    EmulatorConfig config,
                    PortAllocator portAllocator,
                    DockerHostResolver dockerHostResolver,
                    BackendNetworks backendNetworks,
                    Duration readyTimeout,
                    LongSupplier nanoTime,
                    Sleeper sleeper) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
        this.portAllocator = portAllocator;
        this.dockerHostResolver = dockerHostResolver;
        this.backendNetworks = backendNetworks;
        this.readyTimeout = readyTimeout;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    /** The proxy for brokers the user runs, started if it is not. */
    public URI ensureStarted(String bootstrapServers) {
        return ensureStarted(new Target(bootstrapServers, false, null));
    }

    /**
     * The proxy for an MSK cluster's broker, started if it is not, on MSK's backend network alone.
     *
     * @param clusterArn        the cluster's ARN
     * @param internalBootstrap the broker's listener on that network, {@code <container name>:9092}
     */
    public URI ensureStartedForMsk(String clusterArn, String internalBootstrap) {
        return ensureStarted(new Target(internalBootstrap, true, AwsArnUtils.accountOrDefault(clusterArn, null)));
    }

    private URI ensureStarted(Target target) {
        synchronized (lifecycleLock) {
            if (teardown != null) {
                throw new IllegalStateException("Karapace containers are being stopped");
            }
            if (activeStarts++ == 0) {
                startsDrained = new CompletableFuture<>();
            }
        }
        try {
            requireNotPurged(target);
            return restBaseUriByTarget.computeIfAbsent(target, this::startContainer);
        } finally {
            CompletableFuture<Void> drained = null;
            synchronized (lifecycleLock) {
                if (--activeStarts == 0) {
                    drained = startsDrained;
                }
            }
            if (drained != null) {
                drained.complete(null);
            }
        }
    }

    private URI startContainer(Target target) {
        ManagedContainer pending = containersByTarget.get(target);
        if (pending != null) {
            stopContainer(target, pending);
        }
        EmulatorConfig.KafkaRestBridgeConfig bridgeConfig = config.services().pipes().kafkaRestBridge();
        String targetKey = target.key();
        String containerName = ContainerStorageHelper.resourceName(config, "pipes-kafka-rest", targetKey, targetKey);

        lifecycleManager.removeIfExists(containerName);

        String brokers = target.msk() ? target.bootstrapServers() : resolveForContainer(target.bootstrapServers());
        List<String> env = List.of(
                "KARAPACE_HOST=0.0.0.0",
                "KARAPACE_PORT=" + REST_PORT,
                "KARAPACE_BOOTSTRAP_URI=" + brokers,
                "KARAPACE_ADVERTISED_PROTOCOL=http");

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(bridgeConfig.defaultImage())
                .withName(containerName)
                .withLogRotation()
                // The image's default entrypoint (plain `python3`) does nothing; karapace_rest_proxy
                // is the REST Proxy's own dedicated process, config-driven entirely by KARAPACE_* env.
                .withEntrypoint(List.of("/venv/bin/karapace_rest_proxy"))
                .withEnv(env)
                // Shared by every Pipe reading this bootstrap target, in any account or region,
                // so the identity names the service only.
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("pipes", null, null, null))
                .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, "pipes-kafka-rest-bridge"));
        if (target.msk()) {
            specBuilder.withNetworkMode(backendNetworks.network(MSK, config.services().msk().dockerNetwork()))
                    .withLabels(BackendNetworks.memberLabels(MSK));
        } else {
            // Native Linux Docker does not auto-inject host.docker.internal the way Docker
            // Desktop does, and resolveForContainer rewrites a host-local broker to exactly
            // that alias, so the sidecar needs the host-gateway mapping to resolve it.
            specBuilder.withDockerNetwork(config.docker().network()).withHostDockerInternalOnLinux();
        }

        int hostPort = 0;
        if (!containerDetector.isRunningInContainer()) {
            hostPort = portAllocator.allocate(bridgeConfig.hostPortBase(), bridgeConfig.hostPortMax());
            if (lifecycleManager.loopbackPortsOutOfReach()) {
                specBuilder.withPortBinding(REST_PORT, hostPort);
            } else {
                // It asks for no credentials and only Floci calls it, so its port never leaves the
                // host's loopback address.
                specBuilder.withLoopbackPortBinding(REST_PORT, hostPort);
            }
        } else {
            specBuilder.withExposedPort(REST_PORT);
        }

        ContainerInfo info;
        try {
            ContainerSpec spec = specBuilder.build();
            info = lifecycleManager.createAndStart(spec);
        } catch (RuntimeException e) {
            if (hostPort != 0) {
                portAllocator.release(hostPort);
            }
            throw e;
        }

        ManagedContainer managed = new ManagedContainer(info.containerId(), hostPort);
        containersByTarget.put(target, managed);
        try {
            EndpointInfo endpoint = info.getEndpoint(REST_PORT);
            URI restBaseUri = URI.create("http://" + endpoint.host() + ":" + endpoint.port() + "/");
            waitUntilReady(restBaseUri);
            // Its account may have been purged since the start was let in.
            requireNotPurged(target);
            LOG.infov("Karapace REST Proxy {0} started for bootstrap {1}", info.containerId(),
                    target.bootstrapServers());
            return restBaseUri;
        } catch (RuntimeException e) {
            try {
                stopContainer(target, managed);
            } catch (RuntimeException cleanupFailure) {
                if (cleanupFailure != e) {
                    e.addSuppressed(cleanupFailure);
                }
            }
            throw e;
        }
    }

    /**
     * Rewrites a host-local address (localhost/127.0.0.1) so the sidecar, in its own network
     * namespace, can reach a broker on the Floci host instead of trying to reach itself, as a
     * self-managed source given as {@code smk://localhost:9092} asks for.
     */
    private String resolveForContainer(String bootstrapServers) {
        return Arrays.stream(bootstrapServers.split(","))
                .map(this::resolveHostLocalAddress)
                .collect(Collectors.joining(","));
    }

    private String resolveHostLocalAddress(String hostPort) {
        int colonIndex = hostPort.lastIndexOf(':');
        if (colonIndex < 0) {
            return hostPort;
        }
        String host = hostPort.substring(0, colonIndex);
        if (host.equals("localhost") || host.equals("127.0.0.1")) {
            return dockerHostResolver.resolve() + hostPort.substring(colonIndex);
        }
        return hostPort;
    }

    private void waitUntilReady(URI restBaseUri) {
        long start = nanoTime.getAsLong();
        Duration interval = Duration.ofMillis(Math.min(200, Math.max(1, readyTimeout.toMillis() / 4)));
        while (nanoTime.getAsLong() - start < readyTimeout.toNanos()) {
            if (isReady(restBaseUri)) {
                return;
            }
            try {
                sleeper.sleep(interval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for Karapace to become ready at " + restBaseUri, e);
            }
        }
        throw new IllegalStateException("Karapace REST Proxy at " + restBaseUri + " did not become ready within "
                + readyTimeout.toMillis() + "ms");
    }

    private boolean isReady(URI restBaseUri) {
        try {
            HttpURLConnection conn = (HttpURLConnection) restBaseUri.resolve("_health").toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(1000);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            LOG.debugv("Karapace not ready yet at {0}: {1}", restBaseUri, e.getMessage());
            return false;
        }
    }

    private void requireNotPurged(Target target) {
        if (target.accountId() != null && purgedAccounts.contains(target.accountId())) {
            throw new IllegalStateException("The account of the MSK cluster at " + target.bootstrapServers()
                    + " is closed");
        }
    }

    /**
     * Stops the proxies of the account's MSK clusters, and starts none for them from here on: a reader of one of them
     * may be purged after this. A proxy for brokers the user runs is no account's and stays.
     */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
        List<Target> owned = containersByTarget.keySet().stream()
                .filter(target -> accountId.equals(target.accountId())).toList();
        // Under the target's entry, so that a start under way has ended.
        AccountPurgeable.purgeEach(owned, target -> restBaseUriByTarget.compute(target, (key, restBaseUri) -> {
            ManagedContainer managed = containersByTarget.get(key);
            if (managed != null) {
                stopContainer(key, managed);
            }
            return null;
        }));
    }

    @Override
    public void stopManagedContainers() {
        CompletableFuture<Void> drained;
        CompletableFuture<Void> finished;
        synchronized (lifecycleLock) {
            if (teardown != null) {
                finished = teardown;
                drained = null;
            } else {
                finished = new CompletableFuture<>();
                teardown = finished;
                drained = startsDrained;
            }
        }
        if (drained == null) {
            finished.join();
            return;
        }
        try {
            // Admission stays closed while existing starts finish and cleanup performs Docker I/O.
            drained.join();
            restBaseUriByTarget.clear();
            // A reset forgets which accounts were closed.
            purgedAccounts.clear();
            containersByTarget.forEach((target, managed) -> {
                try {
                    stopContainer(target, managed);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Failed to stop Karapace container {0}", managed.id());
                }
            });
        } finally {
            synchronized (lifecycleLock) {
                teardown = null;
            }
            finished.complete(null);
        }
    }

    private void stopContainer(Target target, ManagedContainer managed) {
        lifecycleManager.stopAndRemoveStrict(managed.id(), null);
        if (managed.hostPort() != 0) {
            portAllocator.release(managed.hostPort());
        }
        containersByTarget.remove(target, managed);
    }

    @PreDestroy
    void shutdown() {
        stopManagedContainers();
    }
}
