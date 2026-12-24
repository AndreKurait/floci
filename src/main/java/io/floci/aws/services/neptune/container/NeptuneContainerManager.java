package io.floci.aws.services.neptune.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneDbType;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages backend Docker container lifecycle for Neptune DB clusters.
 * Spins up one graph database container per cluster — a TinkerPop Gremlin Server
 * ({@code db-type=gremlin}) or Neo4j ({@code db-type=neo4j}, openCypher over Bolt).
 *
 * <p>Neither authenticates anyone (Gremlin Server runs without an authenticator, Neo4j with {@code NEO4J_AUTH=none}),
 * and Floci's proxy in front of them relays each client without checking its credentials. So the backend joins
 * Neptune's own backend network ({@link BackendNetworks}), which only the backends and Floci are on, never the network
 * Lambda functions, ECS tasks or EC2 instances share. Every cluster's backend shares that network: it keeps workloads
 * off them, not one cluster's backend off another's. {@code floci.services.neptune.docker-network} puts it on another
 * network instead.
 */
@ApplicationScoped
public class NeptuneContainerManager implements ShutdownHook {

    static final String SERVICE = "neptune";
    private static final Logger LOG = Logger.getLogger(NeptuneContainerManager.class);
    private static final int BACKEND_READY_DEADLINE_MS = 60_000;
    private static final int BACKEND_READY_RETRY_MS = 200;
    private static final int BACKEND_PROBE_CONNECT_MS = 2_000;
    /**
     * Seconds a container has to stop before Docker kills it. Gremlin Server saves its graph only once its network
     * threads have shut down gracefully, a few seconds after the stop signal, and Neo4j flushes its store on the way
     * down, so they get longer than the usual grace.
     */
    private static final int STOP_TIMEOUT_SECONDS = 30;
    /** Neo4j's data directory, which its entrypoint gives to the neo4j user. */
    private static final String NEO4J_DATA_PATH = "/data";
    /** The Gremlin Server image's data directory, owned by the user it runs as, so a fresh volume there is too. */
    private static final String GREMLIN_DATA_PATH = "/opt/gremlin-server/data";
    private static final String GREMLIN_CONF_PATH = "/opt/gremlin-server/conf";
    private static final String GREMLIN_SERVER_CONF_NAME = "gremlin-server.yaml";
    /** The configuration the image's entrypoint starts Gremlin Server with. */
    private static final String GREMLIN_SERVER_CONF = GREMLIN_CONF_PATH + "/" + GREMLIN_SERVER_CONF_NAME;
    private static final int GREMLIN_SERVER_CONF_MAX_BYTES = 1_048_576;
    /** The opening of the flow-style {@code scriptEngines} map Gremlin Server's own configuration files use. */
    private static final Pattern SCRIPT_ENGINES = Pattern.compile("(?m)^scriptEngines:[ \\t]*\\{");
    /** The default configuration's channelizer, which serves WebSocket only. */
    private static final Pattern WEBSOCKET_CHANNELIZER = Pattern.compile("(?m)^channelizer:[ \\t]*"
            + "org\\.apache\\.tinkerpop\\.gremlin\\.server\\.channel\\.WebSocketChannelizer[ \\t]*$");
    /** A {@code gremlin-lang} key, the engine already listed. */
    private static final Pattern GREMLIN_LANG_ENGINE = Pattern.compile("(?m)^[ \\t{]*gremlin-lang[ \\t]*:");
    /** The graph properties the image's {@code gremlin-server.yaml} opens its one graph with. */
    private static final String GREMLIN_GRAPH_PROPERTIES = "tinkergraph-empty.properties";
    /**
     * The image's TinkerGraph properties, saving the graph to the data directory when the graph closes, which
     * Gremlin Server's shutdown hook does on the stop signal, and loading it from there when it opens.
     */
    private static final String PERSISTENT_TINKERGRAPH = String.join("\n",
            "gremlin.graph=org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph",
            "gremlin.tinkergraph.vertexIdManager=LONG",
            "gremlin.tinkergraph.graphLocation=" + GREMLIN_DATA_PATH + "/floci-graph.kryo",
            "gremlin.tinkergraph.graphFormat=gryo",
            "");

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final BackendNetworks backendNetworks;
    private final Map<String, NeptuneContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private volatile boolean dockerUnavailableLogged;
    private volatile boolean shuttingDown;

    @Inject
    public NeptuneContainerManager(ContainerBuilder containerBuilder,
                                   ContainerLifecycleManager lifecycleManager,
                                   ContainerLogStreamer logStreamer,
                                   ContainerDetector containerDetector,
                                   EmulatorConfig config,
                                   RegionResolver regionResolver,
                                   BackendNetworks backendNetworks) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.backendNetworks = backendNetworks;
    }

    /**
     * Attempts {@link #start} and reports the backend as unavailable instead of propagating the
     * failure, when the cause is that no Docker daemon is reachable from Floci — Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start Neptune containers.
     *
     * @return the container handle, or {@code null} when no Docker daemon is reachable
     */
    public NeptuneContainerHandle tryStart(String clusterId, String image, NeptuneDbType dbType,
                                           String accountId, String region, String volumeId) {
        try {
            NeptuneContainerHandle handle = start(clusterId, image, dbType, accountId, region, volumeId);
            dockerUnavailableLogged = false;
            return handle;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). Neptune metadata "
                        + "operations keep working and clusters still reach ''available'', but they "
                        + "have no backing graph database container until a daemon becomes "
                        + "reachable.", e.getMessage());
            }
            return null;
        }
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /**
     * Starts the cluster's graph database container. With a {@code volumeId} its data lives in the cluster's own
     * volume, or its directory under the host persistent path, which outlives the container: Neo4j's data directory,
     * or, for Gremlin Server, the file its TinkerGraph is saved to when the server stops and loaded from when it
     * starts. Without one the graph goes when the container does.
     */
    public NeptuneContainerHandle start(String clusterId, String image, NeptuneDbType dbType,
                                        String accountId, String region, String volumeId) {
        if (shuttingDown) {
            throw new IllegalStateException("Neptune is shutting down");
        }
        LOG.infov("Starting Neptune backend container ({0}) for cluster: {1}", dbType, clusterId);

        int backendPort = dbType.backendPort();
        String identity = resourceIdentity(accountId, region, clusterId);
        String containerName = containerName(identity);
        Optional<Integer> memoryMb = config.services().neptune().containerMemoryMb();
        Optional<Integer> cpuUnits = config.services().neptune().containerCpuUnits();
        ContainerStorageHelper.requirePositiveLimits("floci.services.neptune", memoryMb, cpuUnits);
        // A container left under the name, by a Floci that exited without stopping it, stops as shutdown stops one,
        // so Gremlin Server saves its graph to the volume the new container opens rather than losing it. Only one
        // this Floci created goes, by its ID and with its anonymous volumes, as stop removes one; a name held by
        // anything else fails the start and is kept.
        ContainerStorageHelper.stopAndRemoveStaleExactNameStrict(config, lifecycleManager, containerName,
                STOP_TIMEOUT_SECONDS, true);

        String network = backendNetworks.network(SERVICE, config.services().neptune().dockerNetwork());
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withEnv(backendEnv(dbType))
                .withNetworkMode(network)
                .withLogRotation()
                .withPushedLogs()
                .withLabels(ContainerStorageHelper.ownedIdentityLabels(
                        config, SERVICE, clusterId, accountId, region))
                .withLabels(BackendNetworks.memberLabels(SERVICE));
        ContainerStorageHelper.applyLimits(specBuilder, memoryMb, cpuUnits);

        if (volumeId != null) {
            String dataPath = dbType == NeptuneDbType.NEO4J ? NEO4J_DATA_PATH : GREMLIN_DATA_PATH;
            if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                ContainerStorageHelper.applyOwnedNamedVolume(specBuilder, lifecycleManager, volumeName(volumeId), dataPath);
            } else {
                String path = ContainerStorageHelper.hostResourcePath(config, "neptune", volumeId).toString();
                ContainerStorageHelper.ensureHostDir(containerDetector, path);
                specBuilder.withBind(path, dataPath);
                if (dbType == NeptuneDbType.GREMLIN) {
                    // A host directory belongs to its creator, not to the image's gremlin user, so the server runs
                    // as root to write the graph there; Neo4j's entrypoint hands its data directory over itself.
                    specBuilder.withUser("0");
                }
            }
        }

        if (!containerDetector.isRunningInContainer()) {
            // Only Floci's proxy dials the backend: its port never leaves the host's loopback address.
            specBuilder.withLoopbackPortBinding(backendPort, 0);
        } else {
            specBuilder.withExposedPort(backendPort);
        }

        ContainerSpec spec = specBuilder.build();
        ContainerInfo info = dbType == NeptuneDbType.GREMLIN
                // A start that fails removes the container with its anonymous volumes, as stop does.
                ? lifecycleManager.createAndStartEphemeral(spec, null,
                        containerId -> prepareGremlinServer(containerId, clusterId, volumeId != null))
                : lifecycleManager.createAndStartEphemeral(spec);
        EndpointInfo endpoint = info.getEndpoint(backendPort);

        LOG.infov("Neptune {0} backend for cluster {1}: {2}", dbType, clusterId, endpoint);

        NeptuneContainerHandle handle = new NeptuneContainerHandle(
                info.containerId(), identity, endpoint.host(), endpoint.port());
        activeContainers.put(identity, handle);

        String shortId = info.containerId().length() >= 8
                ? info.containerId().substring(0, 8)
                : info.containerId();
        String logGroup = "/aws/neptune/cluster/" + identity + "/" + dbType.name().toLowerCase() + "-log";
        String logStream = logStreamer.generateLogStreamName(shortId);

        Closeable logHandle = logStreamer.attachPolled(
                info.containerId(), logGroup, logStream, region, "neptune:" + identity);
        handle.setLogStream(logHandle);

        waitForBackendReady(clusterId, dbType, endpoint.host(), endpoint.port());
        if (shuttingDown) {
            throw new IllegalStateException("Neptune shut down while the container for cluster " + clusterId
                    + " was starting");
        }

        return handle;
    }

    /**
     * Readies the created container's Gremlin Server: its configuration gains the {@code gremlin-lang} script engine,
     * the one language Floci's proxy passes scripts on in, and serves HTTP as well as WebSocket, and, with a volume,
     * its TinkerGraph gets the properties that keep it there.
     */
    private void prepareGremlinServer(String containerId, String clusterId, boolean persistent) {
        offerGremlinLang(containerId, clusterId);
        if (persistent) {
            persistGraph(containerId, clusterId);
        }
    }

    /**
     * Adds the {@code gremlin-lang} script engine to the image's own {@code gremlin-server.yaml}, which its entrypoint
     * edits and starts the server with. A configuration Floci cannot find, or add the engine to, is left as it is:
     * the server then runs no script Floci's proxy passes on.
     */
    private void offerGremlinLang(String containerId, String clusterId) {
        try {
            Optional<String> configuration = ContainerFiles.read(lifecycleManager.getDockerClient(), containerId,
                            GREMLIN_SERVER_CONF, GREMLIN_SERVER_CONF_MAX_BYTES)
                    .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
            Optional<String> offered = configuration.flatMap(NeptuneContainerManager::withGremlinLang)
                    .map(NeptuneContainerManager::servingHttp);
            if (offered.isEmpty()) {
                LOG.warnv("Neptune cluster {0} runs no Gremlin script: its image has no {1} with a scriptEngines map "
                        + "to add gremlin-lang to, the one language Floci passes scripts on in", clusterId,
                        GREMLIN_SERVER_CONF);
                return;
            }
            if (!offered.equals(configuration)) {
                RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, GREMLIN_CONF_PATH,
                        GREMLIN_SERVER_CONF_NAME, offered.get().getBytes(StandardCharsets.UTF_8), 0644);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Neptune cluster {0} runs no Gremlin script: gremlin-lang could not be added to its {1} ({2})",
                    clusterId, GREMLIN_SERVER_CONF, e.getMessage());
        }
    }

    /**
     * {@code configuration} serving Gremlin over HTTP as well as WebSocket, on the one port, as Neptune does, where it
     * names the image's default WebSocket-only channelizer; as it is otherwise.
     */
    static String servingHttp(String configuration) {
        return WEBSOCKET_CHANNELIZER.matcher(configuration).replaceFirst(
                "channelizer: org.apache.tinkerpop.gremlin.server.channel.WsAndHttpChannelizer");
    }

    /**
     * {@code configuration}, a Gremlin Server YAML file, with the {@code gremlin-lang} script engine among those its
     * {@code scriptEngines} map lists: as it is where it lists the engine, empty where it has no such map Floci can
     * find. The engine is in gremlin-core, on every Gremlin Server's class path, and needs no settings.
     */
    static Optional<String> withGremlinLang(String configuration) {
        if (GREMLIN_LANG_ENGINE.matcher(configuration).find()) {
            return Optional.of(configuration);
        }
        Matcher engines = SCRIPT_ENGINES.matcher(configuration);
        if (!engines.find()) {
            return Optional.empty();
        }
        return Optional.of(configuration.substring(0, engines.end()) + "\n  gremlin-lang: {},"
                + configuration.substring(engines.end()));
    }

    /**
     * Gives the created container's TinkerGraph the properties that keep it in the data directory. An image laid
     * out otherwise than the default one keeps its graph in memory, as it did before, rather than failing to start.
     */
    private void persistGraph(String containerId, String clusterId) {
        try {
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, GREMLIN_CONF_PATH,
                    GREMLIN_GRAPH_PROPERTIES, PERSISTENT_TINKERGRAPH.getBytes(StandardCharsets.UTF_8), 0644);
        } catch (RuntimeException e) {
            LOG.warnv("Neptune cluster {0} keeps its graph in memory only: its image has no {1} to configure ({2})",
                    clusterId, GREMLIN_CONF_PATH + "/" + GREMLIN_GRAPH_PROPERTIES, e.getMessage());
        }
    }

    /**
     * Removes a deleted cluster's data volume, unless the storage policy keeps volumes on delete.
     * A directory under the host persistent path is left in place.
     */
    public void removeStorage(String volumeId) {
        if (volumeId != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeOwnedNamedVolume(config, lifecycleManager, volumeName(volumeId),
                    storageMode(config));
        }
    }

    /** The storage mode Neptune's records are kept under: its own, or the global one when it names none. */
    public static String storageMode(EmulatorConfig config) {
        return config.storage().services().neptune().mode().orElse(config.storage().mode());
    }

    /** Removes the data volume of a cluster that never reached its caller, whatever the storage policy. */
    public void discardStorage(String volumeId) {
        if (volumeId != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
            lifecycleManager.removeOwnedVolume(volumeName(volumeId));
        }
    }

    private String volumeName(String volumeId) {
        return ContainerStorageHelper.dockerName(config, "neptune-" + volumeId);
    }

    /**
     * The backend's environment. Neo4j runs with no authentication, since Floci's proxy relays each session without
     * brokering credentials, as Neptune authenticates at the AWS edge and not at the graph protocol, and with
     * Cypher's {@code LOAD CSV} kept from fetching anything: no address may be dialled and no file URL read,
     * so a client cannot make the backend reach another cluster's backend, the Docker host at its network's gateway,
     * or the container's own files. Neptune's openCypher has no {@code LOAD CSV} at all. No plugin, APOC included, is
     * installed.
     */
    static List<String> backendEnv(NeptuneDbType dbType) {
        return switch (dbType) {
            case GREMLIN -> List.of();
            case NEO4J -> List.of("NEO4J_AUTH=none",
                    // Neo4j 5 declares the blocklist as internal.dbms.cypher_ip_blocklist, an internal setting whose name
                    // may change between releases: check it when the image moves, as an undeclared name stops it
                    // starting.
                    "NEO4J_internal_dbms_cypher__ip__blocklist=0.0.0.0/0,::/0",
                    "NEO4J_dbms_security_allow__csv__import__from__file__urls=false");
        };
    }

    public void stop(NeptuneContainerHandle handle) {
        if (handle == null) {
            return;
        }
        activeContainers.remove(handle.getClusterId());
        // With the image's anonymous volumes: nothing else would ever remove them.
        lifecycleManager.stopAndConfirmRemoved(handle.getContainerId(), handle.getLogStream(), STOP_TIMEOUT_SECONDS,
                true);
    }

    /**
     * Moves a cluster's container to the cluster's new identity, and gives it the name that goes with it. It keeps
     * running; under the old name it would be removed as a stale one when another cluster is created with the old
     * identifier.
     */
    public void renameCluster(String containerId, String identity, String newIdentity) {
        lifecycleManager.rename(containerId, containerName(newIdentity));
        NeptuneContainerHandle active = activeContainers.remove(identity);
        if (active != null) {
            NeptuneContainerHandle renamed = new NeptuneContainerHandle(active.getContainerId(), newIdentity,
                    active.getHost(), active.getPort());
            renamed.setLogStream(active.getLogStream());
            activeContainers.put(newIdentity, renamed);
        }
    }

    /**
     * Stops and removes the backend container for a cluster by its identity, if one exists. {@code identity} is
     * the account, Region and cluster id {@link #start} registered the container under and named it after, which is
     * what the service's rollback passes. Used by that rollback: {@link #start} registers the container in
     * {@code activeContainers} <em>before</em> {@link #waitForBackendReady}, so a readiness timeout throws without
     * ever returning the handle to the caller. In that case rollback can't go through {@link #stop} (it has no
     * handle), so it cleans up by identity instead. Falls back to the container name the start used, to catch a
     * container that failed before it was registered, removing it with its anonymous volumes only when this Floci
     * created it. Idempotent: a no-op when nothing is running for the identity.
     */
    public void stopByClusterId(String identity) {
        NeptuneContainerHandle handle = activeContainers.get(identity);
        if (handle != null) {
            stop(handle);
            return;
        }
        try {
            ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycleManager, containerName(identity), true);
        } catch (RuntimeException kept) {
            // A rollback must not fail on a container it may not remove: one Floci did not create is kept.
            LOG.warnv("Neptune rollback for cluster {0} left its container name alone: {1}", identity,
                    kept.getMessage());
        }
    }

    /**
     * Removes a stored cluster's container, and its volume as a delete does, or throws when one of them may still be
     * there. The container is looked for under the cluster's name too: a restore that failed clears it from the
     * record, and may have left one of an earlier run of Floci. A cluster with none on record where no Docker daemon
     * answers was made without one, as {@link #tryStart} says, or lost it to a restore that failed. Another's container
     * under that name is left alone.
     */
    public void removeCluster(String identity, NeptuneCluster cluster) {
        NeptuneContainerHandle active = activeContainers.get(identity);
        if (active != null) {
            removeContainerStrict(identity);
        } else if (cluster.getContainerId() != null) {
            lifecycleManager.stopAndRemoveStrict(cluster.getContainerId(), null, STOP_TIMEOUT_SECONDS, true);
        } else if (!isDockerReachable()) {
            if (cluster.getVolumeId() != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
                ContainerStorageHelper.warnVolumeNotLookedFor(config, volumeName(cluster.getVolumeId()),
                        storageMode(config));
            }
            return;
        }
        ContainerStorageHelper.ownExactNameContainerId(config, lifecycleManager, containerName(identity))
                .ifPresent(id -> lifecycleManager.stopAndRemoveStrict(id, null, STOP_TIMEOUT_SECONDS, true));
        if (cluster.getVolumeId() != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeOwnedNamedVolumeStrict(config, lifecycleManager,
                    volumeName(cluster.getVolumeId()), storageMode(config));
        }
    }

    /** As {@link #removeCluster}, unless a reset gives up the container of an earlier run of Floci. */
    public void removeClusterForReset(String identity, NeptuneCluster cluster) {
        if (!lifecycleManager.givesUpForReset(containerName(identity), activeContainers.containsKey(identity))) {
            removeCluster(identity, cluster);
        }
    }

    /** Removes the containers this process still runs, for a reset, once those of the stored clusters are gone. */
    public void removeContainersForReset() {
        ContainerTeardowns.stopForReset(List.copyOf(activeContainers.keySet()), this::removeContainerStrict);
    }

    private void removeContainerStrict(String identity) {
        NeptuneContainerHandle active = activeContainers.get(identity);
        lifecycleManager.stopAndRemoveStrict(active.getContainerId(), active.getLogStream(), STOP_TIMEOUT_SECONDS,
                true);
        activeContainers.remove(identity);
    }

    private static String resourceIdentity(String accountId, String region, String clusterId) {
        return accountId + "-" + region + "-" + clusterId;
    }

    private String containerName(String clusterId) {
        return ContainerStorageHelper.resourceName(config, "neptune", null, clusterId);
    }

    /** Whether shutdown has begun, after which no container starts. */
    public boolean isShuttingDown() {
        return shuttingDown;
    }

    @Override
    public String shutdownHookName() {
        return "Neptune container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 60;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    /**
     * Stops every container, at shutdown. No container starts after this begins, and a start already running
     * fails when it finishes, its container left for {@link #stopByClusterId} to remove.
     */
    public void stopAll() {
        shuttingDown = true;
        List<NeptuneContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} Neptune container(s) on shutdown", handles.size());
        }
        ContainerTeardowns.stopContainers(handles, this::stop, "Could not stop every Neptune container");
    }

    /** Writes a GraphSON archive through the backend's Gremlin WebSocket protocol. */
    public String snapshotGraph(NeptuneContainerHandle handle) {
        String directory = archiveDirectory();
        try {
            runArchiveCommand(handle, "mkdir", "-m", "700", directory);
            String path = directory + "/snapshot.graphson";
            GremlinArchiveClient.write(handle.getHost(), handle.getPort(), path);
            long size = Long.parseLong(runArchiveCommand(handle, "stat", "-c", "%s", path).trim());
            if (size < 0 || size > 67_108_864) {
                throw new IllegalStateException("Neptune GraphSON snapshots are limited to 64 MiB");
            }
            return runArchiveCommand(handle, "base64", "-w0", path).trim();
        } finally {
            removeArchiveDirectory(handle, directory);
        }
    }

    /** Loads a stored archive into a newly provisioned, unpublished Gremlin backend. */
    public void restoreGraph(NeptuneContainerHandle handle, String archiveBase64) {
        byte[] archive = Base64.getDecoder().decode(archiveBase64);
        if (archive.length > 67_108_864) {
            throw new IllegalStateException("Neptune GraphSON snapshots are limited to 64 MiB");
        }
        String directory = archiveDirectory();
        try {
            runArchiveCommand(handle, "mkdir", "-m", "700", directory);
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), handle.getContainerId(), directory,
                    "snapshot.graphson", archive, 0644, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, 500);
            GremlinArchiveClient.read(handle.getHost(), handle.getPort(), directory + "/snapshot.graphson");
        } finally {
            removeArchiveDirectory(handle, directory);
        }
    }

    private static String archiveDirectory() {
        return "/tmp/floci-neptune-snapshot-" + UUID.randomUUID();
    }

    private String runArchiveCommand(NeptuneContainerHandle handle, String... command) {
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(),
                handle.getContainerId(), command, 120);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Neptune archive command failed: " + result.stderr());
        }
        return result.stdout();
    }

    private void removeArchiveDirectory(NeptuneContainerHandle handle, String directory) {
        try {
            runArchiveCommand(handle, "rm", "-rf", directory);
        } catch (RuntimeException exception) {
            LOG.warnv(exception, "Could not remove owned Neptune archive directory {0}", directory);
        }
    }

    /**
     * Bolt handshake magic preamble {@code 0x6060B017} followed by four 4-byte version
     * proposals (highest first). Neo4j replies with the 4-byte agreed version once its Bolt
     * connector is accepting connections, which is the readiness signal we probe for.
     */
    private static final byte[] BOLT_HANDSHAKE = {
            0x60, 0x60, (byte) 0xB0, 0x17,   // magic preamble
            0x00, 0x00, 0x00, 0x05,           // propose Bolt 5.0
            0x00, 0x00, 0x00, 0x04,           // propose Bolt 4.0
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00
    };

    /**
     * Waits until the backend's native data-plane protocol is answering. The probe payload and
     * expected response differ per engine:
     * <ul>
     *   <li>Gremlin Server replies to a plain HTTP {@code GET /gremlin} (HTTP 400, not a
     *       WebSocket upgrade), confirming it is listening.</li>
     *   <li>Neo4j replies to the Bolt handshake with a 4-byte agreed version.</li>
     * </ul>
     */
    private static void waitForBackendReady(String clusterId, NeptuneDbType dbType, String host, int port) {
        byte[] probe = switch (dbType) {
            case GREMLIN -> "GET /gremlin HTTP/1.1\r\nHost: floci\r\n\r\n".getBytes(StandardCharsets.UTF_8);
            case NEO4J -> BOLT_HANDSHAKE;
        };
        long deadline = System.currentTimeMillis() + BACKEND_READY_DEADLINE_MS;
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            attempt++;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), BACKEND_PROBE_CONNECT_MS);
                s.setSoTimeout(BACKEND_PROBE_CONNECT_MS);
                OutputStream out = s.getOutputStream();
                out.write(probe);
                out.flush();
                byte[] buf = new byte[32];
                int n = s.getInputStream().read(buf);
                if (probeIndicatesReady(dbType, buf, n)) {
                    if (attempt > 1) {
                        LOG.infov("Neptune {0} backend ready for cluster {1} after {2} probe attempt(s)",
                                dbType, clusterId, attempt);
                    }
                    return;
                }
            } catch (IOException e) {
                if (LOG.isDebugEnabled()) {
                    LOG.debugv("Neptune {0} probe for cluster {1} attempt {2}: {3}",
                            dbType, clusterId, attempt, e.getMessage());
                }
            }
            try {
                Thread.sleep(BACKEND_READY_RETRY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(
                        "Interrupted while waiting for Neptune " + dbType + " backend " + clusterId, ie);
            }
        }
        throw new RuntimeException(
                "Neptune " + dbType + " backend for cluster " + clusterId + " did not become ready on "
                        + host + ":" + port + " within " + BACKEND_READY_DEADLINE_MS + "ms");
    }

    /**
     * Decides whether a probe response signals readiness. For Gremlin any reply confirms the
     * server is listening. For Neo4j the Bolt handshake reply is the 4-byte agreed version;
     * an all-zero version ({@code 0x00000000}) means the connector answered but rejected every
     * proposed Bolt version, so the backend is reachable but unusable — treat it as not-ready
     * and keep retrying rather than handing back a cluster whose sessions will fail.
     */
    private static boolean probeIndicatesReady(NeptuneDbType dbType, byte[] response, int n) {
        if (n <= 0) {
            return false;
        }
        return switch (dbType) {
            case GREMLIN -> true;
            case NEO4J -> n >= 4 && (response[0] | response[1] | response[2] | response[3]) != 0;
        };
    }
}
