package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Lazily starts and manages the shared Cortex container behind AMP's Prometheus-compatible APIs.
 * AWS's FAQ describes AMP as "powered by Cortex", and Cortex is a stock upstream image: there is no
 * sidecar contract to speak, so readiness is its own {@code GET /ready}.
 *
 * <p>One container in Cortex's single-process mode ({@code -target=all}) backs every workspace,
 * each a Cortex tenant of its own, named by the {@code X-Scope-OrgID} header
 * {@link CortexSidecarClient} sets on every request. Cortex trusts that header, so clients reach it only
 * through the data-plane controller, which checks the workspace and sets the tenant itself: the
 * container joins AMP's own backend network ({@link BackendNetworks}), which only it and Floci are on,
 * never the network Lambda functions, ECS tasks or EC2 instances share, and publishes its port on the
 * host's loopback only when Floci runs natively. In a container it publishes nothing.
 *
 * <p>Its Alertmanager calls Floci back, publishing notifications to Floci's SNS ({@link #flociEndpoint}): in a
 * container at Floci's own address on the backend network, where Floci's DNS server, on Floci's own network, is out
 * of reach, so the container gets none; natively at the endpoint every container Floci starts reaches it by, with
 * the {@code host.docker.internal} mapping those containers get on Linux.
 *
 * <p>The configuration is Cortex's single-process example for blocks storage on the local file
 * system, given as flags since the image has no shell to write a file with: one in-memory ring,
 * replication factor one, and every store under {@code /data}: samples, rule groups, Alertmanager
 * configurations and Alertmanager state. In the persistent storage modes AMP's are kept in, {@code /data}
 * is a volume, so all of it survives a restart as the workspaces do; a reset removes it with them. In
 * memory mode the container keeps no volume, so they last as long as the container does. Either way, a
 * container that stops answering its readiness check is waited for, and replaced only once Docker
 * reports it is no longer running: a slow Cortex keeps every workspace's samples, which in memory mode
 * its replacement would start without, and on a volume would open while it still has them open.
 *
 * <p>Each tenant's own limits are Cortex's runtime configuration, a file Cortex rereads every second: it is copied
 * into the container before Cortex starts, since Cortex will not start without it, and again whenever a workspace's
 * configuration changes. A Cortex given by {@value #URL_ENV} keeps its own.
 *
 * <p>Implements {@link ContainerTeardown}, so both shutdown and {@code /state/reset} stop the
 * container. A reset lets the next request start another; once shutdown has begun no start begins,
 * since nothing would stop it after Floci exits. A start already under way finishes, and the
 * shutdown's stop, which waits for it on this manager's lock, removes its container.
 */
@ApplicationScoped
public class CortexSidecarManager implements ContainerTeardown {

    static final String SERVICE = "aps";
    static final String URL_ENV = "FLOCI_SERVICES_APS_CORTEX_URL";
    static final int CORTEX_PORT = 9009;
    static final String READY_PATH = "/ready";
    /** The path of the URL the Alertmanager serves under, Cortex's default {@code -http.alertmanager-http-prefix}. */
    static final String ALERTMANAGER_PREFIX = "/alertmanager";
    /**
     * How long Cortex's HTTP server takes to read a request and has to write its answer: Cortex's own
     * defaults for {@code -server.http-read-timeout} and {@code -server.http-write-timeout}, which the
     * container is run with, so {@link CortexSidecarClient} waits exactly as long as Cortex can answer.
     */
    static final Duration HTTP_READ_TIMEOUT = Duration.ofSeconds(30);
    static final Duration HTTP_WRITE_TIMEOUT = Duration.ofSeconds(30);

    private static final Logger LOG = Logger.getLogger(CortexSidecarManager.class);
    static final String CONTAINER_NAME = "floci-cortex";
    private static final String COMPONENT = "cortex";
    private static final String DATA_DIR = "/data";
    /** The volume {@value #DATA_DIR} is in the persistent storage modes, as the ECR registry names its own. */
    static final String DATA_VOLUME = "aps-cortex-data";
    /** The runtime configuration file, as a path below the container's root, where it is copied. */
    private static final String RUNTIME_CONFIG = DATA_DIR.substring(1) + "/runtime-config.yaml";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final BackendNetworks backendNetworks;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final Supplier<String> apiHost;
    private final CortexLogShipper logShipper;

    private volatile String resolvedUrl;
    /** Floci on AMP's backend network, as the managed Cortex calls it back in a container; null otherwise. */
    private volatile String callbackUrl;
    private volatile String containerId;
    /**
     * The follow of the managed container's log by {@link #logShipper}, handed to the container's teardown, which reads
     * its last lines and closes it. Guarded by this manager.
     */
    private Closeable logFollow;
    /**
     * Whether Docker failed to remove the volume with the last reset, which is then removed before the next Cortex is
     * started on it, and only then. Guarded by this manager.
     */
    private boolean resetVolumeLeft;
    private volatile boolean shuttingDown;
    private volatile long generation;

    @Inject
    public CortexSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                ContainerDetector containerDetector, EmulatorConfig config,
                                BackendNetworks backendNetworks, ContainerReachableEndpoint reachableEndpoint,
                                Config mpConfig, CortexLogShipper logShipper) {
        this(containerBuilder, lifecycleManager, containerDetector, config, backendNetworks, reachableEndpoint,
                () -> NetworkExposureGuard.publicHost(mpConfig), logShipper);
    }

    CortexSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                         ContainerDetector containerDetector, EmulatorConfig config,
                         BackendNetworks backendNetworks, ContainerReachableEndpoint reachableEndpoint,
                         Supplier<String> apiHost, CortexLogShipper logShipper) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
        this.backendNetworks = backendNetworks;
        this.reachableEndpoint = reachableEndpoint;
        this.apiHost = apiHost;
        this.logShipper = logShipper;
    }

    /** The storage mode AMP's records are kept under: its own, or the global one when it names none. */
    static String storageMode(EmulatorConfig config) {
        return config.storage().services().aps().mode().orElse(config.storage().mode());
    }

    /**
     * Whether the Cortex this manager gives is the managed container with {@value #DATA_DIR} on a volume, which a
     * replacement, after a restart above all, starts with: it then holds only what Floci handed it, and holds it until
     * Floci deletes it, whatever was deleted while no Cortex ran.
     */
    public boolean keepsData() {
        return configuredUrl().isEmpty() && !"memory".equals(storageMode(config));
    }

    /**
     * Whether Cortex goes on with what it holds after the workspaces are gone with this run: one given by
     * {@value #URL_ENV} while AMP's records are in memory.
     */
    boolean outlivesRecords() {
        return configuredUrl().isPresent() && "memory".equals(storageMode(config));
    }

    /**
     * Whether Cortex can hold tenants of another state directory: every Floci on the port that keeps its state in named
     * volumes uses the same one. True as well when Docker does not tell whose the volume is.
     */
    public boolean holdsOthersTenants() {
        return keepsData() && ContainerStorageHelper.isNamedVolumeMode(config)
                && volumeKeptByAnotherState().orElse(true);
    }

    /** Whether another state directory keeps the volume, false where there is none; empty when Docker does not tell. */
    private Optional<Boolean> volumeKeptByAnotherState() {
        return lifecycleManager.tryVolumeLabels(dataVolume())
                .map(labels -> FlociOwnership.keptByAnotherState(config, labels))
                .or(() -> lifecycleManager.tryVolumePresent(dataVolume()).filter(present -> !present));
    }

    private boolean isVolumeLeftToAnotherState() {
        return volumeKeptByAnotherState().orElseThrow(() -> new IllegalStateException(
                "Docker did not tell whose the Cortex volume " + dataVolume() + " is; it is kept"));
    }

    private Optional<String> configuredUrl() {
        return config.services().aps().cortexUrl().filter(url -> !url.isBlank());
    }

    /**
     * Floci's endpoint as Cortex reaches it, where an alert manager definition's SNS receivers publish: Floci's
     * address on AMP's backend network for the Cortex this manager runs while Floci is in a container, otherwise
     * the endpoint every container Floci starts reaches it by, a Cortex given by {@value #URL_ENV} included.
     */
    public String flociEndpoint() {
        String onBackendNetwork = callbackUrl;
        return onBackendNetwork != null ? onBackendNetwork : reachableEndpoint.baseUrl();
    }

    /**
     * The flags the managed container runs with: Cortex's single-process blocks example, with
     * multi-tenancy on and every store under {@value #DATA_DIR}. Cortex serves the Prometheus rules
     * and alerts APIs only with the ruler's API on, and the Alertmanager will not start without the
     * URL it is reached at, whose path is the one Cortex serves it under. The ruler sends its alerts
     * to that Alertmanager, both APIs that configure them are on, and both reread what they were
     * given every second, as the runtime configuration is, so a change applies at once. Every tenant
     * has AMP's limits, from {@link CortexLimits}. Cortex logs in JSON, at the info level its query
     * statistics are logged at, with the query frontend's and the ruler's statistics on and the
     * dashboard and panel headers a query came with: {@link CortexLogShipper} reads them.
     */
    static List<String> command() {
        List<String> command = new ArrayList<>(List.of(
                "-target=all",
                "-auth.enabled=true",
                "-server.http-listen-port=" + CORTEX_PORT,
                "-server.http-read-timeout=" + HTTP_READ_TIMEOUT.toSeconds() + "s",
                "-server.http-write-timeout=" + HTTP_WRITE_TIMEOUT.toSeconds() + "s",
                "-log.level=info",
                "-log.format=json",
                "-frontend.query-stats-enabled=true",
                "-ruler.query-stats-enabled=true",
                "-api.http-request-headers-to-log=" + CortexSidecarClient.DASHBOARD_UID_HEADER,
                "-api.http-request-headers-to-log=" + CortexSidecarClient.PANEL_ID_HEADER,
                "-distributor.shard-by-all-labels=true",
                "-distributor.health-check-ingesters=true",
                "-distributor.replication-factor=1",
                "-ring.store=inmemory",
                "-ingester.min-ready-duration=0s",
                "-ingester.final-sleep=0s",
                "-ingester.num-tokens=512",
                "-blocks-storage.backend=filesystem",
                "-blocks-storage.filesystem.dir=" + DATA_DIR + "/blocks",
                "-blocks-storage.tsdb.dir=" + DATA_DIR + "/tsdb",
                "-blocks-storage.bucket-store.sync-dir=" + DATA_DIR + "/tsdb-sync",
                "-compactor.data-dir=" + DATA_DIR + "/compactor",
                "-compactor.ring.store=inmemory",
                "-querier.worker-match-max-concurrent=true",
                "-ruler.enable-api=true",
                "-ruler.rule-path=" + DATA_DIR + "/ruler",
                "-ruler-storage.backend=filesystem",
                "-ruler-storage.filesystem.dir=" + DATA_DIR + "/rules",
                "-alertmanager.storage.path=" + DATA_DIR + "/alertmanager",
                "-alertmanager-storage.backend=filesystem",
                "-alertmanager-storage.filesystem.dir=" + DATA_DIR + "/alertmanager-configs",
                "-alertmanager.web.external-url=http://localhost:" + CORTEX_PORT + ALERTMANAGER_PREFIX,
                "-alertmanager.enable-api=true",
                "-alertmanager.configs.poll-interval=1s",
                "-ruler.alertmanager-url=http://127.0.0.1:" + CORTEX_PORT + ALERTMANAGER_PREFIX,
                "-ruler.poll-interval=1s",
                "-runtime-config.file=/" + RUNTIME_CONFIG,
                "-runtime-config.reload-period=1s"));
        command.addAll(CortexLimits.flags(ApsQuotas.table()));
        return List.copyOf(command);
    }

    /** Base URL of a ready Cortex, starting the managed container if needed. */
    public synchronized String ensureReady() {
        if (resolvedUrl != null) {
            if (containerId == null || SidecarHealthHelper.probeHealth(resolvedUrl, READY_PATH)) {
                return resolvedUrl;
            }
            if (lifecycleManager.probeContainer(containerId) != ContainerLiveness.NOT_RUNNING) {
                // Running, or Docker could not say: a slow Cortex is waited for, never replaced, since its
                // replacement would start without any workspace's samples. Still unready, the wait throws.
                SidecarHealthHelper.waitForHealth(resolvedUrl, READY_PATH);
                return resolvedUrl;
            }
            discardStaleManagedEndpoint();
        }
        Optional<String> configuredUrl = configuredUrl();
        if (configuredUrl.isPresent()) {
            // The generation moves before the URL is given, as inUse reads them without this manager's lock.
            generation++;
            resolvedUrl = trimTrailingSlash(configuredUrl.get().strip());
            LOG.infov("Using the Cortex at {0}, from {1}", resolvedUrl, URL_ENV);
            return resolvedUrl;
        }
        if (shuttingDown) {
            throw new IllegalStateException("Floci is shutting down, so the Cortex container is not started");
        }
        if (lifecycleManager.loopbackPortsOutOfReach()) {
            // Cortex trusts the tenant header, so its port is never published beyond loopback, and over SSH that
            // loopback is the remote host's.
            throw new IllegalStateException("Cortex's port is published on the Docker host's loopback only, which"
                    + " Floci, running natively with its Docker daemon reached over SSH, cannot reach; set " + URL_ENV
                    + " to a Cortex Floci can reach");
        }
        startContainer();
        return resolvedUrl;
    }

    private void discardStaleManagedEndpoint() {
        LOG.warnv("Cortex at {0} is no longer running; starting another managed container", resolvedUrl);
        resolvedUrl = null;
        try {
            removeManagedContainer();
        } catch (RuntimeException e) {
            // Not rethrown: the start that follows removes the container by its name again, strictly, and fails
            // with Docker's own reason if it still cannot.
            LOG.warnv(e, "Failed to remove the stale Cortex container {0}", containerId);
        }
    }

    /**
     * Removes the managed container, and forgets it only once Docker confirms it is gone, so a reset or shutdown
     * retries one that could not be removed. Callers clear the URL first, so no request reaches it meanwhile.
     */
    private void removeManagedContainer() {
        // The teardown reads the container's last lines between its stop and its removal, then closes the follow; one
        // that fails keeps it open, for the retry.
        lifecycleManager.stopAndRemoveStrict(containerId, logFollow);
        logFollow = null;
        containerId = null;
        callbackUrl = null;
    }

    /**
     * Has {@link #logShipper} read the started container's log from its first line. Cortex serves without it, so a
     * follow Docker refuses is logged, and the workspaces' events of this container are not sent.
     */
    private void followLog(String id) {
        stopFollowingLog();
        try {
            logFollow = logShipper.follow(id);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not follow the log of the Cortex container {0}; AMP sends no workspace logs from it",
                    id);
        }
    }

    private void stopFollowingLog() {
        if (logFollow == null) {
            return;
        }
        try {
            logFollow.close();
        } catch (IOException e) {
            LOG.debugv(e, "Could not close the follow of the Cortex container's log");
        }
        logFollow = null;
    }

    private void startContainer() {
        String image = config.services().aps().cortexImage();
        LOG.infov("Starting the Cortex container for AMP using image {0}", image);
        String containerName = containerName();
        // Floci joins the backend network only from a container that can join networks; natively and on host
        // networking it reaches Cortex, and Cortex reaches Floci, through the host's routes.
        boolean flociJoins = backendNetworks.joinsBackendNetwork(Optional.empty());
        String host = apiHost.get();
        if (flociJoins && !NetworkExposureGuard.isWildcard(host)) {
            throw new IllegalStateException("Floci runs in a container with its API on " + host + " only, so the"
                    + " Cortex container on AMP's backend network could not publish alert notifications to Floci's"
                    + " SNS. Let Floci's API listen on every address (QUARKUS_HTTP_HOST=0.0.0.0), or set " + URL_ENV
                    + " to a Cortex you run.");
        }
        // The name is reused, so a container left under it must be gone before another is created. Another Floci's holds
        // its workspaces' samples, so it stays and the start fails.
        ContainerStorageHelper.adoptableContainerId(config, lifecycleManager, containerName, SERVICE)
                .ifPresent(lifecycleManager::removeIfExistsStrict);

        String network = backendNetworks.network(SERVICE);
        String callback = null;
        if (flociJoins) {
            callback = "http://" + backendNetworks.flociAddressOn(network).orElseThrow(() -> new IllegalStateException(
                    "Floci has no address on AMP's backend network " + network + " for Cortex to reach it at"))
                    + ":" + reachableEndpoint.port();
        }
        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withName(containerName)
                // One container serves every workspace, in any account or Region, so the identity names the
                // service only, as the EventBridge Pipes Kafka bridge's does.
                .withLabels(ContainerStorageHelper.ownedIdentityLabels(config, SERVICE, null, null, null))
                .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT))
                .withLabels(BackendNetworks.memberLabels(SERVICE))
                .withCmd(command())
                .withNetworkMode(network)
                .withLogRotation();
        // Floci running natively reaches it on the host's loopback; in a container, on its network.
        if (backendNetworks.exposesOnlyToItsNetwork()) {
            builder.withExposedPort(CORTEX_PORT);
        } else {
            builder.withLoopbackPortBinding(CORTEX_PORT, 0);
        }
        if (!flociJoins) {
            // Floci's name resolves through its DNS server, which a container on the host's routes reaches. Without
            // that server the endpoint names host.docker.internal, which Linux Docker defines only when asked to.
            builder.withEmbeddedDns().withHostDockerInternalOnLinux();
        }
        if (keepsData()) {
            mountData(builder);
        }
        ContainerSpec spec = builder.build();
        ContainerInfo info = lifecycleManager.createAndStart(spec,
                id -> copyRuntimeConfig(id, CortexRuntimeConfig.EMPTY));
        containerId = info.containerId();
        followLog(containerId);
        EndpointInfo endpoint = info.getEndpoint(CORTEX_PORT);
        String url = "http://" + endpoint;
        try {
            SidecarHealthHelper.waitForHealth(url, READY_PATH);
        } catch (RuntimeException e) {
            try {
                removeManagedContainer();
            } catch (RuntimeException removal) {
                e.addSuppressed(removal);
            }
            throw e;
        }
        callbackUrl = callback;
        generation++;
        resolvedUrl = url;
        LOG.infov("Cortex for AMP is ready at {0}", resolvedUrl);
    }

    /** The volume's labels: the container's, so what finds one by them finds the other. */
    private static Map<String, String> volumeLabels() {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.resourceIdentityLabels("aps", null, null,
                null));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        return labels;
    }

    /**
     * Puts {@value #DATA_DIR} on the Floci-named volume, or in host-path mode on a directory under the host persistent
     * path, the runtime configuration copied there included.
     */
    private void mountData(ContainerBuilder.Builder builder) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            String volume = dataVolume();
            if (resetVolumeLeft) {
                // Tried this once: the Cortex started on it writes samples there that a later try would delete.
                // Should Docker fail again, nothing stored since names what it holds: samples no workspace reaches,
                // and rules the handover deletes.
                boolean anothers = isVolumeLeftToAnotherState();
                resetVolumeLeft = false;
                try {
                    if (!anothers) {
                        lifecycleManager.removeOwnedVolumeStrict(volume);
                    }
                } catch (RuntimeException e) {
                    LOG.warnv("Docker did not remove the Cortex volume a reset left: {0}", e.getMessage());
                }
            }
            lifecycleManager.ensureOwnedVolume(volume, volumeLabels());
            builder.withNamedVolume(volume, DATA_DIR);
            return;
        }
        String hostPath = ContainerStorageHelper.hostResourcePath(config, "aps", COMPONENT).toString();
        ContainerStorageHelper.ensureHostDir(containerDetector, hostPath);
        builder.withBind(hostPath, DATA_DIR);
    }

    private String containerName() {
        return ContainerStorageHelper.dockerName(config, CONTAINER_NAME);
    }

    private String dataVolume() {
        return ContainerStorageHelper.dockerName(config, DATA_VOLUME);
    }

    /** Whether a Cortex is in use: started by this manager, or given by {@value #URL_ENV}. */
    public boolean isStarted() {
        return resolvedUrl != null;
    }

    /**
     * {@link #ensureReady()} with the generation of the Cortex it gives: the count of the instances this manager has
     * made ready, so a caller that has handed one what it holds can tell when another has replaced it and is to be
     * handed everything again. Read together, so the URL is always the generation's.
     */
    public synchronized Ready ready() {
        return new Ready(ensureReady(), generation);
    }

    /**
     * A ready Cortex.
     *
     * @param url        its base URL
     * @param generation which of the instances this manager made ready it is
     */
    public record Ready(String url, long generation) {
    }

    /**
     * The Cortex in use, without starting one, waiting for it to answer or for a start under way: empty while none is,
     * or while another is being made ready. Read without this manager's lock, which a start holds until Cortex is
     * ready: a URL is given only after its generation moved, and taken away before the next one does, so a generation
     * read unchanged on both sides of the URL is that URL's.
     */
    public Optional<InUse> inUse() {
        long before = generation;
        String url = resolvedUrl;
        boolean startedHere = containerId != null;
        return url == null || generation != before ? Optional.empty()
                : Optional.of(new InUse(url, before, startedHere));
    }

    /**
     * A Cortex in use.
     *
     * @param url         its base URL
     * @param generation  which of the instances this manager made ready it is
     * @param startedHere whether this manager started it, so everything it has counted since was counted from its
     *                    start; a Cortex given by {@value #URL_ENV} may have counted before Floci used it
     */
    public record InUse(String url, long generation, boolean startedHere) {
    }

    /**
     * Gives the managed Cortex the runtime configuration, which it applies within a second.
     *
     * @return false when no managed container is running, as with a Cortex given by {@value #URL_ENV}
     */
    public synchronized boolean writeRuntimeConfig(String yaml) {
        if (containerId == null || resolvedUrl == null) {
            return false;
        }
        copyRuntimeConfig(containerId, yaml);
        return true;
    }

    private void copyRuntimeConfig(String id, String yaml) {
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), id, "/", RUNTIME_CONFIG,
                yaml.getBytes(StandardCharsets.UTF_8), 0644);
    }

    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    @Override
    public synchronized void stopManagedContainers() {
        // Forgotten first: a container that fails to stop still holds the samples written before the reset, so the
        // next use starts another, which removes it by name, rather than serving them.
        resolvedUrl = null;
        boolean reset = !shuttingDown && keepsData();
        if (reset) {
            // Marked first: should the container or the volume fail to go, the next Cortex is started on neither.
            resetVolumeLeft = true;
        }
        if (containerId != null) {
            LOG.info("Stopping the Cortex container for AMP");
            removeManagedContainer();
        }
        if (reset) {
            removeData();
            resetVolumeLeft = false;
        }
    }

    /**
     * Removes the volume with a reset, which removes every workspace, after the container a crash may have left on it;
     * one Docker fails to remove is removed before the next Cortex is started. A directory under the host persistent
     * path is left in place, as RDS and DocumentDB leave theirs: the next Cortex finds no workspace stored, so it is
     * made to delete every tenant it holds rule groups or an Alertmanager configuration of. Another Floci's container
     * and volume under the names stay, since their workspaces are not this one's, and so does the volume that a Floci on
     * another state directory created on this port.
     */
    private void removeData() {
        if (!ContainerStorageHelper.isNamedVolumeMode(config)) {
            return;
        }
        String name = containerName();
        lifecycleManager.ownContainerId(name, labels -> ContainerStorageHelper.isAdoptable(config, labels, SERVICE))
                .ifPresent(lifecycleManager::removeIfExistsStrict);
        if (isVolumeLeftToAnotherState()) {
            return;
        }
        VolumeRemoval removal = lifecycleManager.removeOwnedVolumeOutcome(dataVolume());
        // A container still under the name is another Floci's. A volume from before owner labels may be in use by it.
        if (removal == VolumeRemoval.FAILED && lifecycleManager.findByName(name).isEmpty()) {
            throw new IllegalStateException("Docker did not remove the Cortex volume " + dataVolume());
        }
        if (removal == VolumeRemoval.REMOVED) {
            LOG.info("Removed the Cortex volume for AMP with the reset");
        }
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
