package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.BackendAuthenticator;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.core.common.docker.StreamedCopies;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

/**
 * Manages backend Docker container lifecycle for RDS DB instances and clusters.
 * Starts postgres/mysql/mariadb containers and resolves the backend host:port for the auth proxy.
 * Every client of a container enters it through {@link #enterRuntime(String)}, which is how an Aurora Serverless
 * v2 cluster with MinCapacity 0 knows when it is idle enough to pause and when to resume.
 */
@ApplicationScoped
public class RdsContainerManager implements RdsBackendGate, RdsBackendEndpointResolver, Resettable, ShutdownHook,
        AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(RdsContainerManager.class);
    private static final Pattern SAFE_STORAGE_COMPONENT = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern MYSQL_PARAMETER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]*");
    private static final String SQLCMD = "/opt/mssql-tools18/bin/sqlcmd";
    /**
     * Where the server listens and keeps its data, which the proxy and the volume depend on, and
     * the settings that would lock the proxy out: it talks to the server without TLS, so
     * {@code require_secure_transport} refuses it, and {@code skip_grant_tables} turns
     * networking off.
     */
    private static final Set<String> FLOCI_CONTROLLED_MYSQL_PARAMETERS = Set.of(
            "bind_address", "datadir", "port", "require_secure_transport", "skip_grant_tables",
            "skip_networking", "socket");
    /** RDS parameters whose server option has another name: {@code time_zone} has no option of its own. */
    private static final Map<String, String> MYSQL_OPTION_NAMES = Map.of("time_zone", "default-time-zone");
    /** Seconds a database is given to stop before its container is removed: the default of stopAndRemoveStrict. */
    private static final int STOP_TIMEOUT_SECONDS = 5;
    private static final long SERVER_START_POLL_MILLIS = 200;
    /**
     * The role RDS for PostgreSQL runs its own management tasks as ("rdsadmin – A role that's created to handle
     * many of the management tasks that the administrator with superuser privileges would perform on a
     * standalone PostgreSQL database", RDS User Guide, "Understanding the rds_superuser role"). A PostgreSQL
     * backend is initialized as this role, and the master user is created as an ordinary role beside it.
     */
    static final String POSTGRES_ADMIN_ROLE = "rdsadmin";

    /** The event triggers of {@link #postgresExtensionPrivilegeSql}. */
    static final Set<String> POSTGRES_EVENT_TRIGGERS = Set.of("floci_extension_guard",
            "floci_extension_privilege_grant", "floci_extension_privilege_revoke");

    /** The extensions RDS supports that PostgreSQL does not mark trusted, which the master user may create. */
    static final List<String> UNTRUSTED_EXTENSIONS = List.of("dblink", "pg_cron", "pg_stat_statements", "vector");

    /** The roles of PostgreSQL that read, write and run files of the server as its own user, as SQL literals. */
    private static final String SERVER_FILE_ROLES =
            "'pg_execute_server_program', 'pg_read_server_files', 'pg_write_server_files'";

    /** The bootstrap superuser of a PostgreSQL cluster, whatever initdb named it. */
    private static final String POSTGRES_SUPERUSER_SQL = "SELECT rolname FROM pg_catalog.pg_roles WHERE oid = 10";

    /**
     * Has the session give text in UTF-8, unless its database has an encoding PostgreSQL cannot always convert to it.
     * Returns no row.
     */
    private static final String POSTGRES_READ_UTF8_SQL = "SELECT WHERE pg_catalog.set_config('client_encoding', "
            + "CASE WHEN pg_catalog.getdatabaseencoding() IN ('SQL_ASCII', 'MULE_INTERNAL')"
            + " THEN 'SQL_ASCII' ELSE 'UTF8' END, false) IS NULL";

    /** The Floci process run that created a snapshot export's container, which never outlives its export. */
    static final String EXPORT_RUN_LABEL = FlociLabels.key("rds.export.run");
    private static final String EXPORT_RUN_ID = UUID.randomUUID().toString();

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final ServiceConfigAccess serviceConfigAccess;
    private final long uploadBackoffMillis;
    private final Map<String, RdsContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private final Map<String, String> activeStorageOwners = new ConcurrentHashMap<>();
    private final Set<String> claimedRuntimes = ConcurrentHashMap.newKeySet();
    private final Set<String> cleanupPending = ConcurrentHashMap.newKeySet();
    private final Set<String> preCreateCleanupPending = ConcurrentHashMap.newKeySet();
    private final Set<String> parameterGroupRefusals = ConcurrentHashMap.newKeySet();
    private volatile boolean dockerUnavailableLogged;
    // Auto-pause state of every running container, by runtime id. The timer thread only keeps
    // time: each task it fires runs on a virtual thread of its own, since a pause first asks the
    // RDS service whether the cluster may pause. Events reach the listener one at a time, in order.
    private final Map<String, AutoPauseController> autoPauses = new ConcurrentHashMap<>();
    private final ScheduledExecutorService autoPauseTimer = Executors.newSingleThreadScheduledExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "rds-auto-pause-timer");
                thread.setDaemon(true);
                return thread;
            });
    private final ExecutorService autoPauseEvents = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("rds-auto-pause-events").factory());
    /** How long a server gets to start listening. */
    Duration serverStartLimit = Duration.ofSeconds(120);
    private final AutoPauseController.Freezer dockerFreezer = new AutoPauseController.Freezer() {
        @Override
        public void pause(String containerId) {
            pauseContainer(containerId);
        }

        @Override
        public void unpause(String containerId) {
            unpauseContainer(containerId);
        }
    };

    @Inject
    public RdsContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               EmulatorConfig config,
                               RegionResolver regionResolver,
                               ServiceConfigAccess serviceConfigAccess) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, config,
                regionResolver, serviceConfigAccess, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    RdsContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        EmulatorConfig config,
                        RegionResolver regionResolver,
                        ServiceConfigAccess serviceConfigAccess,
                        long uploadBackoffMillis) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.serviceConfigAccess = serviceConfigAccess;
        this.uploadBackoffMillis = uploadBackoffMillis;
    }

    public RdsContainerHandle start(String instanceId, String volumeId, DatabaseEngine engine,
                                    String image, String masterUsername,
                                    String masterPassword, String dbName) {
        return start(instanceId, instanceId, volumeId, engine, image,
                masterUsername, masterPassword, dbName);
    }

    public RdsContainerHandle start(
            String runtimeId, String instanceId, String volumeId, DatabaseEngine engine,
            String image, String masterUsername, String masterPassword, String dbName) {
        String exactVolumeName = ContainerStorageHelper.resourceName(
                config, "rds", volumeId, instanceId);
        return start(runtimeId, instanceId, instanceId, exactVolumeName,
                engine, image, masterUsername, masterPassword, dbName);
    }

    /**
     * Attempts {@link #start} and reports the backend as unavailable instead of propagating the
     * failure when the cause is that no Docker daemon is reachable from Floci: Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start database containers.
     * <p>
     * A handle retained by an earlier cleanup failure is cleaned up first, so a container
     * created just before the daemon went away, or one whose stop failed after its proxy did
     * not start, is removed once the daemon is back instead of blocking the runtime's next
     * start. An identity that names only the fixed container name came from a
     * start that failed before Docker created anything, and is dropped when the daemon is
     * unreachable so the runtime can retry.
     *
     * A server that stops while starting with its parameter group's options leaves no container
     * either, and {@link #refusedParameterGroup} reports it until the runtime's next start.
     *
     * @param engineParameters the overrides of the parameter group the engine runs with
     * @return the container handle, or {@code null} when no Docker daemon is reachable or the
     *         server refused its parameter group
     */
    public RdsContainerHandle tryStart(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters) {
        return tryStart(runtimeId, instanceId, containerStorageResourceId, dockerVolumeName, engine, image,
                masterUsername, masterPassword, dbName, engineParameters, RdsServerOptions.NONE);
    }

    /** As the other {@code tryStart}, with the {@code options} of this server. */
    public RdsContainerHandle tryStart(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters, RdsServerOptions options) {
        String effectiveRuntimeId = runtimeId == null || runtimeId.isBlank() ? instanceId : runtimeId;
        parameterGroupRefusals.remove(effectiveRuntimeId);
        try {
            retryRetainedCleanup(effectiveRuntimeId);
            RdsContainerHandle handle = start(runtimeId, instanceId, containerStorageResourceId,
                    dockerVolumeName, engine, image, masterUsername, masterPassword, dbName,
                    engineParameters, options, false);
            dockerUnavailableLogged = false;
            return handle;
        } catch (ParameterGroupRefusedException e) {
            parameterGroupRefusals.add(effectiveRuntimeId);
            LOG.warnv("The database of {0} did not start with its parameter group, so it reports "
                    + "incompatible-parameters until a reboot starts it with values the server accepts: {1}",
                    instanceId, e.getMessage());
            return null;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            // The retained identity names the container, which is the normalised form of the
            // volume name: a pre-migration volume keeps its legacy name while its container takes
            // the current prefix, so the two are no longer the same string.
            discardNeverCreatedIdentity(effectiveRuntimeId,
                    ContainerStorageHelper.dockerName(config, dockerVolumeName));
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). RDS metadata operations "
                        + "keep working and DB instances still reach ''available'', but they have no "
                        + "backing database container until a daemon becomes reachable.",
                        e.getMessage());
            }
            return null;
        }
    }

    /**
     * Whether the runtime's last start found its server refusing the parameter group's options,
     * which AWS reports as incompatible-parameters.
     */
    public boolean refusedParameterGroup(String runtimeId) {
        return runtimeId != null && parameterGroupRefusals.contains(runtimeId);
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /**
     * A handle retained because its cleanup failed, whether from a failed start or from a stop
     * that could not remove the container, is cleaned up before the runtime starts again. A live
     * handle that is not pending cleanup is left alone, so a concurrent duplicate start is still
     * rejected by {@link #start}.
     */
    private void retryRetainedCleanup(String runtimeId) {
        RdsContainerHandle retained = activeContainers.get(runtimeId);
        if (retained != null && cleanupPending.contains(runtimeId)) {
            stop(retained);
        }
    }

    private void discardNeverCreatedIdentity(String runtimeId, String containerName) {
        RdsContainerHandle retained = activeContainers.get(runtimeId);
        if (retained == null || !preCreateCleanupPending.contains(runtimeId)
                || retained.getHost() != null
                || !retained.getContainerId().equals(containerName)) {
            return;
        }
        activeContainers.remove(runtimeId, retained);
        releaseOwnership(retained.getStorageKey(), retained.getContainerKey(), runtimeId);
    }

    public RdsContainerHandle start(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName) {
        return start(runtimeId, instanceId, containerStorageResourceId, dockerVolumeName,
                engine, image, masterUsername, masterPassword, dbName, Map.of(), RdsServerOptions.NONE, false);
    }

    public RdsContainerHandle start(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters) {
        return start(runtimeId, instanceId, containerStorageResourceId, dockerVolumeName,
                engine, image, masterUsername, masterPassword, dbName, engineParameters, RdsServerOptions.NONE,
                false);
    }

    /**
     * Starts the PostgreSQL container a snapshot export restores into. {@code runtimeArn} gives it
     * the task's account and region, and {@code volumeId}, unique to the task, names the container
     * and its volume. It backs no DB instance, so its log goes to no instance's log group, it never
     * pauses, and its data lives in a Docker volume of its own in every storage mode, which
     * {@link #discardExport} removes once the export ends.
     */
    public RdsContainerHandle startForExport(String runtimeArn, String exportTaskIdentifier, String volumeId,
                                             String image, String masterUsername, String masterPassword) {
        return start(runtimeArn, exportTaskIdentifier, volumeId, exportVolumeName(volumeId),
                DatabaseEngine.POSTGRES, image, masterUsername, masterPassword, null, Map.of(),
                RdsServerOptions.NONE, true);
    }

    /**
     * Removes an export's container, if it is still there, and its volume, which no storage mode
     * keeps. Also clears what an export left behind when Floci stopped while it ran.
     */
    public void discardExport(String volumeId) {
        String volumeName = exportVolumeName(volumeId);
        // Only a container this Floci created under the name goes, by its ID; anything else fails the discard and
        // is kept, with the volume it may be using.
        ContainerStorageHelper.removeStaleExactNameStrict(
                config, lifecycleManager, ContainerStorageHelper.dockerName(config, volumeName), true);
        lifecycleManager.removeOwnedVolumeStrict(volumeName);
    }

    private String exportVolumeName(String volumeId) {
        return ContainerStorageHelper.resourceName(config, "rds", volumeId, volumeId);
    }

    private RdsContainerHandle start(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters, RdsServerOptions options, boolean ephemeral) {
        LOG.infov("Starting RDS backend container for instance: {0} engine={1}", instanceId, engine);

        String effectiveRuntimeId = runtimeId == null || runtimeId.isBlank()
                ? instanceId : runtimeId;
        String storageResourceId = requireSafeStorageComponent(
                containerStorageResourceId, "container storage resource ID");
        String exactVolumeName = requireSafeStorageComponent(
                dockerVolumeName, "Docker volume name");
        Optional<Integer> memoryMb = config.services().rds().containerMemoryMb();
        Optional<Integer> cpuUnits = config.services().rds().containerCpuUnits();
        ContainerStorageHelper.requirePositiveLimits("floci.services.rds", memoryMb, cpuUnits);
        int enginePort = engine.defaultPort();
        // The volume keeps whatever name it was persisted under, including a legacy one, because
        // it holds the data. The container is disposable, so it always takes the current prefix;
        // dockerName normalises an already-prefixed input, which is what makes that possible.
        String containerName = ContainerStorageHelper.dockerName(config, exactVolumeName);
        String storageKey = storageKey(storageResourceId, exactVolumeName);
        String containerKey = "container:" + containerName;
        if (!claimedRuntimes.add(effectiveRuntimeId)) {
            throw new IllegalStateException(
                    "RDS runtime " + effectiveRuntimeId + " already has an active container");
        }
        try {
            claimStorage(storageKey, effectiveRuntimeId);
        } catch (RuntimeException | Error e) {
            claimedRuntimes.remove(effectiveRuntimeId);
            throw e;
        }
        try {
            claimStorage(containerKey, effectiveRuntimeId);
        } catch (RuntimeException | Error e) {
            releaseOwnership(storageKey, null, effectiveRuntimeId);
            throw e;
        }

        String cleanupContainerId = containerName;
        boolean cleanupByName = true;
        boolean createAttempted = false;
        RdsContainerHandle handle = null;
        try {
            // Remove any stale container with the same name only after storage ownership is
            // secured. The legacy-named twin must go too: a container left by a pre-migration
            // version still holds this volume's engine lock, and failing to clear it must abort
            // the start rather than surface later as a corrupt-looking database. Either goes only
            // when this Floci created it, by its ID; a name held by anything else fails the start
            // and is kept.
            ContainerStorageHelper.removeStaleContainerStrict(config, lifecycleManager, containerName, true);
            cleanupContainerId = null;

            // Build environment variables
            List<String> envVars = buildEnvVars(engine, masterUsername, masterPassword, dbName);
            envVars.addAll(options.environment());

            RuntimeIdentity runtimeIdentity = resolveRuntimeIdentity(effectiveRuntimeId);

        // Build container spec with bind mounts for persistence. Publish the
        // engine port to the host only in native mode; in Docker mode the auth
        // proxy reaches the DB via the container network.
            ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                    .withName(containerName)
                    .withEnv(envVars)
                    .withDockerNetwork(config.services().rds().dockerNetwork())
                    .withLogRotation()
                    .withLabels(containerLabels(instanceId, runtimeIdentity, ephemeral));
            ContainerStorageHelper.applyLimits(specBuilder, memoryMb, cpuUnits);
            if (!ephemeral) {
                // Only a container whose log is attached below gets it pushed; an ephemeral one is never read.
                specBuilder.withPushedLogs();
            }

            if (!containerDetector.isRunningInContainer()) {
                // Only Floci's proxy and exporter dial the database: its port never leaves the host's loopback address.
                specBuilder.withLoopbackPortBinding(enginePort, 0);
            } else {
                specBuilder.withExposedPort(enginePort);
            }

        // Handle persistence mounting
            if (ephemeral) {
                ContainerStorageHelper.applyOwnedNamedVolume(specBuilder, lifecycleManager, exactVolumeName,
                        engineDefaultDataPath(engine, image));
            } else {
                addPersistenceMounts(
                        specBuilder, storageResourceId, exactVolumeName, engine, image);
            }

        // Add engine-specific command
        List<String> cmd = buildContainerCmd(engine, image, engineParameters);
        if (!cmd.isEmpty()) {
            specBuilder.withCmd(cmd);
        }

            ContainerSpec spec = specBuilder.build();

        // Create and start container separately so a failed start retains the cleanup identity.
            // The fixed name remains a valid cleanup identity if create succeeds but its response
            // is lost before Docker returns the generated ID.
            cleanupContainerId = containerName;
            createAttempted = true;
            String createdContainerId = lifecycleManager.create(spec);
            cleanupContainerId = createdContainerId;
            cleanupByName = false;
            if (needsMasterGrant(engine, masterUsername)) {
                installMasterGrantInitScript(createdContainerId, masterUsername);
            }
            if (engine == DatabaseEngine.POSTGRES) {
                installPostgresMasterInitScript(createdContainerId, postgresFirstStartSql(masterUsername,
                        masterPassword, dbName, options.iamMasterLogin()));
            }
            ContainerInfo info = lifecycleManager.startCreated(createdContainerId, spec);
            EndpointInfo endpoint = info.getEndpoint(enginePort);

            LOG.infov("RDS backend for instance {0}: {1}", instanceId, endpoint);
            if (!engineParameterOptions(engine, engineParameters).isEmpty()) {
                awaitServerWithParameterGroup(containerName, info.containerId(), enginePort);
            }
            RdsContainerHandle.PostgresSuperuser postgresSuperuser = initializeEngine(
                    containerName, info.containerId(), engine, masterUsername, masterPassword, dbName);

            handle = new RdsContainerHandle(
                    info.containerId(), effectiveRuntimeId, instanceId,
                    endpoint.host(), endpoint.port(), storageKey, containerKey);
            handle.setPostgresSuperuser(postgresSuperuser);

        // Attach log streaming
            if (!ephemeral) {
                String shortId = info.containerId().length() >= 8
                        ? info.containerId().substring(0, 8)
                        : info.containerId();
                String logGroup = "/aws/rds/instance/" + instanceId + "/error";
                String logStream = logStreamer.generateLogStreamName(shortId);

                Closeable logHandle = runtimeIdentity.arnAccountId() != null
                        ? logStreamer.attachPolledForAccount(
                                runtimeIdentity.arnAccountId(), info.containerId(), logGroup,
                                logStream, runtimeIdentity.region(), "rds:" + effectiveRuntimeId)
                        : logStreamer.attachPolled(
                                info.containerId(), logGroup, logStream, runtimeIdentity.region(),
                                "rds:" + effectiveRuntimeId);
                handle.setLogStream(logHandle);
            }
            // Before the handle is returned, so that the connections of every proxy started on it
            // are counted from the first one.
            if (!ephemeral) {
                registerAutoPause(effectiveRuntimeId, handle);
            }
            activeContainers.put(effectiveRuntimeId, handle);

            return handle;
        } catch (RuntimeException | Error e) {
            if (handle != null) {
                activeContainers.remove(effectiveRuntimeId, handle);
            }
            boolean cleaned = cleanupContainerId == null;
            if (cleanupContainerId != null) {
                try {
                    if (cleanupByName) {
                        // No container ID yet: only a container this Floci created under the name
                        // goes, by its ID, and anything else is kept.
                        ContainerStorageHelper.removeStaleExactNameStrict(
                                config, lifecycleManager, containerName, true);
                    } else {
                        lifecycleManager.stopAndRemoveStrict(
                                cleanupContainerId,
                                handle != null ? handle.getLogStream() : null,
                                STOP_TIMEOUT_SECONDS, true);
                    }
                    cleaned = true;
                } catch (RuntimeException | Error cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                    RdsContainerHandle retained = handle != null ? handle
                            : new RdsContainerHandle(
                            cleanupContainerId, effectiveRuntimeId, instanceId,
                            null, 0, storageKey, containerKey);
                    activeContainers.put(effectiveRuntimeId, retained);
                    cleanupPending.add(effectiveRuntimeId);
                    if (!createAttempted) {
                        preCreateCleanupPending.add(effectiveRuntimeId);
                    }
                    LOG.errorv(cleanupFailure,
                            "Failed to clean up RDS container {0}; retaining storage ownership for {1}",
                            cleanupContainerId, effectiveRuntimeId);
                }
            }
            if (cleaned) {
                releaseOwnership(storageKey, containerKey, effectiveRuntimeId);
            }
            throw e;
        }
    }

    /**
     * Resolves the region and account id backing an RDS runtime identity. {@code accountId} is
     * never blank (falls back to {@link RegionResolver#getAccountId}); {@code arnAccountId} keeps
     * the pre-existing null-when-absent semantics that log-stream routing depends on to pick
     * between {@code attach} and {@code attachForAccount}.
     */
    private RuntimeIdentity resolveRuntimeIdentity(String runtimeId) {
        String region = regionResolver.getDefaultRegion();
        String arnAccountId = null;
        try {
            AwsArnUtils.Arn runtimeArn = AwsArnUtils.parse(runtimeId);
            if ("rds".equals(runtimeArn.service())) {
                if (!runtimeArn.region().isBlank()) {
                    region = runtimeArn.region();
                }
                if (!runtimeArn.accountId().isBlank()) {
                    arnAccountId = runtimeArn.accountId();
                }
            }
        } catch (IllegalArgumentException ignored) {
            LOG.debugv("Using legacy RDS runtime identity for log routing: {0}", runtimeId);
        }
        String accountId = arnAccountId != null ? arnAccountId : regionResolver.getAccountId();
        return new RuntimeIdentity(region, accountId, arnAccountId);
    }

    private record RuntimeIdentity(String region, String accountId, String arnAccountId) {}

    /**
     * The identity labels plus this Floci's owner, which is what lets a later start or delete remove the container
     * by its name; a snapshot export's container also carries the process run that created it.
     */
    private Map<String, String> containerLabels(String instanceId, RuntimeIdentity runtimeIdentity,
                                                boolean ephemeral) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.ownedIdentityLabels(
                config, "rds", instanceId, runtimeIdentity.accountId(), runtimeIdentity.region()));
        if (ephemeral) {
            labels.put(EXPORT_RUN_LABEL, EXPORT_RUN_ID);
        }
        return labels;
    }

    /**
     * Whether a handle holds its runtime's fixed container name rather than a container ID. A start that failed
     * before Docker returned an ID, or a delete that could not clear the name, retains the name with the container
     * key {@code container:<name>}. A record persisted from such a handle is rebuilt without that key after a
     * restart, and still carries Floci's name prefix, which a hexadecimal Docker ID never does.
     */
    private static boolean holdsContainerName(RdsContainerHandle handle) {
        String containerId = handle.getContainerId();
        if (containerId == null) {
            return false;
        }
        if (handle.getContainerKey() != null) {
            return handle.getContainerKey().equals("container:" + containerId);
        }
        return containerId.startsWith(ContainerStorageHelper.NAME_PREFIX + "-");
    }

    public void stop(RdsContainerHandle handle) {
        if (handle == null) {
            return;
        }
        RdsContainerHandle active = activeContainers.get(handle.getRuntimeId());
        RdsContainerHandle effectiveHandle = active != null ? active : handle;
        releaseAutoPause(effectiveHandle.getRuntimeId());
        try {
            if (holdsContainerName(effectiveHandle)) {
                // Only a container this Floci created under the name or its legacy twin goes, by its
                // ID; anything else fails the stop, and the handle stays retained for a retry.
                ContainerStorageHelper.removeStaleContainerStrict(
                        config, lifecycleManager, effectiveHandle.getContainerId(), true);
            } else {
                lifecycleManager.stopAndRemoveStrict(
                        effectiveHandle.getContainerId(), effectiveHandle.getLogStream(),
                        STOP_TIMEOUT_SECONDS, true);
            }
        } catch (RuntimeException | Error e) {
            activeContainers.putIfAbsent(effectiveHandle.getRuntimeId(), effectiveHandle);
            claimedRuntimes.add(effectiveHandle.getRuntimeId());
            cleanupPending.add(effectiveHandle.getRuntimeId());
            throw e;
        }
        activeContainers.remove(effectiveHandle.getRuntimeId(), effectiveHandle);
        releaseOwnership(
                effectiveHandle.getStorageKey(), effectiveHandle.getContainerKey(),
                effectiveHandle.getRuntimeId());
    }

    /**
     * Retries cleanup for a runtime retained after an earlier stop failure.
     *
     * <p>The persisted RDS model intentionally clears stale Docker endpoint fields after a failed
     * restore. The runtime ARN remains stable and is therefore the safe lookup key for a later
     * delete retry.
     */
    public void stopByRuntimeId(String runtimeId) {
        if (runtimeId == null || runtimeId.isBlank()) {
            return;
        }
        RdsContainerHandle active = activeContainers.get(runtimeId);
        if (active != null) {
            stop(active);
        }
    }

    /** Removes a failed creation's container even after its transient Docker handle is lost. */
    public void stopForDelete(String runtimeId, String dockerVolumeName) {
        stopByRuntimeId(runtimeId);
        String exactVolumeName = requireSafeStorageComponent(dockerVolumeName, "Docker volume name");
        String currentName = ContainerStorageHelper.dockerName(config, exactVolumeName);
        String legacyName = ContainerStorageHelper.legacyDockerName(config, exactVolumeName);
        String currentKey = "container:" + currentName;
        String legacyKey = legacyName.equals(currentName) ? null : "container:" + legacyName;
        if (!claimedRuntimes.add(runtimeId)) {
            throw new IllegalStateException("RDS runtime " + runtimeId + " already has an active container");
        }
        boolean cleanupPendingForRetry = false;
        try {
            claimStorage(currentKey, runtimeId);
            if (legacyKey != null) {
                claimStorage(legacyKey, runtimeId);
            }
            try {
                // Only a container this Floci created under either name goes, by its ID; anything
                // else fails the delete and is kept.
                ContainerStorageHelper.removeStaleContainerStrict(config, lifecycleManager, currentName, true);
            } catch (RuntimeException | Error e) {
                // The retained handle holds the current name under its container key, so its retry
                // clears both names through the same check.
                activeContainers.put(runtimeId, new RdsContainerHandle(
                        currentName, runtimeId, runtimeId, null, 0, legacyKey, currentKey));
                cleanupPending.add(runtimeId);
                cleanupPendingForRetry = true;
                throw e;
            }
        } finally {
            if (!cleanupPendingForRetry) {
                releaseOwnership(currentKey, legacyKey, runtimeId);
            }
        }
    }

    /**
     * Probes a backing RDS container. UNKNOWN means the Docker probe failed and the container's
     * state is not known, which is not the same as the container being gone.
     */
    public ContainerLiveness probeContainer(String containerId) {
        if (containerId == null || containerId.isBlank()) {
            return ContainerLiveness.NOT_RUNNING;
        }
        return lifecycleManager.probeContainer(containerId);
    }

    /** Resolves the current endpoint for the container owned by an RDS runtime. */
    public EndpointInfo resolveBackendEndpoint(String runtimeId, DatabaseEngine engine) {
        if (runtimeId == null || runtimeId.isBlank()) {
            throw new IllegalArgumentException("RDS runtime ID is required to resolve its backend endpoint");
        }
        RdsContainerHandle handle = activeContainers.get(runtimeId);
        if (handle == null) {
            throw new IllegalStateException("RDS runtime " + runtimeId + " has no active container");
        }
        String preferredNetwork = containerBuilder.resolveDockerNetwork(
                config.services().rds().dockerNetwork()).orElse(null);
        return lifecycleManager.resolveEndpoint(
                handle.getContainerId(), engine.defaultPort(), preferredNetwork);
    }

    /**
     * Moves a runtime to a new id, as a rename of its instance or cluster, which changes its ARN,
     * and a blue/green switchover do. The running container, its storage claims, pending cleanup and
     * auto-pause follow the instance, so a later stop or delete under the new ARN still finds
     * them. The container itself is not touched.
     */
    public void renameRuntime(String oldRuntimeId, String newRuntimeId, String newInstanceId) {
        if (oldRuntimeId == null || newRuntimeId == null || oldRuntimeId.equals(newRuntimeId)) {
            return;
        }
        if (activeContainers.containsKey(newRuntimeId) || claimedRuntimes.contains(newRuntimeId)) {
            throw new IllegalStateException("RDS runtime " + newRuntimeId + " already has an active container");
        }
        RdsContainerHandle handle = activeContainers.remove(oldRuntimeId);
        if (handle != null) {
            RdsContainerHandle moved = new RdsContainerHandle(handle.getContainerId(), newRuntimeId,
                    newInstanceId, handle.getHost(), handle.getPort(),
                    handle.getStorageKey(), handle.getContainerKey());
            moved.setLogStream(handle.getLogStream());
            moved.setPostgresSuperuser(handle.getPostgresSuperuser());
            activeContainers.put(newRuntimeId, moved);
        }
        activeStorageOwners.replaceAll((key, owner) -> owner.equals(oldRuntimeId) ? newRuntimeId : owner);
        for (Set<String> runtimes : List.of(claimedRuntimes, cleanupPending, preCreateCleanupPending,
                parameterGroupRefusals)) {
            if (runtimes.remove(oldRuntimeId)) {
                runtimes.add(newRuntimeId);
            }
        }
        AutoPauseController autoPause = autoPauses.remove(oldRuntimeId);
        if (autoPause != null) {
            autoPauses.put(newRuntimeId, autoPause);
        }
    }

    /** Returns the retained runtime handle used to persist cleanup identity after a failed start. */
    public RdsContainerHandle getActiveHandle(String runtimeId) {
        if (runtimeId == null || runtimeId.isBlank()) {
            return null;
        }
        return activeContainers.get(runtimeId);
    }

    @Override
    public String shutdownHookName() {
        return "RDS container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 30;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAllForReset() {
        ContainerTeardowns.stopForReset(List.copyOf(activeContainers.values()), this::stop);
    }

    public void stopAll() {
        List<RdsContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} RDS container(s)", handles.size());
        }
        ContainerTeardowns.stopContainers(handles, handle -> {
            try {
                stop(handle);
            } catch (RuntimeException | Error e) {
                LOG.warnv(e, "Failed to stop RDS container {0}; continuing",
                        handle.getContainerId());
            }
        }, "Could not stop every RDS container");
    }

    /** Stops the account's containers, which also ends their auto-pause. A runtime is known by its database's ARN. */
    @Override
    public void purgeAccount(String accountId) {
        AccountPurgeable.purgeEach(activeContainers.entrySet().stream()
                .filter(active -> isIn(accountId, active.getKey())).map(Map.Entry::getValue).toList(), this::stop);
        parameterGroupRefusals.removeIf(runtimeId -> isIn(accountId, runtimeId));
    }

    private static boolean isIn(String accountId, String runtimeId) {
        return accountId.equals(AwsArnUtils.accountOrDefault(runtimeId, null));
    }

    /**
     * Applies an Aurora Serverless v2 auto-pause interval to a running container: it pauses once
     * no client has used it for that many seconds, and a null interval, for MinCapacity above 0
     * or with auto-pause turned off, keeps it running. The listener decides whether the cluster
     * may pause at that moment and is told each step.
     */
    public void configureAutoPause(String runtimeId, Integer secondsUntilAutoPause,
                                   AutoPauseListener listener) {
        AutoPauseController controller = runtimeId != null ? autoPauses.get(runtimeId) : null;
        if (controller == null) {
            return;
        }
        boolean enabled = config.services().rds().auroraAutoPauseEnabled();
        controller.configure(enabled ? secondsUntilAutoPause : null, listener);
    }

    @Override
    public Lease enterRuntime(String runtimeId) throws InterruptedException {
        return enterRuntime(runtimeId, true);
    }

    @Override
    public Lease enterRuntime(String runtimeId, boolean waitForResume) throws InterruptedException {
        if (runtimeId == null || runtimeId.isBlank()) {
            throw new IllegalArgumentException("RDS runtime ID is required to enter its backend");
        }
        AutoPauseController controller = autoPauses.get(runtimeId);
        return controller != null ? controller.acquire(waitForResume) : Lease.NONE;
    }

    /** Returns a running backend for passive observation without acquiring a client lease or waking it. */
    public RdsContainerHandle postgresTelemetryBackend(String runtimeId) {
        AutoPauseController controller = autoPauses.get(runtimeId);
        if (controller != null && controller.state() != AutoPauseController.State.RUNNING) {
            return null;
        }
        return activeContainers.get(runtimeId);
    }

    /**
     * Runs a runtime's auto-pause idle check now instead of after SecondsUntilAutoPause, which
     * the API does not let drop below 300 seconds. Returns whether the container paused.
     */
    boolean pauseIfIdle(String runtimeId) {
        AutoPauseController controller = autoPauses.get(runtimeId);
        return controller != null && controller.pauseIfIdle();
    }

    /**
     * Release auto-pause for any runtime still tracked after the best-effort reset teardown.
     */
    @Override
    public void clear() {
        for (String runtimeId : List.copyOf(autoPauses.keySet())) {
            releaseAutoPause(runtimeId);
        }
        parameterGroupRefusals.clear();
    }

    @PreDestroy
    void shutdownAutoPause() {
        autoPauseTimer.shutdownNow();
        autoPauseEvents.shutdownNow();
    }

    private void registerAutoPause(String runtimeId, RdsContainerHandle handle) {
        Duration resumeDelay = Duration.ofMillis(
                Math.max(0, config.services().rds().auroraResumeDelayMillis()));
        AutoPauseController controller = new AutoPauseController(
                handle.getContainerId(), handle.getHost(), handle.getPort(), dockerFreezer,
                this::scheduleAutoPauseTask, autoPauseEvents, Clock.systemUTC(), resumeDelay);
        // Drop any controller still tied to this endpoint: Docker may have removed its container
        // without Floci observing the stop before assigning the endpoint to this runtime.
        for (Map.Entry<String, AutoPauseController> entry : List.copyOf(autoPauses.entrySet())) {
            if (entry.getValue().serves(handle.getHost(), handle.getPort())
                    && autoPauses.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close();
            }
        }
        AutoPauseController previous = autoPauses.put(runtimeId, controller);
        if (previous != null) {
            previous.close();
        }
    }

    /** Stops a runtime's auto-pause before its container goes away, thawing it when paused. */
    private void releaseAutoPause(String runtimeId) {
        AutoPauseController controller = autoPauses.remove(runtimeId);
        if (controller != null) {
            controller.close();
        }
    }

    /** Keeps a container awake, resuming it first, while Floci runs a command inside it. */
    private Lease holdContainer(String containerId) {
        if (containerId == null) {
            return Lease.NONE;
        }
        for (AutoPauseController controller : autoPauses.values()) {
            if (controller.runs(containerId)) {
                try {
                    return controller.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "Interrupted while resuming RDS container " + containerId, e);
                }
            }
        }
        return Lease.NONE;
    }

    private Future<?> scheduleAutoPauseTask(Runnable task, Duration delay) {
        try {
            return autoPauseTimer.schedule(
                    () -> Thread.ofVirtual().name("rds-auto-pause").start(task),
                    delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("RDS auto-pause timer is shut down", e);
        }
    }

    private void pauseContainer(String containerId) {
        try {
            lifecycleManager.getDockerClient().pauseContainerCmd(containerId).exec();
        } catch (RuntimeException e) {
            // Docker refuses to pause a paused container; that one is where it should be.
            if (!isRunning(containerId, true)) {
                throw e;
            }
        }
    }

    private void unpauseContainer(String containerId) {
        try {
            lifecycleManager.getDockerClient().unpauseContainerCmd(containerId).exec();
        } catch (RuntimeException e) {
            // Docker refuses to unpause a container that is not paused, as after a manual
            // `docker unpause`; one still running is where it should be.
            if (!isRunning(containerId, false)) {
                throw e;
            }
        }
    }

    /** Whether the container runs, paused or not as asked; false when Docker cannot say. */
    private boolean isRunning(String containerId, boolean paused) {
        try {
            InspectContainerResponse.ContainerState state =
                    lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec().getState();
            return state != null && Boolean.TRUE.equals(state.getRunning())
                    && paused == Boolean.TRUE.equals(state.getPaused());
        } catch (RuntimeException e) {
            LOG.debugv("Could not inspect RDS container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    private void addPersistenceMounts(
            ContainerBuilder.Builder specBuilder, String storageResourceId,
            String exactVolumeName, DatabaseEngine engine, String image) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.applyOwnedNamedVolume(
                    specBuilder, lifecycleManager, exactVolumeName,
                    engineDefaultDataPath(engine, image));
            return;
        }

        // Legacy host-path mode: host-persistent-path is an absolute path
        String hostDataPath = ContainerStorageHelper.hostResourcePath(
                config, "rds", storageResourceId).toString();
        ContainerStorageHelper.ensureHostDir(containerDetector, hostDataPath);
        specBuilder.withBind(hostDataPath, engineDefaultDataPath(engine, image));
    }

    static String engineDefaultDataPath(DatabaseEngine engine, String image) {
        return switch (engine) {
            case POSTGRES -> postgresDataPath(image);
            case MYSQL, MARIADB -> "/var/lib/mysql";
            case SQLSERVER -> "/var/opt/mssql";
        };
    }

    private static String postgresDataPath(String image) {
        if (postgresImageMajorVersion(image) >= 18) {
            return "/var/lib/postgresql";
        }
        return "/var/lib/postgresql/data";
    }

    private static int postgresImageMajorVersion(String image) {
        if (image == null || image.isBlank()) {
            return -1;
        }
        String reference = image;
        int digestSeparator = reference.indexOf('@');
        if (digestSeparator >= 0) {
            reference = reference.substring(0, digestSeparator);
        }
        int slashSeparator = reference.lastIndexOf('/');
        int tagSeparator = reference.lastIndexOf(':');
        if (tagSeparator < slashSeparator || tagSeparator == reference.length() - 1) {
            return -1;
        }
        String tag = reference.substring(tagSeparator + 1);
        int end = 0;
        while (end < tag.length() && Character.isDigit(tag.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return -1;
        }
        return Integer.parseInt(tag.substring(0, end));
    }

    /** Returns a PostgreSQL backend's superuser, and null for the other engines. */
    private RdsContainerHandle.PostgresSuperuser initializeEngine(String containerName, String containerId,
                                                                 DatabaseEngine engine, String masterUsername,
                                                                 String masterPassword, String dbName) {
        switch (engine) {
            case POSTGRES -> {
                return initializePostgres(containerName, containerId, masterUsername);
            }
            case SQLSERVER -> initializeSqlServerMaster(containerName, containerId,
                    masterUsername, masterPassword);
            case MYSQL, MARIADB -> {
            }
        }
        return null;
    }

    /** The master user a PostgreSQL backend is created with: the requested one, else {@code postgres}. */
    static String effectivePostgresMaster(String masterUsername) {
        return (masterUsername != null && !masterUsername.isBlank()) ? masterUsername : "postgres";
    }

    /**
     * Whether a new PostgreSQL backend is initialized as {@link #POSTGRES_ADMIN_ROLE} with the master user created
     * beside it, as on RDS. A master user that is itself named after that role stays the bootstrap superuser.
     */
    static boolean bootstrapsAsAdminRole(String masterUsername) {
        return !POSTGRES_ADMIN_ROLE.equals(effectivePostgresMaster(masterUsername));
    }

    /**
     * What a new PostgreSQL backend runs once, while its data directory is initialized: {@link #postgresMasterInitSql}
     * unless the master user is the bootstrap superuser, and what makes the master user sign in with IAM where it
     * does. The auth proxy starts after it, so there is no time in which the user could sign in with a password.
     */
    static String postgresFirstStartSql(String masterUsername, String masterPassword, String dbName,
                                        boolean iamMasterLogin) {
        String sql = bootstrapsAsAdminRole(masterUsername)
                ? postgresMasterInitSql(masterUsername, masterPassword, dbName) : "";
        if (!iamMasterLogin) {
            return sql;
        }
        return (sql.isEmpty() ? postgresIamRoleInitSql() : sql) + postgresMasterLoginSql(masterUsername, true);
    }

    /**
     * What makes the master user a member of {@code rds_iam}, or takes away what makes it one, as a psql script.
     * PostgreSQL 16 and later tell a membership's options and its grantors apart: a grant of ADMIN OPTION alone
     * makes no member, so both others are named, and each grantor's grant is taken back. The master user owns the
     * database this runs in and can give it a search path of its own, so the script sets the one it uses.
     */
    static String postgresMasterLoginSql(String masterUsername, boolean iam) {
        String master = postgresLiteral(effectivePostgresMaster(masterUsername));
        String manyGrants = "current_setting('server_version_num')::int >= 160000";
        String statements = iam
                ? "SELECT format('GRANT rds_iam TO %I' || CASE WHEN " + manyGrants
                        + " THEN ' WITH INHERIT TRUE, SET TRUE' ELSE '' END, " + master + ")\n"
                : "SELECT format('REVOKE rds_iam FROM %I' || CASE WHEN " + manyGrants
                        + " THEN ' GRANTED BY %I' ELSE '' END, m.rolname, g.rolname)\n"
                        + "FROM pg_auth_members a JOIN pg_roles r ON r.oid = a.roleid AND r.rolname = 'rds_iam'\n"
                        + "JOIN pg_roles m ON m.oid = a.member AND m.rolname = " + master + "\n"
                        + "LEFT JOIN pg_roles g ON g.oid = a.grantor\n";
        return "SET search_path = pg_catalog;\n" + statements + "\\gexec\n";
    }

    /**
     * What a new PostgreSQL backend runs once, as {@link #POSTGRES_ADMIN_ROLE}, while its data directory is
     * initialized: the master user, created as RDS creates it, then {@link #postgresRdsRolesSql}, then the
     * requested database handed to the master. The image creates that database, so an image's own init scripts
     * (PostGIS installs its extension) still run in it. One requested under the name {@code rdsadmin} is the
     * master's too, so the master can open it although the role setup closes it to everyone else.
     */
    static String postgresMasterInitSql(String masterUsername, String masterPassword, String dbName) {
        String master = effectivePostgresMaster(masterUsername);
        String database = (dbName != null && !dbName.isBlank()) ? dbName : master;
        StringBuilder sql = new StringBuilder()
                .append("CREATE ROLE ").append(quotePostgresIdentifier(master)).append(" WITH LOGIN PASSWORD ")
                .append(postgresLiteral(masterPassword == null ? "" : masterPassword)).append(";\n")
                .append(postgresRdsRolesSql(master));
        if (!Set.of("postgres", "template0", "template1").contains(database)) {
            sql.append("ALTER DATABASE ").append(quotePostgresIdentifier(database))
                    .append(" OWNER TO ").append(quotePostgresIdentifier(master)).append(";\n");
        }
        return sql.toString();
    }

    /**
     * The roles and ownership RDS gives an instance, applied as {@link #POSTGRES_ADMIN_ROLE} when a backend is
     * initialized and again after a snapshot is restored into one; it may run any number of times. A psql
     * script, not one statement: it creates the {@code rdsadmin} database with {@code \gexec} when it is missing.
     *
     * <ul>
     *   <li>The master user is {@code LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE NOREPLICATION VALID UNTIL
     *       'infinity'} and a member of {@code rds_superuser} with ADMIN OPTION, so it can grant the role to other
     *       users (RDS User Guide, "Understanding the rds_superuser role"), which PostgreSQL 16 and later refuse to a
     *       {@code CREATEROLE} role without it. It owns the {@code postgres} and {@code template1} databases.</li>
     *   <li>{@code rds_superuser} holds, with ADMIN OPTION, the predefined roles an RDS instance grants it, where
     *       the server has them, and {@code rds_password} and {@code rds_replication}, which the master can
     *       therefore grant to other users. {@code rds_iam} is granted to it with ADMIN OPTION alone on
     *       PostgreSQL 16 and later, so the master can grant it without becoming a member, which would make the
     *       master an IAM-only role; before 16 {@code CREATEROLE} already lets it.</li>
     *   <li>The {@code rdsadmin} database is closed to everyone but its owner.</li>
     *   <li>No role but the bootstrap superuser reaches the server's files ({@link #postgresServerFileRolesSql}).</li>
     * </ul>
     */
    static String postgresRdsRolesSql(String masterUsername) {
        return postgresRdsRolesAloneSql(masterUsername) + postgresRdsDatabasesSql(masterUsername);
    }

    /** The roles of {@link #postgresRdsRolesSql}, which may run in a transaction. */
    private static String postgresRdsRolesAloneSql(String masterUsername) {
        return """
                DO $floci$
                DECLARE
                    predefined text;
                BEGIN
                    FOREACH predefined IN ARRAY ARRAY['rds_superuser', 'rds_password', 'rds_replication', 'rds_iam']
                    LOOP
                        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = predefined) THEN
                            EXECUTE pg_catalog.format('CREATE ROLE %I', predefined);
                        END IF;
                    END LOOP;
                    FOREACH predefined IN ARRAY ARRAY['pg_checkpoint', 'pg_create_subscription', 'pg_maintain',
                            'pg_monitor', 'pg_read_all_data', 'pg_signal_backend', 'pg_use_reserved_connections',
                            'pg_write_all_data', 'rds_password', 'rds_replication']
                    LOOP
                        IF EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = predefined) THEN
                            EXECUTE pg_catalog.format('GRANT %I TO rds_superuser WITH ADMIN OPTION', predefined);
                        END IF;
                    END LOOP;
                    IF pg_catalog.current_setting('server_version_num')::int >= 160000 THEN
                        EXECUTE 'GRANT rds_iam TO rds_superuser WITH ADMIN OPTION, INHERIT FALSE, SET FALSE';
                    END IF;
                END
                $floci$;
                """
                + postgresServerFileRolesSql()
                + "ALTER ROLE " + quotePostgresIdentifier(effectivePostgresMaster(masterUsername))
                + " WITH LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE NOREPLICATION NOBYPASSRLS VALID UNTIL"
                + " 'infinity';\n"
                + "GRANT rds_superuser TO " + quotePostgresIdentifier(effectivePostgresMaster(masterUsername))
                + " WITH ADMIN OPTION;\n";
    }

    /** The databases of {@link #postgresRdsRolesSql}. */
    private static String postgresRdsDatabasesSql(String masterUsername) {
        String master = quotePostgresIdentifier(effectivePostgresMaster(masterUsername));
        return "ALTER DATABASE postgres OWNER TO " + master + ";\n"
                + "ALTER DATABASE template1 OWNER TO " + master + ";\n"
                + "SELECT 'CREATE DATABASE " + POSTGRES_ADMIN_ROLE + "' WHERE NOT EXISTS "
                + "(SELECT 1 FROM pg_catalog.pg_database WHERE datname = '" + POSTGRES_ADMIN_ROLE + "')\n"
                + "\\gexec\n"
                + "REVOKE ALL ON DATABASE " + POSTGRES_ADMIN_ROLE + " FROM PUBLIC;\n";
    }

    /**
     * Keeps {@link #SERVER_FILE_ROLES} from every other role: on RDS nobody reaches the host. Before version 16
     * {@code CREATEROLE} may grant each role that is no superuser. PostgreSQL lets only a superuser grant a superuser,
     * so there these roles, which cannot sign in, become some. Memberships given earlier, or brought by a dump, are
     * revoked, which the server's log tells. {@link #postgresServerFileOwnersSql} belongs to it and needs
     * {@code rds_superuser}, which a master user may have dropped.
     */
    static String postgresServerFileRolesSql() {
        return """
                DO $floci$
                DECLARE
                    reserved name[] := ARRAY[@SERVER_FILE_ROLES@];
                    many_grants boolean := pg_catalog.current_setting('server_version_num')::int >= 160000;
                    held record;
                BEGIN
                    IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'rds_superuser') THEN
                        CREATE ROLE rds_superuser;
                    END IF;
                    IF NOT many_grants THEN
                        UPDATE pg_catalog.pg_authid SET rolsuper = true WHERE rolname = ANY (reserved) AND NOT rolsuper;
                    END IF;
                    FOR held IN SELECT pg_catalog.pg_get_userbyid(roleid) AS role,
                                pg_catalog.pg_get_userbyid(member) AS member,
                                pg_catalog.pg_get_userbyid(grantor) AS grantor
                            FROM pg_catalog.pg_auth_members
                            WHERE pg_catalog.pg_get_userbyid(roleid) = ANY (reserved)
                    LOOP
                        EXECUTE pg_catalog.format('REVOKE %I FROM %I' || CASE WHEN many_grants
                                THEN ' GRANTED BY %I CASCADE' ELSE '' END, held.role, held.member, held.grantor);
                        RAISE WARNING 'revoked % from %: only the superuser reaches the files of the server',
                                held.role, held.member;
                    END LOOP;
                END
                $floci$;
                """.replace("@SERVER_FILE_ROLES@", SERVER_FILE_ROLES);
    }

    /**
     * Gives what {@link #SERVER_FILE_ROLES} own in one database to {@code rds_superuser}, with a warning for each in
     * the server's log: a routine that runs as its owner, a view and a table's own expressions have the rights of their
     * owner, whoever made them. {@code REASSIGN OWNED} takes no role that PostgreSQL brings itself. Does nothing in a
     * backend whose master user is its superuser, which has no {@code rds_superuser}.
     */
    static String postgresServerFileOwnersSql() {
        return """
                BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;
                DO $floci$
                DECLARE
                    reserved oid[] := ARRAY(SELECT oid FROM pg_catalog.pg_roles WHERE rolname IN (@SERVER_FILE_ROLES@));
                    owned record;
                BEGIN
                    IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'rds_superuser') THEN
                        RETURN;
                    END IF;
                    FOR owned IN
                        SELECT 'ROUTINE' AS kind, oid::pg_catalog.regprocedure::text AS name, proowner AS owner
                            FROM pg_catalog.pg_proc WHERE proowner = ANY (reserved)
                        UNION ALL
                        SELECT CASE relkind WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW'
                                WHEN 'f' THEN 'FOREIGN TABLE' ELSE 'TABLE' END, oid::pg_catalog.regclass::text, relowner
                            FROM pg_catalog.pg_class
                            WHERE relkind IN ('r', 'p', 'v', 'm', 'f') AND relowner = ANY (reserved)
                    LOOP
                        EXECUTE pg_catalog.format('ALTER %s %s OWNER TO rds_superuser', owned.kind, owned.name);
                        RAISE WARNING '% % in database "%" belongs to rds_superuser now, not to %', owned.kind,
                                owned.name, pg_catalog.current_database(), pg_catalog.pg_get_userbyid(owned.owner);
                    END LOOP;
                END
                $floci$;
                COMMIT;
                """.replace("@SERVER_FILE_ROLES@", SERVER_FILE_ROLES);
    }

    /**
     * A PostgreSQL string literal that reads the same whatever {@code standard_conforming_strings} is, which a
     * parameter group or the master's own role settings can turn off. psql reads every statement here, and with
     * it off a plain literal would end at a password's {@code \'}, so psql would run what follows, a
     * {@code \!} shell command included.
     */
    static String postgresLiteral(String value) {
        return PostgresWire.quoteLiteral(value);
    }

    /**
     * Delivered as a {@code /docker-entrypoint-initdb.d} script, as {@link #installMasterGrantInitScript} is, so
     * it runs only against an empty data directory: a volume the backend has used before keeps the roles it
     * has, including one whose master user is still the bootstrap superuser.
     */
    private void installPostgresMasterInitScript(String containerId, String sql) {
        if (sql.isEmpty()) {
            return;
        }
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId,
                "/docker-entrypoint-initdb.d", "floci-rds-master.sql", sql.getBytes(StandardCharsets.UTF_8), 0644,
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, uploadBackoffMillis);
    }

    private void initializeSqlServerMaster(String containerName, String containerId,
                                           String masterUsername, String masterPassword) {
        String effectiveUser = (masterUsername == null || masterUsername.isBlank()) ? "sa" : masterUsername;
        if ("sa".equalsIgnoreCase(effectiveUser)) {
            return;
        }
        execUntilSuccess(containerName, containerId,
                sqlServerScript("sa", masterPassword, sqlServerMasterLoginSql(effectiveUser, masterPassword)),
                "SQL Server master login");
    }

    /**
     * A command run in a backend container, with the environment that carries what it must not show:
     * Docker records an exec's command line, but not its environment.
     */
    record ExecCommand(String[] cmd, List<String> env) {
    }

    /** sqlcmd logged in as {@code login}, its password in the environment, running {@code sql} from stdin. */
    static ExecCommand sqlServerScript(String login, String password, String sql) {
        return new ExecCommand(
                ExecInput.command(SQLCMD, "-S", "127.0.0.1", "-C", "-U", login, "-i", "/dev/stdin"),
                List.of("SQLCMDPASSWORD=" + password, ExecInput.environment(sql + "\nGO")));
    }

    /**
     * psql as {@code role} on the {@code postgres} database, running {@code sql} from stdin as one transaction,
     * as {@code psql -c} runs a string of statements, with the settings of {@code environment}, a variable of
     * {@link PostgresSuperuserSession}. {@code connection} goes before the rest of the options.
     */
    static ExecCommand postgresScript(String environment, String role, String sql, String... connection) {
        List<String> client = new ArrayList<>();
        client.add("psql");
        client.addAll(List.of(connection));
        client.addAll(List.of("-X", "-q", "-1", "-v", "ON_ERROR_STOP=1", "-U", role, "-d", "postgres", "-f", "-"));
        return new ExecCommand(ExecInput.command(client.toArray(String[]::new)),
                List.of(environment, ExecInput.environment(sql)));
    }

    /**
     * {@code cmd}, a PostgreSQL client or a script of them that signs in as the backend's superuser, with
     * {@link PostgresSuperuserSession#ENVIRONMENT_WITHOUT_TRIGGERS}.
     */
    private static ExecCommand postgresCommand(String... cmd) {
        return new ExecCommand(cmd, List.of(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS));
    }

    /** {@link #postgresScript} as the backend's superuser, with the settings of {@link #postgresCommand}. */
    private static ExecCommand postgresSuperuserScript(String superuser, String sql) {
        return postgresScript(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS, superuser, sql);
    }

    static String sqlServerMasterLoginSql(String masterUsername, String masterPassword) {
        if ("sa".equalsIgnoreCase(masterUsername)) {
            return "";
        }
        return "IF SUSER_ID(N'" + sqlServerLiteral(masterUsername) + "') IS NULL BEGIN "
                + "CREATE LOGIN " + sqlServerIdentifier(masterUsername)
                + " WITH PASSWORD = N'" + sqlServerLiteral(masterPassword) + "'; END;";
    }

    private static String sqlServerIdentifier(String value) {
        String escaped = value.replace("]", "]]");
        return "[" + escaped + "]";
    }

    private static String sqlServerLiteral(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    static String postgresIamRoleInitSql() {
        return """
                DO $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rds_iam') THEN
                        CREATE ROLE rds_iam;
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rds_replication') THEN
                        CREATE ROLE rds_replication;
                    END IF;
                END
                $$;
                """;
    }

    /**
     * Lets a member of {@code rds_replication}, directly or through another role, call the SQL replication slot
     * functions for logical slots, as on RDS, where stock PostgreSQL allows them only to a superuser or a role with
     * {@code REPLICATION}. Each built-in that runs PostgreSQL's own slot permission check is renamed with a
     * {@code floci_} prefix, and a SQL function takes its name, signature, argument names and defaults, as this
     * server's catalog has them. Where the current role is a superuser or has {@code REPLICATION}, it calls the
     * built-in with the caller's own privileges, so PostgreSQL decides as it would without it. Otherwise it calls a
     * {@code SECURITY DEFINER} function owned by the superuser that runs this, which lets a {@code session_user}
     * that is no superuser, is a member of {@code rds_replication} and may execute the function under its own name
     * use a logical slot, and otherwise raises the error the built-in would. Creating, copying, dropping or
     * advancing a physical slot is refused there. The function under the original name gets the built-in's
     * {@code EXECUTE} grants, and a renamed built-in called directly still runs PostgreSQL's own check against its
     * caller.
     *
     * <p>Both reach the built-in through a {@code floci_call_} PL/pgSQL function with the built-in's {@code EXECUTE}
     * grants and the caller's privileges, which calls it in a block with an exception handler that raises the error
     * again. The one that creates a logical slot needs it: while PostgreSQL looks for the new slot's start point, it
     * applies the invalidations of a catalog change that commits meanwhile in an internal subtransaction, and before
     * version 19 it then leaves the resource owner of the surrounding transaction current. A SQL function's query that
     * began under another owner fails as it ends, with "snapshot reference is not owned by resource owner
     * TopTransaction". The block is a subtransaction itself, so the query in it begins and ends under the block's
     * owner, and PL/pgSQL puts the one from before the block back. The functions that read or advance a slot restore
     * the owner themselves.
     *
     * <p>Run as a superuser in one database; it does nothing where the built-ins are already wrapped this way,
     * moves wrappers made before the {@code floci_call_} functions onto them, keeping their grants, and two runs
     * in one database at once are serialized by a transaction-level advisory lock, waited for at most five seconds.
     */
    public static String postgresSlotFunctionsSql() {
        return """
                BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;
                SET LOCAL search_path = pg_catalog, pg_temp;
                SET LOCAL lock_timeout = '5s';
                DO $floci$
                DECLARE
                    builtin record;
                    arguments text;
                    inputs text;
                    outputs text;
                    targets text;
                    call text;
                    physical text;
                    strictness text;
                    secured text;
                    grantee oid;
                    grantable boolean;
                BEGIN
                    PERFORM pg_advisory_xact_lock(7380442993616419);
                    IF EXISTS (SELECT FROM pg_proc WHERE proname = 'floci_call_pg_create_logical_replication_slot'
                            AND pronamespace = 'pg_catalog'::regnamespace)
                            OR NOT EXISTS (SELECT FROM pg_proc WHERE proname IN ('pg_create_logical_replication_slot',
                                'floci_pg_create_logical_replication_slot')
                            AND pronamespace = 'pg_catalog'::regnamespace AND prolang = 12) THEN
                        RETURN;
                    END IF;
                    CREATE OR REPLACE FUNCTION floci_slot_native() RETURNS boolean
                    LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $native$
                        SELECT EXISTS (SELECT FROM pg_roles WHERE rolname = current_user AND (rolsuper OR rolreplication))
                    $native$;
                    CREATE OR REPLACE FUNCTION floci_check_slot_permissions(physical boolean, wrapper text)
                    RETURNS void LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $check$
                    BEGIN
                        IF NOT physical AND EXISTS (SELECT FROM pg_roles WHERE rolname = session_user AND NOT rolsuper)
                                AND pg_has_role(session_user, 'rds_replication', 'MEMBER')
                                AND has_function_privilege(session_user, wrapper, 'EXECUTE') THEN
                            RETURN;
                        END IF;
                        IF current_setting('server_version_num')::int >= 160000 THEN
                            RAISE EXCEPTION 'permission denied to use replication slots'
                                USING ERRCODE = 'insufficient_privilege',
                                DETAIL = 'Only roles with the REPLICATION attribute may use replication slots.';
                        END IF;
                        RAISE EXCEPTION 'must be superuser or replication role to use replication slots'
                            USING ERRCODE = 'insufficient_privilege';
                    END
                    $check$;
                    FOR builtin IN
                        SELECT s.*, format('pg_catalog.%I(%s)', s.base, oidvectortypes(s.proargtypes)) AS wrapper,
                               format('pg_catalog.%I(%s)', 'floci_call_' || s.base,
                                   oidvectortypes(s.proargtypes)) AS caller
                        FROM (SELECT p.proname, CASE WHEN p.proname LIKE 'floci\\_%' THEN substr(p.proname, 7)
                                   ELSE p.proname END AS base,
                               p.pronargs, p.provariadic, p.proisstrict, p.proretset, p.proargtypes,
                               p.proallargtypes, p.proargmodes,
                               pg_get_function_arguments(p.oid) AS signature,
                               pg_get_function_identity_arguments(p.oid) AS identity,
                               pg_get_function_result(p.oid) AS result,
                               coalesce(p.proacl, acldefault('f', p.proowner)) AS acl
                            FROM pg_proc p
                            WHERE p.pronamespace = 'pg_catalog'::regnamespace AND p.prolang = 12) s
                        WHERE s.base = ANY (ARRAY['pg_create_physical_replication_slot',
                              'pg_create_logical_replication_slot', 'pg_drop_replication_slot',
                              'pg_replication_slot_advance', 'pg_copy_physical_replication_slot',
                              'pg_copy_logical_replication_slot', 'pg_logical_slot_get_changes',
                              'pg_logical_slot_peek_changes', 'pg_logical_slot_get_binary_changes',
                              'pg_logical_slot_peek_binary_changes', 'pg_sync_replication_slots']::name[])
                    LOOP
                        SELECT string_agg(CASE WHEN builtin.provariadic <> 0 AND n = builtin.pronargs
                                   THEN 'VARIADIC $' ELSE '$' END || n, ', ' ORDER BY n)
                            INTO arguments FROM generate_series(1, builtin.pronargs) n;
                        SELECT string_agg(CASE WHEN builtin.provariadic <> 0 AND a.n = builtin.pronargs
                                   THEN 'VARIADIC ' ELSE '' END || format_type(a.t, NULL), ', ' ORDER BY a.n)
                            INTO inputs FROM unnest(builtin.proargtypes::oid[]) WITH ORDINALITY a(t, n);
                        SELECT string_agg(format('OUT %I %s', 'floci_' || a.n, format_type(a.t, NULL)), ', '
                                   ORDER BY a.n),
                               string_agg(format('%I', 'floci_' || a.n), ', ' ORDER BY a.n)
                            INTO outputs, targets
                            FROM unnest(builtin.proallargtypes, builtin.proargmodes) WITH ORDINALITY a(t, m, n)
                            WHERE a.m IN ('o', 't');
                        call := format('%I(%s)', 'floci_' || builtin.base, arguments);
                        physical := CASE
                            WHEN builtin.base IN ('pg_create_physical_replication_slot',
                                    'pg_copy_physical_replication_slot') THEN 'true'
                            WHEN builtin.base IN ('pg_drop_replication_slot', 'pg_replication_slot_advance')
                                THEN 'EXISTS (SELECT FROM pg_replication_slots WHERE slot_name = $1'
                                    || ' AND slot_type = ''physical'')'
                            ELSE 'false' END;
                        strictness := CASE WHEN builtin.proisstrict THEN 'STRICT' ELSE 'CALLED ON NULL INPUT' END;
                        IF builtin.proname = builtin.base THEN
                            EXECUTE format('ALTER FUNCTION %I(%s) RENAME TO %I',
                                builtin.base, builtin.identity, 'floci_' || builtin.base);
                        END IF;
                        -- The block's exception handler is what makes PL/pgSQL restore the resource owner.
                        EXECUTE format('CREATE FUNCTION pg_catalog.%I(%s) RETURNS %s LANGUAGE plpgsql %s'
                                || ' SET search_path = pg_catalog, pg_temp AS %L',
                            'floci_call_' || builtin.base, concat_ws(', ', inputs, outputs),
                            CASE WHEN outputs IS NULL THEN builtin.result
                                WHEN builtin.proretset THEN 'SETOF record' ELSE 'record' END,
                            strictness,
                            format('BEGIN %s EXCEPTION WHEN OTHERS THEN RAISE; END', CASE
                                WHEN builtin.proretset THEN format('RETURN QUERY SELECT * FROM %s;', call)
                                WHEN outputs IS NOT NULL THEN format('SELECT * INTO %s FROM %s;', targets, call)
                                WHEN builtin.result = 'void' THEN format('PERFORM %s;', call)
                                ELSE format('RETURN %s;', call) END));
                        -- PL/pgSQL rejects an input and an output parameter of the same name, as slot_name is.
                        EXECUTE format('CREATE OR REPLACE FUNCTION pg_catalog.%I(%s) RETURNS %s LANGUAGE sql %s'
                                || ' SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS %L',
                            'floci_member_' || builtin.base, builtin.signature, builtin.result, strictness,
                            format('SELECT floci_check_slot_permissions(%s, %L); SELECT * FROM %I(%s)',
                                physical, builtin.wrapper, 'floci_call_' || builtin.base, arguments));
                        EXECUTE format('CREATE OR REPLACE FUNCTION pg_catalog.%I(%s) RETURNS %s LANGUAGE sql %s'
                                || ' SET search_path = pg_catalog, pg_temp AS %L',
                            builtin.base, builtin.signature, builtin.result, strictness,
                            format('SELECT * FROM %I(%s) WHERE floci_slot_native()'
                                    || ' UNION ALL SELECT * FROM %I(%s) WHERE NOT floci_slot_native()',
                                'floci_call_' || builtin.base, arguments,
                                'floci_member_' || builtin.base, arguments));
                        -- A wrapper made before keeps the grants it has; a new function takes the built-in's,
                        -- whatever ALTER DEFAULT PRIVILEGES gives new functions in this database.
                        FOREACH secured IN ARRAY CASE WHEN builtin.proname = builtin.base
                                THEN ARRAY[builtin.wrapper, builtin.caller] ELSE ARRAY[builtin.caller] END LOOP
                            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', secured);
                            FOR grantee, grantable IN
                                SELECT a.grantee, a.is_grantable FROM aclexplode(builtin.acl) a
                                WHERE a.privilege_type = 'EXECUTE'
                            LOOP
                                EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %s%s', secured,
                                    CASE WHEN grantee = 0 THEN 'PUBLIC' ELSE grantee::regrole::text END,
                                    CASE WHEN grantable THEN ' WITH GRANT OPTION' ELSE '' END);
                            END LOOP;
                        END LOOP;
                    END LOOP;
                END
                $floci$;
                COMMIT;
                """;
    }

    /**
     * Lets a member of {@code rds_superuser} create or update an extension PostgreSQL marks trusted in a database
     * it has no {@code CREATE} privilege on, one another role owns for one, as on RDS, where {@code rds_superuser}
     * installs the extensions an instance supports and only other users need {@code CREATE} on the current
     * database for a trusted one (RDS User Guide, "PostgreSQL trusted extensions"). Stock PostgreSQL asks every
     * role that is not a superuser for that privilege.
     *
     * <p>An event trigger at the start of {@code CREATE EXTENSION} or {@code ALTER EXTENSION} grants {@code CREATE}
     * on the current database to the role running the command, the one {@code SET ROLE} names or else the
     * {@code session_user}, which is the role PostgreSQL checks the privilege of and makes the extension's owner,
     * when it is a member of {@code rds_superuser} that inherits its privileges and does not hold the privilege
     * already. One at the end of that command revokes it from the same role, so the role holds it for that one
     * command. A failed command takes the grant back with its transaction. Grants in one database wait for each
     * other through a transaction-level advisory lock, at most 30 seconds, since PostgreSQL refuses a second
     * concurrent update of the database's row with "tuple concurrently updated"; a session that holds the lock
     * longer fails the command rather than stalling it. A transaction-local setting counts the commands an
     * extension script runs inside the one that granted, such as the {@code ALTER EXTENSION ... DROP} in an update
     * script of {@code cube}, so the grant outlives them. Setting it by hand changes nothing but whether the
     * running role's own privilege is granted.
     *
     * <p>A third event trigger, {@code floci_extension_guard}, at the end of those commands refuses an extension of
     * {@link #UNTRUSTED_EXTENSIONS} with {@code 42501}, and rolls the command back, unless the current role is a
     * superuser or a member of {@code rds_superuser} that inherits its privileges. It runs with the privileges of the
     * caller, not as its owner, so {@code current_user}, which PostgreSQL has restored to the role that ran the
     * command by then, is the role judged: one in {@code SET ROLE} or inside a {@code SECURITY DEFINER} function is
     * judged as that role. What it reads, {@code pg_event_trigger_ddl_commands}, {@code pg_extension} and
     * {@code pg_roles}, any role may read.
     *
     * <p>PostgreSQL runs an extension's script as the bootstrap superuser, and an event trigger's function with the
     * rights of whoever changes the schema. So the event triggers whose function belongs to a role that is no superuser
     * are enabled for replicas alone, which means for nobody, from the start of such a command to its end. No other
     * session sees that, since it is never committed, and those of one database wait for each other as for the grant.
     * A setting such as {@code session_replication_role} would not do: a trigger that runs after the grant could take
     * it back with {@code RESET ALL}. Such a trigger may also run a command of this kind itself, as the script may, and
     * the end of that one is not the end of the first. So the commands that have begun are counted, in the comment on
     * {@code floci_extension_privilege_grant}: only a superuser can write it, a failure takes it back, and PostgreSQL
     * fires no event trigger for it. A session of the superuser itself is left alone.
     *
     * <p>The functions and triggers are made members of {@code plpgsql}, which initdb installs, so {@code pg_dump}
     * leaves them out and a dump restores where they already are, or on RDS. Run as a superuser in one database;
     * it replaces the functions and adds the triggers where they are missing, and two runs in one database at once
     * are serialized by a transaction-level advisory lock, waited for at most five seconds.
     */
    static String postgresExtensionPrivilegeSql() {
        String sql = """
                BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;
                SET LOCAL search_path = pg_catalog, pg_temp;
                SET LOCAL lock_timeout = '5s';
                SELECT pg_advisory_xact_lock(7380442993616420);
                CREATE OR REPLACE FUNCTION floci_extension_privilege_grant() RETURNS event_trigger
                LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp SET lock_timeout = '30s'
                AS $grant$
                DECLARE
                    depth text := current_setting('floci.extension_privilege', true);
                    actor name := COALESCE(NULLIF(current_setting('role'), 'none'), session_user);
                    running integer := @RUNNING_COMMANDS@;
                    former name;
                BEGIN
                    IF running IS NOT NULL OR (EXISTS (@USER_EVENT_TRIGGERS@ AND t.evtenabled = 'O')
                            AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = session_user AND rolsuper)) THEN
                        PERFORM pg_advisory_xact_lock(7380442993616421);
                        FOR former IN @USER_EVENT_TRIGGERS@ AND t.evtenabled = 'O' LOOP
                            EXECUTE format('ALTER EVENT TRIGGER %I ENABLE REPLICA', former);
                        END LOOP;
                        EXECUTE format('COMMENT ON EVENT TRIGGER floci_extension_privilege_grant IS %L',
                            COALESCE(running, 0) + 1);
                    END IF;
                    IF depth ~ '^[1-9][0-9]{0,8}$' THEN
                        PERFORM set_config('floci.extension_privilege', (depth::integer + 1)::text, true);
                    ELSIF NOT has_database_privilege(actor, current_database(), 'CREATE')
                            AND EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_superuser'
                                AND pg_has_role(actor, oid, 'USAGE')) THEN
                        PERFORM pg_advisory_xact_lock(7380442993616421);
                        IF NOT has_database_privilege(actor, current_database(), 'CREATE') THEN
                            EXECUTE format('GRANT CREATE ON DATABASE %I TO %I', current_database(), actor);
                            PERFORM set_config('floci.extension_privilege', '1', true);
                        END IF;
                    END IF;
                END
                $grant$;
                CREATE OR REPLACE FUNCTION floci_extension_privilege_revoke() RETURNS event_trigger
                LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $revoke$
                DECLARE
                    depth text := current_setting('floci.extension_privilege', true);
                    actor name := COALESCE(NULLIF(current_setting('role'), 'none'), session_user);
                    running integer := @RUNNING_COMMANDS@;
                    former name;
                BEGIN
                    -- The trusted install script creates cron as the bootstrap user. Let RDS administrators
                    -- delegate usage only on the schema that PostgreSQL records as part of this installation.
                    IF TG_TAG = 'CREATE EXTENSION' AND EXISTS (
                            SELECT FROM pg_event_trigger_ddl_commands() c JOIN pg_extension e
                                ON c.classid = 'pg_extension'::regclass AND c.objid = e.oid
                            JOIN pg_depend d ON d.refclassid = c.classid AND d.refobjid = e.oid AND d.deptype = 'e'
                            JOIN pg_namespace n ON d.classid = 'pg_namespace'::regclass AND d.objid = n.oid
                            WHERE e.extname = 'pg_cron' AND n.nspname = 'cron')
                            AND EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_superuser') THEN
                        GRANT USAGE ON SCHEMA cron TO rds_superuser WITH GRANT OPTION;
                    END IF;
                    IF depth = '1' THEN
                        PERFORM set_config('floci.extension_privilege', '', true);
                        EXECUTE format('REVOKE CREATE ON DATABASE %I FROM %I', current_database(), actor);
                    ELSIF depth ~ '^[1-9][0-9]{0,8}$' THEN
                        PERFORM set_config('floci.extension_privilege', (depth::integer - 1)::text, true);
                    END IF;
                    IF running > 1 THEN
                        EXECUTE format('COMMENT ON EVENT TRIGGER floci_extension_privilege_grant IS %L', running - 1);
                    ELSIF running = 1 THEN
                        COMMENT ON EVENT TRIGGER floci_extension_privilege_grant IS NULL;
                        FOR former IN @USER_EVENT_TRIGGERS@ AND t.evtenabled = 'R' LOOP
                            EXECUTE format('ALTER EVENT TRIGGER %I ENABLE', former);
                        END LOOP;
                    END IF;
                END
                $revoke$;
                CREATE OR REPLACE FUNCTION floci_extension_guard() RETURNS event_trigger
                LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $guard$
                DECLARE
                    refused name;
                BEGIN
                    SELECT e.extname INTO refused FROM pg_event_trigger_ddl_commands() c JOIN pg_extension e
                                ON c.classid = 'pg_extension'::regclass AND e.oid = c.objid
                            WHERE e.extname = ANY ('{@UNTRUSTED_EXTENSIONS@}'::name[])
                            ORDER BY e.extname LIMIT 1;
                    IF refused IS NOT NULL
                            AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = current_user AND rolsuper)
                            AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_superuser'
                                AND pg_has_role(current_user, oid, 'USAGE')) THEN
                        RAISE EXCEPTION '%', format('permission denied to create extension "%s"', refused)
                            USING ERRCODE = '42501', HINT = 'Must be superuser to create this extension.';
                    END IF;
                END
                $guard$;
                DO $floci$
                BEGIN
                    IF NOT EXISTS (SELECT FROM pg_event_trigger WHERE evtname = 'floci_extension_privilege_grant') THEN
                        CREATE EVENT TRIGGER floci_extension_privilege_grant ON ddl_command_start
                            WHEN TAG IN ('CREATE EXTENSION', 'ALTER EXTENSION')
                            EXECUTE PROCEDURE floci_extension_privilege_grant();
                        ALTER EXTENSION plpgsql ADD EVENT TRIGGER floci_extension_privilege_grant;
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_event_trigger WHERE evtname = 'floci_extension_privilege_revoke') THEN
                        CREATE EVENT TRIGGER floci_extension_privilege_revoke ON ddl_command_end
                            WHEN TAG IN ('CREATE EXTENSION', 'ALTER EXTENSION')
                            EXECUTE PROCEDURE floci_extension_privilege_revoke();
                        ALTER EXTENSION plpgsql ADD EVENT TRIGGER floci_extension_privilege_revoke;
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_event_trigger WHERE evtname = 'floci_extension_guard') THEN
                        CREATE EVENT TRIGGER floci_extension_guard ON ddl_command_end
                            WHEN TAG IN ('CREATE EXTENSION', 'ALTER EXTENSION')
                            EXECUTE PROCEDURE floci_extension_guard();
                        ALTER EXTENSION plpgsql ADD EVENT TRIGGER floci_extension_guard;
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_depend WHERE classid = 'pg_proc'::regclass
                            AND objid = 'floci_extension_guard()'::regprocedure AND deptype = 'e') THEN
                        ALTER EXTENSION plpgsql ADD FUNCTION floci_extension_guard();
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_depend WHERE classid = 'pg_proc'::regclass
                            AND objid = 'floci_extension_privilege_grant()'::regprocedure AND deptype = 'e') THEN
                        ALTER EXTENSION plpgsql ADD FUNCTION floci_extension_privilege_grant();
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_depend WHERE classid = 'pg_proc'::regclass
                            AND objid = 'floci_extension_privilege_revoke()'::regprocedure AND deptype = 'e') THEN
                        ALTER EXTENSION plpgsql ADD FUNCTION floci_extension_privilege_revoke();
                    END IF;
                END
                $floci$;
                COMMIT;
                """;
        return sql.replace("@UNTRUSTED_EXTENSIONS@", String.join(",", UNTRUSTED_EXTENSIONS))
                .replace("@USER_EVENT_TRIGGERS@", "SELECT t.evtname FROM pg_event_trigger t"
                        + " JOIN pg_proc p ON p.oid = t.evtfoid JOIN pg_roles r ON r.oid = p.proowner"
                        + " WHERE NOT r.rolsuper")
                .replace("@RUNNING_COMMANDS@", "(SELECT obj_description(oid, 'pg_event_trigger') FROM pg_event_trigger"
                        + " WHERE evtname = 'floci_extension_privilege_grant')");
    }

    /**
     * What Floci installs in every database of a PostgreSQL backend: the replication slot functions of
     * {@link #postgresSlotFunctionsSql} and the extension privilege of {@link #postgresExtensionPrivilegeSql}, once
     * {@link #postgresEventTriggerOwnerSql} and {@link #postgresServerFileOwnersSql} have run there.
     */
    public static String postgresDatabaseFunctionsSql() {
        return postgresEventTriggerOwnerSql() + postgresServerFileOwnersSql() + postgresSlotFunctionsSql()
                + postgresExtensionPrivilegeSql();
    }

    /**
     * Gives each event trigger of a role that is no superuser to the superuser that runs this. PostgreSQL lets only a
     * superuser own one, because its function runs with the rights of whoever changes the schema. But a master
     * user that was the bootstrap superuser of an earlier backend keeps its own when a restore takes that right. One that
     * is enabled for every session would fire in Floci's own too, so it fires in those of users alone from then on, and
     * one enabled for the sessions of a replica, which are Floci's alone, is disabled. One with the name of a trigger
     * of {@link #postgresExtensionPrivilegeSql} gives it up, since that one is made only where its name is free.
     */
    static String postgresEventTriggerOwnerSql() {
        return """
                BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;
                DO $floci$
                DECLARE
                    found record;
                    setting text;
                    told text;
                BEGIN
                    FOR found IN SELECT t.oid, t.evtname, t.evtenabled, r.rolname
                            FROM pg_catalog.pg_event_trigger t
                            JOIN pg_catalog.pg_roles r ON r.oid = t.evtowner WHERE NOT r.rolsuper
                    LOOP
                        EXECUTE pg_catalog.format('ALTER EVENT TRIGGER %I OWNER TO %I', found.evtname, current_user);
                        setting := CASE found.evtenabled WHEN 'A' THEN 'ENABLE' WHEN 'R' THEN 'DISABLE' END;
                        told := '';
                        IF setting IS NOT NULL THEN
                            EXECUTE pg_catalog.format('ALTER EVENT TRIGGER %I ' || setting, found.evtname);
                            told := CASE setting WHEN 'ENABLE' THEN '; it was enabled ALWAYS and is enabled for the'
                                    || ' sessions of users' ELSE '; it was enabled for REPLICA and is disabled' END;
                        END IF;
                        IF found.evtname IN ('floci_extension_guard', 'floci_extension_privilege_grant',
                                'floci_extension_privilege_revoke') THEN
                            EXECUTE pg_catalog.format('ALTER EVENT TRIGGER %I RENAME TO %I', found.evtname,
                                    found.evtname || '_' || found.oid);
                            told := told || '; it is called "' || found.evtname || '_' || found.oid || '" now';
                        END IF;
                        RAISE WARNING 'event trigger "%" in database "%" belongs to % now, "%" is no superuser%',
                                found.evtname, pg_catalog.current_database(), current_user, found.rolname, told;
                    END LOOP;
                END
                $floci$;
                COMMIT;
                """;
    }

    /**
     * A shell script that runs {@link #postgresDatabaseFunctionsSql} as the superuser named by its first argument
     * in every database but {@code template0}, {@code template1} included, so a database created from it has the
     * functions too. One whose owner closed it to connections is open for as long as that takes. One that a dropping
     * left invalid is left out, since nobody can connect to it. The names are read NUL-delimited, so any name
     * PostgreSQL accepts is kept as it is.
     */
    static String postgresDatabaseFunctionsScript() {
        return """
                set -e
                DATABASE_FUNCTIONS_SQL=$(cat <<'SQL'
                """ + postgresDatabaseFunctionsSql() + """
                SQL
                )
                export DATABASE_FUNCTIONS_SQL
                psql -h 127.0.0.1 -X -A -t -0 -z -v ON_ERROR_STOP=1 -U "$1" -d postgres -o /tmp/function-databases \
                  -c "SELECT datname, datallowconn FROM pg_catalog.pg_database
                      WHERE datname <> 'template0' AND datconnlimit <> -2"
                xargs -0 -n 2 sh -c '
                  user="$0"
                  export PGDATABASE="$1"
                  client() { psql -h 127.0.0.1 -X -q -v ON_ERROR_STOP=1 -U "$user" "$@"; }
                  accept() {
                    echo "ALTER DATABASE :\\"name\\" ALLOW_CONNECTIONS $1" | client -d postgres -v name="$PGDATABASE"
                  }
                  [ "$2" = t ] || accept true || exit 1
                  client -c "$DATABASE_FUNCTIONS_SQL"
                  result=$?
                  [ "$2" = t ] || accept false || exit 1
                  exit $result' "$1" < /tmp/function-databases
                """;
    }

    /**
     * A shell script that marks the control files of the extensions in {@link #UNTRUSTED_EXTENSIONS} trusted, as
     * the superuser named by its first argument, so the owner of a database may create them: PostgreSQL then runs
     * their script as the bootstrap superuser without making the role one. {@code floci_extension_guard} of
     * {@link #postgresExtensionPrivilegeSql} keeps them to members of rds_superuser, so run it only after that
     * SQL is in every database. Files are found through {@code pg_config --sharedir}; an extension the image
     * does not ship is skipped, and a server before PostgreSQL 13, which has no trusted extensions, is left
     * alone. Safe to run again: a file already as wanted is not written.
     */
    static String postgresUntrustedExtensionControlsScript() {
        String names = String.join(" ", UNTRUSTED_EXTENSIONS);
        return """
                set -e
                version=$(psql -h 127.0.0.1 -X -A -t -v ON_ERROR_STOP=1 -U "$1" -d postgres \
                  -c "SHOW server_version_num")
                [ "$version" -ge 130000 ] || exit 0
                directory="$(pg_config --sharedir)/extension"
                for name in %s; do
                  for file in "$directory/$name.control" "$directory/$name"--*.control; do
                    [ -f "$file" ] || continue
                    primary=0
                    [ "$file" = "$directory/$name.control" ] && primary=1
                    temporary=$(mktemp "$file.XXXXXX")
                    cp -p "$file" "$temporary"
                    if ! awk -v primary="$primary" '
                      /^[ \t]*trusted[ \t]*=/ { if (!written) { print "trusted = true"; written = 1 } next }
                      { print }
                      END { if (primary == 1 && !written) { print "trusted = true" } }
                    ' "$file" > "$temporary"; then
                      rm -f "$temporary"
                      exit 1
                    fi
                    if cmp -s "$file" "$temporary"; then
                      rm -f "$temporary"
                    else
                      mv -f "$temporary" "$file"
                    fi
                  done
                done
                """.formatted(names);
    }

    static final class PostgresStartupSignal implements Consumer<String> {
        final Semaphore signal = new Semaphore(0);
        private boolean tcpListener;
        private boolean signalled;

        @Override
        public synchronized void accept(String line) {
            if (line.contains("listening on IPv4 address") || line.contains("listening on IPv6 address")) {
                tcpListener = true;
            }
            if (tcpListener && !signalled && line.contains("database system is ready to accept connections")) {
                signalled = true;
                signal.release();
            }
        }

    }

    /**
     * Connects over TCP loopback on purpose. The official image runs first-boot init against a
     * temporary server that listens only on the Unix socket, so a socket connection can succeed
     * before the final server is up. Loopback is trusted by the generated pg_hba.conf.
     *
     * <p>Runs on every start, so a data volume an earlier Floci initialized also gets the functions of
     * {@link #postgresDatabaseFunctionsSql} in each of its databases.
     */
    private RdsContainerHandle.PostgresSuperuser initializePostgres(String containerName, String containerId,
                                                                    String masterUsername) {
        String master = effectivePostgresMaster(masterUsername);
        ExecCommand lookup = new ExecCommand(new String[]{
                "psql",
                "-h", "127.0.0.1",
                "-X", "-q", "-A", "-t",
                "-v", "ON_ERROR_STOP=1",
                "-U", master,
                "-d", "postgres",
                "-c", POSTGRES_SUPERUSER_SQL,
                "-c", "SHOW server_version_num"}, List.of(PostgresSuperuserSession.ENVIRONMENT));
        PostgresStartupSignal startup = new PostgresStartupSignal();
        String superuser = master;
        String environment = PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS;
        boolean scram = true;
        // This path receives a newly created container, so replay cannot include a prior start.
        try (Closeable observation = logStreamer.observe(containerId, startup)) {
            List<String> found = execUntilSuccess(containerName, containerId, lookup, "PostgreSQL superuser lookup",
                    startup.signal).strip().lines().toList();
            if (!found.isEmpty()) {
                superuser = found.getFirst();
            }
            if (found.size() > 1) {
                int version = Integer.parseInt(found.get(1));
                scram = version >= 100000;
                // From PostgreSQL 17 on an event trigger can fire at a sign-in, and one enabled for every session
                // fires at these too, until the script of the database functions has run. Earlier versions don't know
                // the setting.
                if (version >= 170000) {
                    environment += " -c event_triggers=off";
                }
            }
        } catch (IOException e) {
            LOG.warnv(e, "Could not close PostgreSQL startup observation for {0}", containerName);
        }
        // A backend Floci initialized as rdsadmin gets a password for this start only, which the proxy alone
        // knows; one whose master user is the bootstrap superuser keeps logging in with the master's password.
        String password = superuser.equals(master) ? null : randomPostgresPassword();
        String verifier = password == null || !scram ? password : postgresVerifier(password);
        String sql = postgresIamRoleInitSql() + (password == null ? ""
                : postgresServerFileRolesSql() + postgresPasswordRotationSql(superuser, verifier) + "\n");
        ExecCommand command = postgresScript(environment, superuser, sql, "-h", "127.0.0.1");
        PostgresIamReadiness.await(lifecycleManager.getDockerClient(), containerName, containerId, command.cmd(),
                command.env());
        LOG.infov("Initialized PostgreSQL IAM role in RDS container {0}", containerName);
        execUntilSuccess(containerName, containerId,
                new ExecCommand(new String[]{"sh", "-c", postgresDatabaseFunctionsScript(), "sh", superuser},
                        List.of(environment)),
                "PostgreSQL database functions");
        prepareUntrustedExtensionControls(containerName, containerId, superuser);
        return new RdsContainerHandle.PostgresSuperuser(superuser, password, verifier);
    }

    /**
     * Runs {@link #postgresUntrustedExtensionControlsScript} once, the server being up by now. An image that runs as
     * a non-root user or lacks {@code pg_config} fails the same way on every attempt, so a failure is logged and
     * the controls stay untrusted: the master then gets PostgreSQL's own refusal for the extensions, and the
     * instance still starts.
     */
    void prepareUntrustedExtensionControls(String containerName, String containerId, String superuser) {
        ExecCommand command = postgresCommand("sh", "-c", postgresUntrustedExtensionControlsScript(), "sh", superuser);
        String output;
        try {
            ContainerExec.Result result = execInContainer(containerId, command.cmd(), command.env(), 60);
            if (result.exitCode() == 0) {
                LOG.infov("Initialized PostgreSQL untrusted extension controls in RDS container {0}",
                        containerName);
                return;
            }
            output = result.stdout() + (result.stderr().isEmpty() ? "" : "\n" + result.stderr());
        } catch (RuntimeException e) {
            output = e.getMessage();
        }
        LOG.warnv("Could not mark the untrusted PostgreSQL extensions trusted in RDS container {0}, so the master"
                + " user cannot create them: {1}", containerName, output);
    }

    /** What PostgreSQL 10 and later store for {@code password} as it is, whatever {@code password_encryption} says. */
    private static String postgresVerifier(String password) {
        try {
            return BackendAuthenticator.scramVerifier(password);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SCRAM-SHA-256 is not available", e);
        }
    }

    private static String randomPostgresPassword() {
        return randomHex(24);
    }

    private static String randomHex(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * The superuser Floci runs its own SQL in a PostgreSQL backend as: {@link #POSTGRES_ADMIN_ROLE} for a backend
     * initialized as it, the master user for one whose master is the bootstrap superuser, as found when the
     * container started, and the master user for a container this manager did not start.
     */
    String postgresSuperuser(String containerId, String masterUsername) {
        RdsContainerHandle handle = activeHandleOfContainer(containerId);
        RdsContainerHandle.PostgresSuperuser superuser = handle == null ? null : handle.getPostgresSuperuser();
        return superuser != null ? superuser.user() : effectivePostgresMaster(masterUsername);
    }

    /**
     * The login the auth proxy hands an IAM session over through: the {@link #POSTGRES_ADMIN_ROLE} superuser
     * with this start's password, or null when the runtime has none, so the master user's login serves.
     */
    public RdsContainerHandle.PostgresSuperuser postgresHandoverLogin(String runtimeId) {
        RdsContainerHandle handle = runtimeId == null ? null : activeContainers.get(runtimeId);
        RdsContainerHandle.PostgresSuperuser superuser = handle == null ? null : handle.getPostgresSuperuser();
        return superuser == null || superuser.password() == null ? null : superuser;
    }

    private RdsContainerHandle activeHandleOfContainer(String containerId) {
        if (containerId == null) {
            return null;
        }
        for (RdsContainerHandle handle : activeContainers.values()) {
            if (containerId.equals(handle.getContainerId())) {
                return handle;
            }
        }
        return null;
    }

    /**
     * Propagates a ModifyDBInstance/ModifyDBCluster master-password rotation into the running DB
     * container, so the backend's stored credential matches what clients (and the auth proxy) use
     * from now on. For MySQL/MariaDB this runs as the master user itself with the old password —
     * changing your own password needs no extra privileges, and the container's root password is
     * the creation-time one, not reliably known after earlier rotations. SQL Server uses the
     * effective master login and its old password, so repeated rotations do not depend on the
     * unrelated {@code sa} credential. PostgreSQL's official image trusts local socket
     * connections, so psql needs no password at all. The passwords travel in the exec's
     * environment, not its command line: see {@link ExecCommand}.
     *
     * <p>A try that was cut off may have changed the password, and the old one then no longer signs in, so every
     * other try signs in with the new one.
     *
     * @throws UnconfirmedPasswordException where such a try was followed by none that succeeded
     */
    public void rotateMasterPassword(String containerName, String containerId, DatabaseEngine engine,
                                     String masterUsername, String oldPassword, String newPassword) {
        ExecCommand change = passwordRotationCommand(engine, masterUsername, oldPassword, newPassword);
        ExecCommand repeated = passwordRotationCommand(engine, masterUsername, newPassword, newPassword);
        AtomicBoolean cutOff = new AtomicBoolean();
        try (Lease _ = holdContainer(containerId)) {
            execUntilSuccess(containerName, containerId, attempt -> attempt % 2 == 1 ? change : repeated,
                    "master-password rotation", new Semaphore(0), () -> cutOff.set(true));
        } catch (IllegalStateException failure) {
            throw cutOff.get() ? new UnconfirmedPasswordException(failure) : failure;
        }
    }

    /** It isn't known whether a database has its old or its new master password. */
    public static final class UnconfirmedPasswordException extends IllegalStateException {

        public UnconfirmedPasswordException(Throwable cause) {
            super("A change of the master password was cut off and couldn't be repeated: " + cause.getMessage(), cause);
        }
    }

    /**
     * Has a running PostgreSQL backend sign its master user in with an IAM token only, or with the password again, by
     * the user's membership in {@code rds_iam}, which the auth proxy asks for at each sign-in. Open sessions stay.
     */
    public void changeMasterLogin(String containerName, String containerId, String masterUsername, boolean iam) {
        try (Lease _ = holdContainer(containerId)) {
            execUntilSuccess(containerName, containerId,
                    postgresSuperuserScript(postgresSuperuser(containerId, masterUsername),
                            postgresMasterLoginSql(masterUsername, iam)),
                    "master-user authentication change");
        }
    }

    static ExecCommand passwordRotationCommand(DatabaseEngine engine, String masterUsername,
                                               String oldPassword, String newPassword) {
        if (engine == DatabaseEngine.POSTGRES) {
            String effectiveUser = (masterUsername != null && !masterUsername.isBlank())
                    ? masterUsername : "postgres";
            return postgresScript(PostgresSuperuserSession.ENVIRONMENT, effectiveUser,
                    postgresPasswordRotationSql(effectiveUser, newPassword));
        }
        if (engine == DatabaseEngine.SQLSERVER) {
            String effectiveUser = (masterUsername != null && !masterUsername.isBlank())
                    ? masterUsername : "sa";
            return sqlServerScript(effectiveUser, oldPassword,
                    "ALTER LOGIN " + sqlServerIdentifier(effectiveUser)
                            + " WITH PASSWORD = N'" + sqlServerLiteral(newPassword)
                            + "' OLD_PASSWORD = N'" + sqlServerLiteral(oldPassword) + "';");
        }
        String effectiveUser = (masterUsername != null && !masterUsername.isBlank())
                ? masterUsername : "root";
        // MariaDB images ≥10.4 (Floci's floor is 10.11) ship only the `mariadb` client binary.
        String client = engine == DatabaseEngine.MARIADB ? "mariadb" : "mysql";
        return new ExecCommand(ExecInput.command(client, "-u" + effectiveUser),
                List.of(mysqlPasswordVariable(oldPassword),
                        ExecInput.environment(mysqlPasswordRotationSql(engine, newPassword))));
    }

    static String mysqlPasswordRotationSql(DatabaseEngine engine, String newPassword) {
        String escaped = newPassword.replace("\\", "\\\\").replace("'", "\\'");
        // MariaDB only accepts the PASSWORD() form; MySQL 8 only the plain literal.
        return engine == DatabaseEngine.MARIADB
                ? "SET PASSWORD = PASSWORD('" + escaped + "');"
                : "SET PASSWORD = '" + escaped + "';";
    }

    static String postgresPasswordRotationSql(String masterUsername, String newPassword) {
        return "ALTER ROLE " + quotePostgresIdentifier(masterUsername) + " WITH PASSWORD "
                + postgresLiteral(newPassword) + ";";
    }

    /**
     * The stock mysql/mariadb images grant {@code MYSQL_USER} only {@code ALL} on
     * {@code MYSQL_DATABASE}, so a master user cannot {@code CREATE DATABASE}, {@code CREATE USER}
     * or {@code GRANT} — operations real RDS master users perform routinely. A root master needs
     * nothing (and the images create no separate user for it).
     */
    static boolean needsMasterGrant(DatabaseEngine engine, String masterUsername) {
        return (engine == DatabaseEngine.MYSQL || engine == DatabaseEngine.MARIADB)
                && masterUsername != null && !masterUsername.isBlank() && !"root".equals(masterUsername);
    }

    static String mysqlMasterGrantSql(String masterUsername) {
        // Real RDS grants the master user a near-global privilege list (withholding SUPER, FILE
        // and SHUTDOWN); the emulator grants ALL for simplicity, mirroring how POSTGRES_USER is
        // already a superuser. Floci does not enforce AWS's MasterUsername charset, so the name
        // is escaped rather than trusted — this SQL runs as root inside the container.
        String escaped = masterUsername.replace("\\", "\\\\").replace("'", "\\'");
        return "GRANT ALL PRIVILEGES ON *.* TO '" + escaped + "'@'%' WITH GRANT OPTION;";
    }

    /**
     * Delivered as a {@code /docker-entrypoint-initdb.d} script installed between container create
     * and start, rather than a post-start root exec: the images run init scripts exactly once —
     * against an empty data directory, as root, after creating the master user. A reboot on a
     * reused volume therefore never re-runs it, which matters because the volume's real root
     * password survives a ModifyDBInstance master-password rotation (MYSQL_ROOT_PASSWORD only
     * takes effect on first initialization), so any post-start root exec would fail there.
     */
    private void installMasterGrantInitScript(String containerId, String masterUsername) {
        byte[] sql = mysqlMasterGrantSql(masterUsername).getBytes(StandardCharsets.UTF_8);
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId,
                "/docker-entrypoint-initdb.d", "floci-master-grants.sql", sql, 0644,
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, uploadBackoffMillis);
    }

    private String execUntilSuccess(String containerName, String containerId, ExecCommand command,
                                    String description) {
        return execUntilSuccess(containerName, containerId, command, description, new Semaphore(0));
    }

    private String execUntilSuccess(String containerName, String containerId, ExecCommand command,
                                    String description, Semaphore startupSignal) {
        return execUntilSuccess(containerName, containerId, attempt -> command, description, startupSignal, () -> { });
    }

    /**
     * Runs the command for each attempt, from 1 on, until one exits 0, for up to a minute, and returns what that wrote
     * to stdout. {@code cutOff} is told of each that ended without an exit code, which may have done its work.
     */
    private String execUntilSuccess(String containerName, String containerId, IntFunction<ExecCommand> commands,
                                    String description, Semaphore startupSignal, Runnable cutOff) {
        String lastOutput = "";
        for (int attempt = 1; attempt <= 60; attempt++) {
            try {
                ExecCommand command = commands.apply(attempt);
                ContainerExec.Result result = execInContainer(containerId, command.cmd(), command.env(), 5);
                lastOutput = result.stdout() + (result.stderr().isEmpty() ? "" : "\n" + result.stderr());
                if (result.exitCode() == 0) {
                    LOG.infov("Initialized {0} in RDS container {1}", description, containerName);
                    return result.stdout();
                }
                if (result.exitCode() < 0) {
                    cutOff.run();
                }
            } catch (Exception e) {
                cutOff.run();
                lastOutput = e.getMessage();
            }
            try {
                startupSignal.tryAcquire(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted initializing " + description + " in " + containerName, e);
            }
        }
        throw new IllegalStateException("Timed out initializing " + description + " in " + containerName + ": " + lastOutput);
    }

    /**
     * Waits for a server started with a parameter group's options to accept TCP connections. The
     * MySQL and MariaDB images check the options before they start anything, and every server reads
     * them as it starts, so a container that stops here refused one of them. A server still
     * starting when the wait ends is left to finish, as one started without a group is.
     */
    private void awaitServerWithParameterGroup(String containerName, String containerId, int enginePort) {
        if (awaitServer(containerName, containerId, enginePort, () -> true, true) == ServerWait.STOPPED) {
            throw new ParameterGroupRefusedException(serverErrors(containerId));
        }
    }

    /**
     * Waits until a new MySQL or MariaDB server accepts TCP connections, because AWS reports an instance as
     * available only once it can be connected to. While the image sets up the data directory its server listens on
     * a socket file alone. PostgreSQL has its own wait when its roles are set up. A server still starting when the
     * wait ends is left to finish, and one whose image has no bash for the probe is not waited for.
     *
     * @param wanted asked before each probe; the wait ends without an error once it says no
     * @return false when the server was still starting when its time ran out
     * @throws IllegalStateException when the server stopped or its container was removed instead
     */
    public boolean awaitListening(String containerId, DatabaseEngine engine, BooleanSupplier wanted) {
        if (containerId == null || engine != DatabaseEngine.MYSQL && engine != DatabaseEngine.MARIADB) {
            return true;
        }
        ServerWait end = awaitServer(containerId, containerId, engine.defaultPort(), wanted, false);
        if (end == ServerWait.STOPPED) {
            throw new IllegalStateException("The database server stopped while starting: " + serverErrors(containerId));
        }
        return end != ServerWait.TIMED_OUT;
    }

    /** How a wait for a server ended; {@code OVER} when it accepted a connection or was not waited for any longer. */
    private enum ServerWait { OVER, STOPPED, TIMED_OUT }

    /**
     * @param watchWithoutBash whether to look for the stop alone, for the whole wait, when the image has no bash for
     *                         the probe
     */
    private ServerWait awaitServer(String containerName, String containerId, int enginePort, BooleanSupplier wanted,
                                   boolean watchWithoutBash) {
        String[] probe = {"bash", "-c", ": < /dev/tcp/127.0.0.1/" + enginePort};
        long deadline = System.nanoTime() + serverStartLimit.toNanos();
        String lastProbeError = null;
        do {
            if (!wanted.getAsBoolean()) {
                return ServerWait.OVER;
            }
            if (hasStopped(containerId)) {
                return ServerWait.STOPPED;
            }
            try {
                long exitCode = execInContainer(containerId, probe, 5).exitCode();
                if (exitCode == 0) {
                    return ServerWait.OVER;
                }
                if (!watchWithoutBash && (exitCode == 126 || exitCode == 127)) {
                    LOG.warnv("RDS container {0} has no bash to ask with whether its server accepts connections:"
                            + " it may still be starting", containerName);
                    return ServerWait.OVER;
                }
            } catch (RuntimeException e) {
                // Logged only when the reason changes: the probe repeats five times a second.
                if (!Objects.equals(lastProbeError, e.getMessage())) {
                    lastProbeError = e.getMessage();
                    LOG.debugv("RDS container {0} is not accepting connections yet: {1}", containerName,
                            lastProbeError);
                }
            }
            try {
                TimeUnit.MILLISECONDS.sleep(SERVER_START_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the server in " + containerName, e);
            }
        } while (System.nanoTime() < deadline);
        LOG.warnv("The server in RDS container {0} was still starting after {1} s", containerName,
                serverStartLimit.toSeconds());
        return ServerWait.TIMED_OUT;
    }

    /**
     * Whether Docker reports the container stopped; false when Docker cannot say.
     *
     * @throws IllegalStateException when there is no such container any more
     */
    private boolean hasStopped(String containerId) {
        try {
            InspectContainerResponse.ContainerState state =
                    lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec().getState();
            return state != null && Boolean.FALSE.equals(state.getRunning());
        } catch (NotFoundException e) {
            throw new IllegalStateException("The database container was removed while its server was starting", e);
        } catch (RuntimeException e) {
            LOG.debugv("Could not inspect RDS container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /** The error lines of a stopped server's log, or its last lines when it named no error. */
    private String serverErrors(String containerId) {
        List<String> lines;
        try {
            lines = readLog(containerId);
        } catch (RuntimeException e) {
            return "its log could not be read: " + e.getMessage();
        }
        if (lines == null || lines.isEmpty()) {
            return "the server stopped without writing a log";
        }
        List<String> errors = lines.stream().filter(line -> line.contains("ERROR")).toList();
        List<String> reported = errors.isEmpty() ? lines : errors;
        return String.join(" | ", reported.subList(Math.max(0, reported.size() - 5), reported.size()));
    }

    /** A server that stopped while starting with a parameter group's options. */
    private static final class ParameterGroupRefusedException extends IllegalStateException {
        ParameterGroupRefusedException(String serverErrors) {
            super(serverErrors);
        }
    }

    /** The most recent lines {@link #readLog} reads, so one call never holds an unbounded history. */
    public static final int MAX_LOG_LINES = 100_000;

    /**
     * The container's log as Docker keeps it, stdout and stderr, at most the last
     * {@link #MAX_LOG_LINES} lines, each with Docker's RFC 3339 timestamp in front. Null when Docker
     * no longer knows the container, so the caller can tell a missing backend from an empty log. A
     * read that does not finish in time fails rather than returning part of the log.
     */
    public List<String> readLog(String containerId) {
        return readLog(containerId, Duration.ofSeconds(10));
    }

    List<String> readLog(String containerId, Duration timeout) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                synchronized (raw) {
                    raw.writeBytes(frame.getPayload());
                }
            }
        };
        try (callback) {
            boolean completed = lifecycleManager.getDockerClient().logContainerCmd(containerId)
                    .withStdOut(true).withStdErr(true).withTimestamps(true).withTail(MAX_LOG_LINES)
                    .exec(callback)
                    .awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!completed) {
                // Closing the callback (try-with-resources) stops the stream, so nothing writes into
                // the buffer after this read gives up.
                throw new IllegalStateException("Timed out reading the log of container " + containerId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading the log of container " + containerId, e);
        } catch (NotFoundException e) {
            return null;
        } catch (IOException e) {
            throw new IllegalStateException("Could not close the log stream of container " + containerId, e);
        }
        String text;
        synchronized (raw) {
            text = raw.toString(StandardCharsets.UTF_8);
        }
        if (text.isEmpty()) {
            return List.of();
        }
        return List.of(text.split("\r?\n"));
    }

    /**
     * Dumps every database in UTF-8, as Floci reads the dump. PostgreSQL has no UTF-8 for some text: a database in
     * {@code MULE_INTERNAL} has no conversion to it, one in {@code SQL_ASCII} may hold any byte, and one in
     * {@code WIN1252} may hold a byte without a character. Where that dump fails, each database is dumped in its own
     * encoding, and {@link PostgresDumpText} keeps the bytes that are not UTF-8. A dump that timed out still runs in
     * the container, so no second one is started beside it.
     *
     * @see <a href="https://www.postgresql.org/docs/current/multibyte.html">Character Set Support</a>
     */
    public String createPostgresSnapshot(String containerId, String masterUsername) {
        String effectiveUser = postgresSuperuser(containerId, masterUsername);
        ByteArrayOutputStream dump = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try (Lease _ = holdContainer(containerId)) {
            long exitCode = dumpPostgres(containerId, effectiveUser, "UTF8", dump, errors);
            if (exitCode != 0) {
                LOG.warnv("pg_dumpall in UTF-8 failed in container {0}, taking each database in its own encoding: {1}",
                        containerId, errors.toString(StandardCharsets.UTF_8));
                dump.reset();
                errors.reset();
                exitCode = dumpPostgres(containerId, effectiveUser, "SQL_ASCII", dump, errors);
            }
            if (exitCode != 0) {
                throw new RuntimeException("pg_dumpall failed with exit code " + exitCode + ": "
                        + errors.toString(StandardCharsets.UTF_8));
            }
            return PostgresDumpText.of(dump.toByteArray());
        } catch (Exception e) {
            throw new RuntimeException("Failed to create postgres snapshot", e);
        }
    }

    /** {@code encoding} is that of the dump's text; {@code SQL_ASCII} leaves it as each database holds it. */
    private long dumpPostgres(String containerId, String superuser, String encoding, OutputStream dump,
                              OutputStream errors) {
        return execInContainer(containerId, new String[]{"pg_dumpall", "-U", superuser},
                List.of(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS, "PGCLIENTENCODING=" + encoding), 120,
                dump, errors)
                .throwIfTimedOut(containerId).exitCode();
    }

    /**
     * Runs one query as the backend's superuser ({@link #postgresSuperuser}) and returns its rows, one per
     * line, unaligned and without headers. The session uses ISO dates in UTC, so a value's text output does not depend on the
     * image's defaults, and gives text in UTF-8 where the database's encoding has a conversion to it.
     */
    public String queryPostgres(String containerId, String masterUsername, String database, String sql) {
        ByteArrayOutputStream rows = new ByteArrayOutputStream();
        queryPostgres(containerId, masterUsername, database, sql, rows, 600);
        return rows.toString(StandardCharsets.UTF_8);
    }

    /**
     * {@link #queryPostgres(String, String, String, String)} writing the rows to {@code rows} as
     * psql prints them, so a large result never has to be held in memory.
     */
    public void queryPostgres(String containerId, String masterUsername, String database, String sql,
                              OutputStream rows, int timeoutSeconds) {
        String effectiveUser = postgresSuperuser(containerId, masterUsername);
        String[] cmd = {
                "env", PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS
                        + " -c DateStyle=ISO -c TimeZone=UTC -c IntervalStyle=postgres",
                // Not by -d, which reads a name with an equals sign as a connection string.
                "PGDATABASE=" + database,
                "psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1",
                "-U", effectiveUser, "-c", POSTGRES_READ_UTF8_SQL, "-c", sql
        };
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try (Lease _ = holdContainer(containerId)) {
            ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd,
                    timeoutSeconds, rows, errors).throwIfTimedOut(containerId);
            if (result.exitCode() != 0) {
                throw new IllegalStateException("psql failed with exit code " + result.exitCode() + ": "
                        + errors.toString(StandardCharsets.UTF_8).trim());
            }
        }
    }

    /**
     * Replays a {@link #createPostgresSnapshot} dump by a {@link PostgresRestorePlan}, which runs no code of a user as
     * the backend's superuser and lets no role of the dump sign in before the end. In a backend initialized as
     * {@link #POSTGRES_ADMIN_ROLE} the roles and databases are as RDS gives them to an instance, so a dump of an older
     * backend, whose master user was the bootstrap superuser, restores with the master as RDS has it, and that role
     * gets back the password of this start, which the dump replaced.
     */
    public void restorePostgresSnapshot(String containerId, String masterUsername, String sqlDump) {
        String master = effectivePostgresMaster(masterUsername);
        String superuser = postgresSuperuser(containerId, master);
        boolean adminBackend = !superuser.equals(master);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("dump.sql", PostgresRestorePlan.script(
                new String(PostgresDumpText.bytes(sqlDump), StandardCharsets.ISO_8859_1), superuser,
                "floci_" + randomHex(8), postgresRestoreAdditions(master, superuser)));
        files.put("restore.sh", utf8(postgresRestoreScript()));
        runSnapshotScript(containerId, "postgres-restore", files,
                new String[]{"sh", "/tmp/restore.sh", superuser},
                List.of(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS), 60, 300, "psql restore");
        RdsContainerHandle handle = activeHandleOfContainer(containerId);
        RdsContainerHandle.PostgresSuperuser login = handle == null ? null : handle.getPostgresSuperuser();
        if (adminBackend && login != null && login.password() != null) {
            String sql = postgresPasswordRotationSql(superuser, login.verifier());
            try (Lease _ = holdContainer(containerId)) {
                execUntilSuccess(containerId, containerId, postgresSuperuserScript(superuser, sql),
                        "PostgreSQL superuser password");
            }
        }
    }

    /**
     * Uploads {@code files} into the container's {@code /tmp} and runs {@code cmd}, again every second
     * while it exits 2, which the snapshot scripts answer while the server does not accept connections
     * yet: a just-created MySQL or MariaDB container is still initializing its data directory on a
     * server that does not listen on TCP, and psql exits 2 when it cannot connect. Returns the
     * command's output; any other failure, or a server still not answering after {@code attempts}
     * tries, throws with {@code operation} and the command's error output.
     */
    private String runSnapshotScript(String containerId, String uploadName, Map<String, byte[]> files,
                                     String[] cmd, List<String> env, int attempts, int timeoutSeconds,
                                     String operation) {
        try (Lease _ = holdContainer(containerId)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bos)) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
                for (Map.Entry<String, byte[]> file : files.entrySet()) {
                    addTarEntry(tar, file.getKey(), file.getValue());
                }
            }
            byte[] archive = bos.toByteArray();
            StreamedCopies.copyStreamed(lifecycleManager.getDockerClient(), containerId,
                    "/tmp", uploadName, out -> out.write(archive),
                    RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, uploadBackoffMillis);

            boolean succeeded = false;
            try {
                ContainerExec.Result result = null;
                for (int i = 0; i < attempts; i++) {
                    result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, env,
                            timeoutSeconds);
                    if (result.exitCode() != 2) {
                        break;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Interrupted while waiting to run " + operation, ie);
                    }
                }

                if (result == null || result.exitCode() != 0) {
                    String errMsg = result != null ? (result.stderr().isEmpty() ? result.stdout() : result.stderr()) : "";
                    throw new RuntimeException(operation + " failed with exit code "
                            + (result != null ? result.exitCode() : -1) + ": " + errMsg);
                }
                succeeded = true;
                return result.stdout();
            } finally {
                // On success the script's own EXIT trap has removed it.
                if (!succeeded && files.containsKey("dump.sql")) {
                    removeDump(containerId);
                }
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to run " + operation, e);
        }
    }

    /**
     * Removes the uploaded dump when the script could not: it gave up on a server that never answered,
     * or its exec timed out or was killed. Best effort, since the container may be gone.
     */
    private void removeDump(String containerId) {
        try {
            ContainerExec.run(lifecycleManager.getDockerClient(), containerId,
                    new String[]{"rm", "-f", "/tmp/dump.sql"}, 30);
        } catch (RuntimeException e) {
            LOG.debugv("Could not remove /tmp/dump.sql from {0}: {1}", containerId, e.getMessage());
        }
    }

    /**
     * A logical copy of a MySQL or MariaDB server, the counterpart of {@link #createPostgresSnapshot}:
     * every user schema (with its routines, triggers and events), then every role and every account
     * but root and the image's own system accounts, recreated from {@code SHOW CREATE USER} and
     * {@code SHOW GRANTS}. The {@code mysql} system schema itself is not copied, since MySQL 8 cannot
     * load one into a fresh server. It runs as the master user, whom the instance's init script
     * granted ALL on *.*, once the server accepts that user over TCP: Floci reports an instance
     * {@code available} while the image is still initializing it.
     */
    public String createMysqlSnapshot(DatabaseEngine engine, String containerId,
                                      String masterUsername, String masterPassword) {
        MysqlTools tools = MysqlTools.of(engine);
        String[] cmd = {"sh", "/tmp/floci-mysql-dump.sh", tools.client(), tools.dump(), mysqlUser(masterUsername),
                tools.dumpFlags(), tools.accountClause(), tools.roleFilter()};
        return runSnapshotScript(containerId, "mysql-dump", Map.of("floci-mysql-dump.sh", utf8(mysqlDumpScript())),
                cmd, mysqlPasswordEnv(masterPassword), 120, 300, tools.dump());
    }

    /**
     * Replays a {@link #createMysqlSnapshot} copy into a just-created MySQL or MariaDB instance, once
     * its server accepts the master user over TCP rather than into the initializing server the
     * image is about to stop.
     */
    public void restoreMysqlSnapshot(DatabaseEngine engine, String containerId,
                                     String masterUsername, String masterPassword, String sqlDump) {
        MysqlTools tools = MysqlTools.of(engine);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("dump.sql", utf8(sqlDump));
        files.put("restore.sh", utf8(mysqlRestoreScript()));
        String[] cmd = {"sh", "/tmp/restore.sh", tools.client(), mysqlUser(masterUsername)};
        runSnapshotScript(containerId, "mysql-restore", files, cmd, mysqlPasswordEnv(masterPassword), 120, 300,
                tools.client() + " restore");
    }

    /**
     * The client binaries and dump flags of an engine, and the end of its account query. MariaDB
     * images ship only the {@code mariadb-*} names, and list roles in {@code mysql.user} next to
     * accounts, which {@code SHOW CREATE USER} refuses, so they are recreated with {@code CREATE ROLE}.
     * A MySQL role is an account, and {@code SHOW CREATE USER} names an account's default roles, so
     * the accounts used as roles are created first, by a server of version 8, whose tables of roles an
     * older one does not have. MySQL's dump leaves out the GTID state, which a fresh server would refuse to load.
     */
    record MysqlTools(String client, String dump, String dumpFlags, String accountClause, String roleFilter) {
        static MysqlTools of(DatabaseEngine engine) {
            return engine == DatabaseEngine.MARIADB
                    ? new MysqlTools("mariadb", "mariadb-dump", "", "AND is_role = 'N'", "is_role = 'Y'")
                    : new MysqlTools("mysql", "mysqldump", "--set-gtid-purged=OFF",
                            "/*!80000 ORDER BY (user, host) IN (SELECT FROM_USER, FROM_HOST FROM mysql.role_edges"
                                    + " UNION SELECT DEFAULT_ROLE_USER, DEFAULT_ROLE_HOST FROM mysql.default_roles)"
                                    + " DESC */",
                            "FALSE");
        }
    }

    /** The password goes in the exec's own environment, so it is not part of the command Docker records. */
    private static List<String> mysqlPasswordEnv(String masterPassword) {
        return List.of(mysqlPasswordVariable(masterPassword));
    }

    private static String mysqlPasswordVariable(String password) {
        return "MYSQL_PWD=" + (password == null ? "" : password);
    }

    private static String mysqlUser(String masterUsername) {
        return masterUsername != null && !masterUsername.isBlank() ? masterUsername : "root";
    }

    static String mysqlDumpScript() {
        return """
                #!/bin/sh
                # usage: floci-mysql-dump.sh <client> <dump> <user> <dump flags> <account clause> <role filter>
                # The password arrives in MYSQL_PWD. Names are read one per line, so the client
                # escapes a newline in one as \\n (batch mode without -r) and unesc restores it. A statement
                # carries names the instance's users chose, so the client reads it in binary mode, with its
                # client commands off, as the restore does.
                set -ef
                C="$1"; D="$2"; U="$3"; FLAGS="$4"; ACCOUNT_CLAUSE="$5"; ROLE_FILTER="$6"
                SQL() { "$C" --binary-mode -h127.0.0.1 --protocol=TCP -u"$U" -N -B -r -e "$1"; }
                NAMES() { "$C" --binary-mode -h127.0.0.1 --protocol=TCP -u"$U" -N -B -e "$1"; }
                # Sets R to the name in $1 with its escapes undone; the dot keeps a trailing newline.
                unesc() { R=$(printf '%b.' "$1"); R=${R%.}; }
                # Exit 2: the server does not accept the master user over TCP yet. Past this point a
                # failure exits 1, even mysqldump's own exit 2, so it is not retried as one.
                VERSION=$(SQL "SELECT VERSION()" 2>/dev/null) || exit 2
                trap 'rc=$?; if [ "$rc" = 2 ]; then exit 1; fi' EXIT
                # A server prints some texts of an account as they stand. Of one that has to be escaped no copy is
                # made, as SQL would read it as something else. ESCAPED is true for such a text. MySQL 5.6 does not
                # print the plugin of an account either: most would come without a password, and no server takes the
                # hash of a sha256_password account back.
                ESCAPED() { echo "QUOTE($1) <> CONCAT('''', $1, '''')"; }
                OF="SELECT CONCAT(QUOTE(user),'@',QUOTE(host)) FROM mysql"
                COLUMNS="$OF.columns_priv WHERE column_name REGEXP '[^0-9A-Za-z_$]'"
                PROXIES="$OF.proxies_priv WHERE $(ESCAPED "CONCAT(user, host, proxied_user, proxied_host)")"
                # Every version prints what an account requires of a certificate as it stands, MySQL 8 the quotes of
                # its attributes too.
                CHECK="$OF.user WHERE $(ESCAPED "CONCAT(x509_issuer, x509_subject, ssl_cipher)") \\
                  /*!80021 OR INSTR(user_attributes->>'$.metadata', '''') */"
                case "$VERSION" in
                  5.6.*) CHECK="$CHECK OR $(ESCAPED "CONCAT_WS('', user, host, authentication_string)")
                    OR plugin NOT IN ('', 'mysql_native_password', 'mysql_old_password')
                    UNION $PROXIES UNION $COLUMNS" ;;
                  5.7.*) CHECK="$CHECK UNION $COLUMNS" ;;
                  *MariaDB*) CHECK="$CHECK OR $(ESCAPED authentication_string) UNION $PROXIES /*!100400 UNION
                    $OF.global_priv WHERE $(ESCAPED "JSON_EXTRACT(priv, '\\$**.authentication_string')") */" ;;
                esac
                refuse() {
                  REFUSED=$(SQL "$CHECK")
                  if [ -n "$REFUSED" ]; then
                    echo "Cannot copy accounts with a name, text or plugin the server cannot print as SQL: $REFUSED" >&2
                    exit 1
                  fi
                }
                refuse
                DBS=$(NAMES "SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT IN \\
                  ('mysql','sys','performance_schema','information_schema')")
                set --
                while IFS= read -r db; do
                  if [ -n "$db" ]; then unesc "$db"; set -- "$@" "$R"; fi
                done <<EOF
                $DBS
                EOF
                if [ $# -gt 0 ]; then
                  # shellcheck disable=SC2086
                  "$D" -h127.0.0.1 --protocol=TCP -u"$U" --routines --events --triggers \\
                    --single-transaction --hex-blob --no-tablespaces $FLAGS --databases "$@"
                fi
                ROLES=$(NAMES "SELECT QUOTE(user) FROM mysql.user WHERE $ROLE_FILTER")
                OTHERS="user NOT IN \\
                  ('','root','mysql.sys','mysql.session','mysql.infoschema','mariadb.sys','healthcheck','PUBLIC')"
                # The grants of MySQL 5.6 do not tell that a password has expired. Read before the accounts, so that
                # each of these is one of them.
                EXPIRED=
                case "$VERSION" in 5.6.*)
                  EXPIRED=$(SQL "SELECT CONCAT('ALTER USER ', QUOTE(user), '@', QUOTE(host), ' PASSWORD EXPIRE;')
                    FROM mysql.user WHERE $OTHERS AND password_expired = 'Y'") ;;
                esac
                ACCOUNTS=$(NAMES "SELECT CONCAT(QUOTE(user),'@',QUOTE(host)) FROM mysql.user WHERE $OTHERS \\
                  $ACCOUNT_CLAUSE")
                # Every role and account is created before any grant, which can name a role.
                while IFS= read -r role; do
                  if [ -n "$role" ]; then unesc "$role"; printf 'CREATE ROLE IF NOT EXISTS %s;\\n' "$R"; fi
                done <<EOF
                $ROLES
                EOF
                # MySQL 5.6 has no SHOW CREATE USER. Its grants carry the password, and make the account, one without
                # a password only while NO_AUTO_CREATE_USER is off, which it is not by default on MariaDB. They leave
                # out a hash that stands in authentication_string alone, as an IAM user's may.
                case "$VERSION" in 5.6.*)
                  echo "SET SESSION sql_mode = '';"
                  SQL "SELECT CONCAT('GRANT USAGE ON *.* TO ', QUOTE(user), '@', QUOTE(host),
                    ' IDENTIFIED BY PASSWORD ', QUOTE(authentication_string), ';') FROM mysql.user
                    WHERE $OTHERS AND plugin = 'mysql_native_password' AND password = ''
                    AND authentication_string <> ''" ;;
                esac
                while IFS= read -r acct; do
                  if [ -n "$acct" ]; then
                    unesc "$acct"; acct=$R
                    case "$VERSION" in 5.6.*) continue ;; esac
                    # MySQL prints a binary password hash as hex only when asked; MariaDB has no such setting.
                    stmt=$(SQL "SET SESSION print_identified_with_as_hex = ON; SHOW CREATE USER $acct" 2>/dev/null \\
                           || SQL "SHOW CREATE USER $acct")
                    printf '%s;\\n' "$stmt" | sed 's/^CREATE USER /CREATE USER IF NOT EXISTS /'
                  fi
                done <<EOF
                $ACCOUNTS
                EOF
                while IFS= read -r grantee; do
                  # Batch mode without -r prints each statement on one line (a newline in a name is \\n), so one row is
                  # one statement whatever a name contains; %b undoes the escapes.
                  if [ -n "$grantee" ]; then
                    unesc "$grantee"; GRANTS=$(NAMES "SHOW GRANTS FOR $R")
                    printf '%s\\n' "$GRANTS" | while IFS= read -r g; do printf '%b;\\n' "$g"; done
                  fi
                done <<EOF
                $ROLES
                $ACCOUNTS
                EOF
                [ -z "$EXPIRED" ] || printf '%s\\n' "$EXPIRED"
                # An account can have been made or changed while the rows were copied.
                refuse
                echo "FLUSH PRIVILEGES;"
                """;
    }

    static String mysqlRestoreScript() {
        return """
                #!/bin/sh
                # usage: restore.sh <client> <user>; the password arrives in MYSQL_PWD.
                C="$1"; U="$2"
                # The dump holds every schema and account; leave none behind for FILE-privileged readers.
                # Exit 2 means the server is not up: the caller retries, and needs the dump.
                trap 'rc=$?; [ "$rc" = 2 ] || rm -f /tmp/dump.sql' EXIT
                "$C" -h127.0.0.1 --protocol=TCP -u"$U" -e "SELECT 1" >/dev/null 2>&1 || exit 2
                # The replay runs in binary mode, which every MySQL (5.6.3) and MariaDB (10.0) client has:
                # for input it reads from a file or a pipe, every client command but DELIMITER and \\C (and
                # MariaDB's \\-, which turns its sandbox on) is off, so a line such as \\! is refused as an
                # unknown command, or sent to the server as SQL, rather than run in the container. A client
                # without the option fails the restore here.
                "$C" --binary-mode -h127.0.0.1 --protocol=TCP -u"$U" < /tmp/dump.sql || exit 1
                """;
    }

    /**
     * Gives a restored database the name a point in time restore asked for. {@code from} is the
     * database the source's dump brought over: its DBName, or the master user's name when it had
     * none, which is how the image names its default database. The rename runs connected to
     * template1, so it also works when {@code from} is {@code postgres}.
     */
    public void renamePostgresDatabase(String containerId, String masterUsername, String from, String to) {
        String effectiveUser = postgresSuperuser(containerId, masterUsername);
        String sql = "ALTER DATABASE " + quotePostgresIdentifier(from) + " RENAME TO " + quotePostgresIdentifier(to);
        ExecCommand command = postgresCommand("psql", "-v", "ON_ERROR_STOP=1", "-U", effectiveUser,
                "-d", "template1", "-c", sql);
        try (Lease _ = holdContainer(containerId)) {
            ContainerExec.Result result = execInContainer(containerId, command.cmd(), command.env(), 60);
            if (result.exitCode() != 0) {
                throw new RuntimeException("Renaming database " + from + " to " + to + " failed with exit code "
                        + result.exitCode() + ": " + result.stderr());
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to rename database " + from + " to " + to, e);
        }
    }

    /** A PostgreSQL quoted identifier: wrapped in double quotes, with each embedded one doubled. */
    static String quotePostgresIdentifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    /**
     * What a restore adds to a dump in a backend whose superuser is {@code superuser}. The functions of
     * {@link #postgresDatabaseFunctionsSql} come before the schema of a database, where a view may name a renamed
     * built-in. A dump taken before Floci made the predefined roles has none.
     */
    static PostgresRestorePlan.Additions postgresRestoreAdditions(String masterUsername, String superuser) {
        String database = PostgresSuperuserSession.CATALOG_ONLY_SQL + ";\n" + postgresDatabaseFunctionsSql();
        if (superuser.equals(effectivePostgresMaster(masterUsername))) {
            return new PostgresRestorePlan.Additions("", database, "", postgresIamRoleInitSql(), true);
        }
        return new PostgresRestorePlan.Additions(postgresRdsRolesAloneSql(masterUsername), database,
                postgresServerFileOwnersSql(), postgresRdsDatabasesSql(masterUsername), false);
    }

    /** Clears the backend of what the dump makes itself and runs the script that replays it, as the superuser. */
    static String postgresRestoreScript() {
        return """
                #!/bin/sh
                set -e
                USER="$1"
                # The dump holds every database; leave none behind. Exit 2 means the server is not up:
                # the caller retries, and needs it.
                trap 'rc=$?; [ "$rc" = 2 ] || rm -f /tmp/dump.sql' EXIT

                VERSION=$(psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -tAc "SHOW server_version_num")

                # Until the end nobody but the superuser signs in
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres <<'SQL'
                DO $floci$
                DECLARE
                    role name;
                BEGIN
                    FOR role IN SELECT rolname FROM pg_roles WHERE rolcanlogin AND oid <> 10 LOOP
                        EXECUTE format('ALTER ROLE %I NOLOGIN', role);
                    END LOOP;
                END
                $floci$;
                DO $floci$
                BEGIN
                    FOR i IN 1..600 LOOP
                        PERFORM pg_terminate_backend(pid) FROM pg_stat_activity WHERE usesysid <> 10;
                        EXIT WHEN NOT FOUND;
                        IF i = 600 THEN
                            RAISE EXCEPTION 'a session of a user does not end';
                        END IF;
                        PERFORM pg_sleep(0.05);
                        PERFORM pg_stat_clear_snapshot();
                    END LOOP;
                END
                $floci$;
                SQL

                # Drop every database but postgres, template0 and template1, including template
                # databases an image creates at startup (PostGIS's template_postgis), which the dump
                # creates again. Terminate target connections (including pg_cron workers).
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -tAc \\
                  "SELECT datname FROM pg_database WHERE datname NOT IN ('postgres', 'template0', 'template1')" \\
                  | while read -r db; do
                      [ -z "$db" ] && continue
                      psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE \\"$db\\" IS_TEMPLATE false"
                      if [ "$VERSION" -ge 130000 ]; then
                        psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "DROP DATABASE IF EXISTS \\"$db\\" WITH (FORCE)"
                      else
                        psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE \\"$db\\" ALLOW_CONNECTIONS false" \\
                          -c "SELECT pg_terminate_backend(s.pid) FROM pg_stat_activity s
                              JOIN pg_database d ON d.oid = s.datid WHERE NOT d.datallowconn" \\
                          -c "DROP DATABASE IF EXISTS \\"$db\\""
                      fi
                    done

                # The databases kept above may belong to a role dropped below, as postgres and template1
                # belong to the master user of an instance initialized as rdsadmin
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE postgres OWNER TO CURRENT_USER"
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE template1 OWNER TO CURRENT_USER"

                # Drop all non-current-user, non-system roles
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -tAc \\
                  "SELECT rolname FROM pg_roles WHERE rolname <> current_user AND rolname NOT LIKE 'pg_%'" \\
                  | while read -r role; do
                      [ -z "$role" ] && continue
                      psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "DROP ROLE IF EXISTS \\"$role\\""
                    done

                # Connected to postgres. It creates extensions, so its sessions keep the default search path of each
                # database, and its other roles may not ask for the settings only a superuser has
                """ + "PGOPTIONS='" + PostgresSuperuserSession.OPTIONS_BUT_SEARCH_PATH
                + "' psql -X -q -v ON_ERROR_STOP=1 -U \"$USER\" -d postgres -f /tmp/dump.sql\n";
    }

    private static void addTarEntry(
            TarArchiveOutputStream tar,
            String name, byte[] bytes) throws IOException {
        TarArchiveEntry entry =
                new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        // The dump holds every schema; only root, who restores it, may read it.
        entry.setMode(name.endsWith(".sql") ? 0600 : 0755);
        tar.putArchiveEntry(entry);
        tar.write(bytes);
        tar.closeArchiveEntry();
    }

    private static byte[] utf8(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        return execInContainer(containerId, cmd, List.of(), timeoutSeconds);
    }

    ContainerExec.Result execInContainer(String containerId, String[] cmd, List<String> env, int timeoutSeconds) {
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, env, timeoutSeconds);
    }

    ContainerExec.Result execInContainer(String containerId, String[] cmd, List<String> env, int timeoutSeconds,
                                         OutputStream stdout, OutputStream stderr) {
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, env, timeoutSeconds,
                stdout, stderr);
    }

    /**
     * Whether a server of {@code engine} would set up a new volume of this name: Docker says that there is none. False
     * when Docker does not answer, for a host path, and for SQL Server, which Floci does not wait for.
     */
    public boolean setsUpNewVolume(DatabaseEngine engine, String dockerVolumeName) {
        if (engine == DatabaseEngine.SQLSERVER || dockerVolumeName == null
                || !ContainerStorageHelper.isNamedVolumeMode(config)) {
            return false;
        }
        try {
            lifecycleManager.getDockerClient().inspectVolumeCmd(dockerVolumeName).exec();
            return false;
        } catch (NotFoundException missing) {
            return true;
        } catch (RuntimeException unknown) {
            LOG.debugv(unknown, "Docker did not say whether the volume {0} exists", dockerVolumeName);
            return false;
        }
    }

    public void removeVolume(String instanceId, String volumeId) {
        removeVolume(instanceId, instanceId,
                ContainerStorageHelper.resourceName(config, "rds", volumeId, instanceId));
    }

    public void removeVolume(
            String runtimeId, String containerStorageResourceId, String dockerVolumeName) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            requireSafeStorageComponent(
                    containerStorageResourceId, "container storage resource ID");
            String exactVolumeName = requireSafeStorageComponent(
                    dockerVolumeName, "Docker volume name");
            String key = "volume:" + exactVolumeName;
            String owner = activeStorageOwners.get(key);
            if (owner != null) {
                throw new IllegalStateException(
                        "Refusing to remove active RDS storage " + exactVolumeName
                                + ", owned by " + owner);
            }
            ContainerStorageHelper.removeOwnedNamedVolumeStrict(
                    config, lifecycleManager, exactVolumeName);
        }
        // host-path mode: host directories are not removed automatically
    }

    private String storageKey(String storageResourceId, String exactVolumeName) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            return "volume:" + exactVolumeName;
        }
        Path hostPath = ContainerStorageHelper.hostResourcePath(
                config, "rds", storageResourceId).toAbsolutePath().normalize();
        return "path:" + hostPath;
    }

    private void claimStorage(String storageKey, String runtimeId) {
        String existingOwner = activeStorageOwners.putIfAbsent(storageKey, runtimeId);
        if (existingOwner != null && !existingOwner.equals(runtimeId)) {
            throw new IllegalStateException(
                    "RDS storage " + storageKey + " is already owned by " + existingOwner);
        }
    }

    private void releaseOwnership(String storageKey, String containerKey, String runtimeId) {
        if (storageKey != null) {
            activeStorageOwners.remove(storageKey, runtimeId);
        }
        if (containerKey != null) {
            activeStorageOwners.remove(containerKey, runtimeId);
        }
        claimedRuntimes.remove(runtimeId);
        cleanupPending.remove(runtimeId);
        preCreateCleanupPending.remove(runtimeId);
    }

    private static String requireSafeStorageComponent(String value, String label) {
        if (value == null || value.isBlank()
                || ".".equals(value) || "..".equals(value)
                || !SAFE_STORAGE_COMPONENT.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + label + ": " + value);
        }
        return value;
    }

    static List<String> buildEnvVars(DatabaseEngine engine, String masterUsername,
                                     String masterPassword, String dbName) {
        String effectiveUser = (masterUsername != null && !masterUsername.isBlank()) ? masterUsername : "postgres";
        String effectiveDb = (dbName != null && !dbName.isBlank()) ? dbName : effectiveUser;

        List<String> envs = new ArrayList<>();
        switch (engine) {
            case POSTGRES -> {
                // Initialized as rdsadmin, whose password Floci sets again on every start; the master user is
                // created by the init script installPostgresMasterInitScript adds.
                boolean adminBootstrap = bootstrapsAsAdminRole(masterUsername);
                envs.add("POSTGRES_USER=" + (adminBootstrap ? POSTGRES_ADMIN_ROLE : effectiveUser));
                envs.add("POSTGRES_PASSWORD=" + (adminBootstrap ? randomPostgresPassword() : masterPassword));
                envs.add("POSTGRES_DB=" + effectiveDb);
                envs.add("POSTGRES_HOST_AUTH_METHOD=md5");
            }
            case MYSQL -> {
                envs.add("MYSQL_ROOT_PASSWORD=" + masterPassword);
                if (!"root".equals(effectiveUser)) {
                    envs.add("MYSQL_USER=" + effectiveUser);
                    envs.add("MYSQL_PASSWORD=" + masterPassword);
                }
                envs.add("MYSQL_DATABASE=" + effectiveDb);
            }
            case MARIADB -> {
                envs.add("MARIADB_ROOT_PASSWORD=" + masterPassword);
                if (!"root".equals(effectiveUser)) {
                    envs.add("MARIADB_USER=" + effectiveUser);
                    envs.add("MARIADB_PASSWORD=" + masterPassword);
                }
                envs.add("MARIADB_DATABASE=" + effectiveDb);
            }
            case SQLSERVER -> {
                envs.add("ACCEPT_EULA=Y");
                envs.add("MSSQL_SA_PASSWORD=" + masterPassword);
            }
        }
        return envs;
    }

    static List<String> buildContainerCmd(DatabaseEngine engine, String image) {
        return buildContainerCmd(engine, image, Map.of());
    }

    /**
     * The server options for an engine, with a parameter group's overrides ahead of the options
     * Floci needs, so a group cannot take away the authentication plugin the proxy relies on.
     */
    static List<String> buildContainerCmd(
            DatabaseEngine engine, String image, Map<String, String> engineParameters) {
        List<String> cmd = new ArrayList<>(engineParameterOptions(engine, engineParameters));
        cmd.addAll(authenticationOptions(engine, image));
        return cmd;
    }

    /**
     * A parameter group's overrides as server options. PostgreSQL takes only
     * {@code rds.logical_replication}, whose value of 1 becomes {@code wal_level=logical}; its
     * other values, and SQL Server's, give no options. For MySQL or MariaDB each
     * override takes the {@code --loose-} prefix, so a parameter only Aurora or RDS knows (or one
     * an older server does not have) is skipped with a warning instead of stopping the server. A
     * value that is a formula, such as {@code {DBInstanceClassMemory*3/4}}, is worked out by AWS
     * from the instance class and is left to the server's default, as are the parameters that
     * decide where the server listens and keeps its data, which Floci controls, and the ones that
     * would lock Floci's proxy out. {@code time_zone} is set through {@code --default-time-zone}, and
     * Aurora's {@code binlog_format=OFF}, which turns binary logging off, through
     * {@code --skip-log-bin}.
     */
    public static List<String> engineParameterOptions(
            DatabaseEngine engine, Map<String, String> engineParameters) {
        if (engine == DatabaseEngine.POSTGRES && engineParameters != null
                && "1".equals(engineParameters.get("rds.logical_replication"))) {
            return List.of("-c", "wal_level=logical");
        }
        if (engineParameters == null || engineParameters.isEmpty()
                || (engine != DatabaseEngine.MYSQL && engine != DatabaseEngine.MARIADB)) {
            return List.of();
        }
        List<String> options = new ArrayList<>();
        for (Map.Entry<String, String> parameter : new TreeMap<>(engineParameters).entrySet()) {
            String name = parameter.getKey();
            String value = parameter.getValue();
            if (name == null || value == null || !MYSQL_PARAMETER_NAME.matcher(name).matches()
                    || value.contains("{")) {
                continue;
            }
            String normalizedName = name.replace('-', '_').toLowerCase(Locale.ROOT);
            if (FLOCI_CONTROLLED_MYSQL_PARAMETERS.contains(normalizedName)) {
                continue;
            }
            if (normalizedName.equals("binlog_format") && value.equalsIgnoreCase("OFF")) {
                options.add("--skip-log-bin");
                continue;
            }
            options.add("--loose-" + MYSQL_OPTION_NAMES.getOrDefault(normalizedName, name) + "=" + value);
        }
        return options;
    }

    private static List<String> authenticationOptions(DatabaseEngine engine, String image) {
        // Keep the backend handshake on mysql_native_password so the transparent proxy can
        // validate the client scramble. MySQL 8.4 removed default-authentication-plugin and
        // requires the native plugin to be enabled separately before selecting it as the default.
        // Indeterminate tags and MySQL 9+ use the server default, which the proxy also supports.
        return switch (engine) {
            case MYSQL -> {
                Optional<MySqlVersion> version = mysqlImageVersion(image);
                if (version.isEmpty() || version.get().major() >= 9) {
                    yield List.of();
                }
                yield version.get().major() == 8 && version.get().minor() >= 4
                        ? List.of(
                                "--mysql-native-password=ON",
                                "--authentication-policy=mysql_native_password")
                        : List.of("--default-authentication-plugin=mysql_native_password");
            }
            case POSTGRES, MARIADB, SQLSERVER -> List.of();
        };
    }

    private static Optional<MySqlVersion> mysqlImageVersion(String image) {
        if (image == null || image.isBlank()) {
            return Optional.empty();
        }
        String reference = image;
        int digestSeparator = reference.indexOf('@');
        if (digestSeparator >= 0) {
            reference = reference.substring(0, digestSeparator);
        }
        int slashSeparator = reference.lastIndexOf('/');
        int tagSeparator = reference.lastIndexOf(':');
        if (tagSeparator < slashSeparator || tagSeparator == reference.length() - 1) {
            return Optional.empty();
        }
        String tag = reference.substring(tagSeparator + 1);
        int dot = tag.indexOf('.');
        if (dot <= 0 || dot == tag.length() - 1) {
            return Optional.empty();
        }
        int minorEnd = dot + 1;
        while (minorEnd < tag.length() && Character.isDigit(tag.charAt(minorEnd))) {
            minorEnd++;
        }
        if (minorEnd == dot + 1) {
            return Optional.empty();
        }
        try {
            int major = Integer.parseInt(tag.substring(0, dot));
            int minor = Integer.parseInt(tag.substring(dot + 1, minorEnd));
            return Optional.of(new MySqlVersion(major, minor));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private record MySqlVersion(int major, int minor) {
    }
}
