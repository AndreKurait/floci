package io.floci.aws.services.redshift.container;

import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.rds.container.PostgresDatabaseRestore;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class RedshiftContainerManager {

    private static final Logger LOG = Logger.getLogger(RedshiftContainerManager.class);
    private static final String DEFAULT_DATABASE = "dev";
    /** What the identifier of a Redshift Serverless workgroup's container starts with, unlike a cluster's. */
    public static final String SERVERLESS_PREFIX = "serverless_";
    static final int DEFAULT_MAX_CONNECTIONS = 500;
    static final int LARGE_CLUSTER_MAX_CONNECTIONS = 2000;
    private static final long READINESS_TIMEOUT_SECONDS = 60;
    private static final long READINESS_POLL_MILLIS = 200;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final RedshiftDbIdentityProvisioner identityProvisioner;
    private final EmulatorConfig config;
    private final long retryBackoffMillis;
    private final Map<String, RedshiftContainerHandle> containers = new ConcurrentHashMap<>();
    private final Map<String, String> adoptedContainers = new ConcurrentHashMap<>();
    /** The clusters and workgroups named to {@link #seeded}, as in {@link #containerKey}. */
    private final Set<String> seeded = ConcurrentHashMap.newKeySet();

    @Inject
    public RedshiftContainerManager(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerLogStreamer logStreamer,
                                    ContainerDetector containerDetector,
                                    RedshiftDbIdentityProvisioner identityProvisioner,
                                    EmulatorConfig config) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, identityProvisioner, config,
                RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    RedshiftContainerManager(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer,
                             ContainerDetector containerDetector,
                             RedshiftDbIdentityProvisioner identityProvisioner,
                             EmulatorConfig config, long retryBackoffMillis) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.identityProvisioner = identityProvisioner;
        this.config = config;
        this.retryBackoffMillis = retryBackoffMillis;
    }

    public RedshiftContainerHandle start(String accountId, String clusterIdentifier, String masterUsername, String masterPassword) {
        return start(accountId, clusterIdentifier, masterUsername, masterPassword, DEFAULT_DATABASE, null);
    }

    /** Starts the container with {@code databaseName} as its one database, instead of the default {@code dev}. */
    public RedshiftContainerHandle start(String accountId, String clusterIdentifier, String masterUsername,
                                         String masterPassword, String databaseName) {
        return start(accountId, clusterIdentifier, masterUsername, masterPassword, databaseName, null);
    }

    public RedshiftContainerHandle start(String accountId, String clusterIdentifier, String masterUsername,
                                         String masterPassword, String databaseName, String nodeType) {
        Optional<Integer> memoryMb = config.services().redshift().containerMemoryMb();
        Optional<Integer> cpuUnits = config.services().redshift().containerCpuUnits();
        requirePositiveLimit(memoryMb, "container-memory-mb");
        requirePositiveLimit(cpuUnits, "container-cpu-units");
        String image = config.services().redshift().imageVersion();
        String containerName = containerName(accountId, clusterIdentifier);
        if (isHeld(accountId, clusterIdentifier)) {
            stop(accountId, clusterIdentifier);
        }
        requireSeededGone(accountId, clusterIdentifier);
        // Only the current name: adoptOrStart does not look for legacy-named survivors. A name that another Floci's
        // container holds, or that of another state directory, fails the start, and the container is kept. So does one
        // from before owner labels: no record names it here, and it may be the only copy of another Floci's cluster.
        ContainerStorageHelper.removeStaleDataContainerStrict(config, lifecycleManager, containerName);

        String effectiveDb = (databaseName != null && !databaseName.isBlank()) ? databaseName : DEFAULT_DATABASE;
        List<String> envVars = List.of(
                "POSTGRES_USER=" + masterUsername,
                "POSTGRES_PASSWORD=" + masterPassword,
                "POSTGRES_DB=" + effectiveDb
        );

        int maxConnections = maxConnections(clusterIdentifier, nodeType);
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withEnv(envVars)
                .withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=" + maxConnections))
                .withDockerNetwork(config.services().redshift().dockerNetwork())
                .withLogRotation()
                .withPushedLogs()
                .withLabels(ContainerStorageHelper.ownedIdentityLabels(config, "redshift", clusterIdentifier, accountId, null));

        memoryMb.ifPresent(specBuilder::withMemoryMb);
        cpuUnits.ifPresent(specBuilder::withCpuUnits);

        int enginePort = 5432; // Default postgres port
        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withLoopbackPortBinding(enginePort, 0);
        } else {
            specBuilder.withExposedPort(enginePort);
        }

        ContainerSpec spec = specBuilder.build();
        ContainerInfo info = lifecycleManager.createAndStartEphemeral(spec);
        return initializeAndRegisterHandle(info, accountId, clusterIdentifier, masterUsername, containerName, enginePort,
                effectiveDb, true);
    }

    /**
     * Names a cluster or workgroup whose record is kept in memory but was read from the files of a state directory at
     * the start ({@code storage.memory.load-on-start}). The record ends with this run at the latest, and its container
     * has the only copy of the data. So it is stopped and kept whatever ends the record, and a Floci started on the
     * directory takes it over again.
     */
    public void seeded(String accountId, String clusterIdentifier) {
        seeded.add(containerKey(accountId, clusterIdentifier));
    }

    /** Fails while a {@link #seeded} container has the name. Once it is gone, what starts there is this run's own. */
    private void requireSeededGone(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        if (!seeded.contains(key)) {
            return;
        }
        String containerName = containerName(accountId, clusterIdentifier);
        if (lifecycleManager.flociCreatedContainerId(containerName, labels -> true).isPresent()) {
            throw new IllegalStateException("The name is taken by the container " + containerName + ", which has the"
                    + " data of the state directory that Floci read its records from when it started. A Floci started"
                    + " on that directory uses it again, so remove it (docker rm -f -v " + containerName + ") only to"
                    + " give up that data, or choose another name");
        }
        seeded.remove(key);
    }

    private static void requirePositiveLimit(Optional<Integer> limit, String property) {
        if (limit.isPresent() && limit.get() <= 0) {
            throw new IllegalArgumentException("floci.services.redshift." + property + " must be positive");
        }
    }

    /**
     * Starts a cluster's container the same way {@link #start}, except that a container
     * already running under this cluster's name (e.g. Floci's own process restarted but
     * Docker did not) is adopted instead of destroyed and recreated. The image's anonymous
     * volume is not reattached on recreation, so a blind recreate would discard the cluster's data;
     * adopting preserves it whenever the physical container survived. If no such container
     * exists (first start, or the container itself was removed), this falls back to
     * {@link #start}, and in that case the previous data is unrecoverable, matching this
     * project's decision not to provision reusable named volumes for Redshift containers.
     */
    public RedshiftContainerHandle adoptOrStart(String accountId, String clusterIdentifier, String masterUsername, String masterPassword) {
        return adoptOrStart(accountId, clusterIdentifier, masterUsername, masterPassword, DEFAULT_DATABASE, null);
    }

    /** As {@link #adoptOrStart(String, String, String, String)} for a container whose database is not {@code dev}. */
    public RedshiftContainerHandle adoptOrStart(String accountId, String clusterIdentifier, String masterUsername,
                                                String masterPassword, String databaseName) {
        return adoptOrStart(accountId, clusterIdentifier, masterUsername, masterPassword, databaseName, null);
    }

    public RedshiftContainerHandle adoptOrStart(String accountId, String clusterIdentifier, String masterUsername,
                                                String masterPassword, String databaseName, String nodeType) {
        String containerName = containerName(accountId, clusterIdentifier);
        // Only a container this Floci created is adopted; a name held by anything else fails and is kept.
        Optional<String> existing = ContainerStorageHelper.adoptableContainerId(config, lifecycleManager, containerName,
                "redshift");
        if (existing.isEmpty()) {
            LOG.warnv("No surviving container for cluster {0}; starting a fresh empty one: the previous"
                    + " contents are not recoverable (no reusable named volume backs Redshift containers)", clusterIdentifier);
            return start(accountId, clusterIdentifier, masterUsername, masterPassword, databaseName, nodeType);
        }

        return adoptExisting(accountId, clusterIdentifier, masterUsername, databaseName, existing.get(), true);
    }

    /** Stops PostgreSQL without removing its container or data volume. Docker failures propagate. */
    public void pause(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        RedshiftContainerHandle handle = containers.get(key);
        // With no registered container, only one this Floci created under the name is stopped, by its ID.
        String id = handle != null ? handle.getContainerId() : adoptedContainers.get(key);
        if (id == null) {
            id = ContainerStorageHelper.staleExactNameContainerId(config, lifecycleManager,
                    containerName(accountId, clusterIdentifier), "redshift").orElse(null);
        }
        if (id != null) {
            stopPostgres(id);
        }
        if (handle != null && handle.getLogStream() != null) {
            lifecycleManager.closeLogStreamAfterContainerStop(handle.getLogStream());
            handle.setLogStream(null);
        }
        containers.remove(key);
    }

    private void stopPostgres(String containerId) {
        try {
            lifecycleManager.getDockerClient().stopContainerCmd(containerId).withTimeout(30).exec();
        } catch (NotModifiedException alreadyStopped) {
            LOG.debugv("Redshift container {0} was already stopped", containerId);
        }
    }

    /** Resumes only the existing data-bearing container; never creates an empty replacement. */
    public RedshiftContainerHandle resume(String accountId, String clusterIdentifier,
                                           String masterUsername, String databaseName) {
        String existing = ContainerStorageHelper.adoptableContainerId(config, lifecycleManager,
                        containerName(accountId, clusterIdentifier), "redshift")
                .orElseThrow(() -> new AwsException("InvalidClusterState",
                        "The container of cluster " + clusterIdentifier + " no longer exists", 400));
        return adoptExisting(accountId, clusterIdentifier, masterUsername, databaseName, existing, false);
    }

    private RedshiftContainerHandle adoptExisting(String accountId, String clusterIdentifier,
                                                   String masterUsername, String databaseName, String existingId,
                                                   boolean bootstrap) {
        String containerName = containerName(accountId, clusterIdentifier);
        String effectiveDb = (databaseName != null && !databaseName.isBlank()) ? databaseName : DEFAULT_DATABASE;
        adoptedContainers.put(containerKey(accountId, clusterIdentifier), existingId);
        LOG.infov("Adopting existing container {0} for cluster {1} to avoid discarding its data",
                containerName, clusterIdentifier);
        int enginePort = 5432;
        ContainerInfo info = lifecycleManager.adopt(existingId, List.of(enginePort),
                containerBuilder.resolveDockerNetwork(config.services().redshift().dockerNetwork()));
        RedshiftContainerHandle handle = initializeAndRegisterHandle(info, accountId, clusterIdentifier, masterUsername,
                containerName, enginePort, effectiveDb, bootstrap);
        migrateDatePartFunctions(existingId, masterUsername, effectiveDb);
        takeBackCatalogPrivileges(existingId, clusterIdentifier, masterUsername, effectiveDb);
        return handle;
    }

    /** Before the proxy lets anybody in again. A cluster where it fails stays closed, and its container is kept. */
    private void takeBackCatalogPrivileges(String containerId, String clusterIdentifier, String username,
                                           String dbName) {
        String[] cmd = {"sh", "-c", CATALOG_PRIVILEGES_SCRIPT, "sh", userOrDefault(username), dbName};
        ContainerExec.Result result;
        try {
            result = execInContainer(containerId, cmd, 30);
        } catch (Exception e) {
            throw new IllegalStateException("Could not look at the catalog privileges of cluster " + clusterIdentifier,
                    e);
        }
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Could not take back the catalog privileges of cluster " + clusterIdentifier
                    + " (exit " + result.exitCode() + "): " + result.stderr());
        }
    }

    static int maxConnections(String clusterIdentifier, String nodeType) {
        return maxConnectionsForNodeType(nodeType);
    }

    static int maxConnectionsForNodeType(String nodeType) {
        if (nodeType == null || nodeType.isBlank()) {
            return DEFAULT_MAX_CONNECTIONS;
        }
        String normalized = nodeType.toLowerCase().trim();
        if (normalized.startsWith("ra3") || normalized.startsWith("rg")
                || normalized.endsWith("8xlarge") || normalized.endsWith("16xlarge")
                || normalized.equals("serverless")) {
            return LARGE_CLUSTER_MAX_CONNECTIONS;
        }
        return DEFAULT_MAX_CONNECTIONS;
    }

    private RedshiftContainerHandle initializeAndRegisterHandle(
            ContainerInfo info,
            String accountId,
            String clusterIdentifier,
            String masterUsername,
            String containerName,
            int enginePort,
            String databaseName, boolean bootstrap) {
        EndpointInfo endpoint = info.getEndpoint(enginePort);
        RedshiftContainerHandle handle = new RedshiftContainerHandle(
                info.containerId(), clusterIdentifier, endpoint.host(), endpoint.port());

        try {
            Closeable stream = logStreamer.attachPolled(
                    info.containerId(),
                    "/floci/redshift",
                    clusterIdentifier,
                    config.defaultRegion(),
                    "redshift:" + clusterIdentifier);
            handle.setLogStream(stream);
        } catch (Exception e) {
            LOG.warnv("Failed to stream logs for {0}", containerName);
        }

        try {
            waitForReady(containerName, info.containerId(), masterUsername, databaseName);
            if (bootstrap) {
                bootstrapCatalog(info.containerId(), masterUsername, databaseName);
            }
        } catch (RuntimeException e) {
            containers.put(containerKey(accountId, clusterIdentifier), handle);
            throw e;
        }
        containers.put(containerKey(accountId, clusterIdentifier), handle);
        return handle;
    }

    /** Removes a cluster's container with its data, or only stops the one of a {@link #seeded} cluster. */
    public void stop(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        RedshiftContainerHandle handle = containers.get(key);
        String adoptedId = adoptedContainers.get(key);
        String containerId = handle == null ? adoptedId : handle.getContainerId();
        if (handle != null) {
            lifecycleManager.readLogBeforeRemoval(handle.getLogStream());
        }
        if (containerId == null) {
            // Nothing registered or adopted: only a container this Floci created under the name goes, by its ID, and
            // another's is left alone.
            containerId = ContainerStorageHelper.ownExactNameContainerId(config, lifecycleManager,
                    containerName(accountId, clusterIdentifier), "redshift").orElse(null);
        }
        if (containerId != null && seeded.contains(key)) {
            try {
                stopPostgres(containerId);
                LOG.infov("Stopped Redshift container {0} and kept it: it has the data of the state directory that"
                        + " Floci read its record from. Remove it yourself if that directory is gone: docker rm -v {0}",
                        containerName(accountId, clusterIdentifier));
            } catch (NotFoundException removedByHand) {
                LOG.debugv("Redshift container {0} is gone, so there is nothing to keep", containerId);
            }
        } else if (containerId != null) {
            lifecycleManager.removeIfExistsStrict(containerId, true);
        }
        releaseHandle(key, handle);
        if (containerId != null && containerId.equals(adoptedId)) {
            adoptedContainers.remove(key, adoptedId);
        }
    }

    /**
     * As {@link #stop}, but gives up a container not held here as {@link ContainerLifecycleManager#givesUpForReset}
     * says. A later cluster of the same name removes such a container before it starts its own.
     */
    public void stopForReset(String accountId, String clusterIdentifier) {
        if (!lifecycleManager.givesUpForReset(containerName(accountId, clusterIdentifier),
                isHeld(accountId, clusterIdentifier))) {
            stop(accountId, clusterIdentifier);
        }
    }

    private boolean isHeld(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        return containers.containsKey(key) || adoptedContainers.containsKey(key);
    }

    /**
     * Rolls back startup without destroying a container that survived an earlier process. With nothing held here, a
     * container under the name is one that the start has refused or could not look at, and it stays: a start removes
     * the one it could not finish itself.
     */
    public void rollbackStartup(String accountId, String clusterIdentifier) {
        if (!isHeld(accountId, clusterIdentifier)) {
            return;
        }
        String key = containerKey(accountId, clusterIdentifier);
        String adoptedId = adoptedContainers.get(key);
        if (adoptedId == null) {
            stop(accountId, clusterIdentifier);
            return;
        }
        RedshiftContainerHandle handle = containers.get(key);
        if (handle != null && adoptedId.equals(handle.getContainerId())) {
            releaseHandle(key, handle);
        }
    }

    private void releaseHandle(String key, RedshiftContainerHandle handle) {
        if (handle != null) {
            Closeable stream = handle.getLogStream();
            if (stream != null) {
                try {
                    stream.close();
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to close logs for Redshift container " + handle.getContainerId(), e);
                }
            }
            containers.remove(key, handle);
        }
    }

    public Optional<RedshiftContainerHandle> getContainer(String accountId, String clusterIdentifier) {
        return Optional.ofNullable(containers.get(containerKey(accountId, clusterIdentifier)));
    }

    /** Whether the cluster's container is there, running or not. Fails while Docker does not say. */
    public boolean hasContainer(String accountId, String clusterIdentifier) {
        String container = getContainer(accountId, clusterIdentifier).map(RedshiftContainerHandle::getContainerId)
                .orElseGet(() -> containerName(accountId, clusterIdentifier));
        return ContainerStorageHelper.recordedContainerId(config, lifecycleManager, container, "redshift").isPresent();
    }

    /** The accounts with a container held here, a cluster's or a workgroup's. */
    public Set<String> accountIds() {
        return Stream.concat(containers.keySet().stream(), adoptedContainers.keySet().stream())
                .map(key -> key.substring(0, key.indexOf('/')))
                .collect(Collectors.toSet());
    }

    /** The account's clusters whose container is held here, including one that could not be removed. */
    public Set<String> clusterIdentifiers(String accountId) {
        String prefix = containerKey(accountId, "");
        return Stream.concat(containers.keySet().stream(), adoptedContainers.keySet().stream())
                .filter(key -> key.startsWith(prefix))
                .map(key -> key.substring(prefix.length()))
                .collect(Collectors.toSet());
    }

    /** Distinguishes clusters that share an identifier across accounts, e.g. for the in-memory map key and Docker container name. */
    private static String containerKey(String accountId, String clusterIdentifier) {
        return accountId + "/" + clusterIdentifier;
    }

    private String containerName(String accountId, String clusterIdentifier) {
        return ContainerStorageHelper.dockerName(config, "redshift-" + accountId + "-" + clusterIdentifier);
    }

    private RedshiftContainerHandle requireHandle(String accountId, String clusterIdentifier) {
        RedshiftContainerHandle handle = containers.get(containerKey(accountId, clusterIdentifier));
        if (handle == null) {
            throw new AwsException("ClusterNotFound", "Cluster container for " + clusterIdentifier + " not found", 404);
        }
        return handle;
    }

    private static String userOrDefault(String username) {
        return (username != null && !username.isBlank()) ? username : "postgres";
    }

    private static String databaseOrDefault(String dbname) {
        return (dbname != null && !dbname.isBlank()) ? dbname : DEFAULT_DATABASE;
    }

    /**
     * Gives {@code PUBLIC} the rights initdb gave it on PostgreSQL's own tables and views, and no others: some of them
     * hold password hashes. An earlier version had granted all of them, and the dump of a database that had such a
     * grant brings it back. A {@code REVOKE} on a table takes those on its columns with it.
     */
    static final String CATALOG_PRIVILEGES_SQL = """
            DO $floci$
            DECLARE
                granted record;
                readable name;
            BEGIN
                PERFORM pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true);
                FOR granted IN SELECT c.oid, c.oid::regclass AS name FROM pg_class c
                        WHERE c.relnamespace = 'pg_catalog'::regnamespace AND c.oid < 16384
                            AND EXISTS (SELECT FROM aclexplode(c.relacl) a
                                WHERE a.grantee = 0 AND a.privilege_type = 'SELECT')
                            AND NOT EXISTS (SELECT FROM pg_init_privs i, aclexplode(i.initprivs) a
                                WHERE i.classoid = 'pg_class'::regclass AND i.objoid = c.oid AND i.objsubid = 0
                                    AND a.grantee = 0 AND a.privilege_type = 'SELECT') LOOP
                    EXECUTE format('REVOKE SELECT ON %s FROM PUBLIC', granted.name);
                    FOR readable IN SELECT t.attname FROM pg_init_privs i
                            JOIN pg_attribute t ON t.attrelid = i.objoid AND t.attnum = i.objsubid,
                            aclexplode(i.initprivs) a
                            WHERE i.classoid = 'pg_class'::regclass AND i.objoid = granted.oid
                                AND a.grantee = 0 AND a.privilege_type = 'SELECT' LOOP
                        EXECUTE format('GRANT SELECT (%I) ON %s TO PUBLIC', readable, granted.name);
                    END LOOP;
                END LOOP;
            END
            $floci$;
            """;

    static final String CATALOG_PRIVILEGES_SCRIPT = inEveryDatabase(CATALOG_PRIVILEGES_SQL);

    /**
     * Runs {@code sql} in every database of a container that may be an earlier version's, those users made too: each
     * has catalog rights and functions of its own. One that is closed to connections is left for the next time. The
     * names are NUL-delimited, and libpq takes one from its variable as it is.
     */
    static String inEveryDatabase(String sql) {
        return """
            set -e
            DATABASE_SQL=$(cat <<'SQL'
            """ + sql + """

            SQL
            )
            export DATABASE_SQL
            psql -h 127.0.0.1 -X -A -t -0 -z -v ON_ERROR_STOP=1 -U "$1" -d "$2" \
              -o /tmp/catalog-databases \
              -c "SELECT datname FROM pg_catalog.pg_database WHERE datallowconn AND datconnlimit <> -2"
            xargs -0 -n 1 sh -c '
              PGDATABASE="$1" psql -h 127.0.0.1 -X -q -v ON_ERROR_STOP=1 -U "$0" -c "$DATABASE_SQL" \
                || { echo "in database $1" >&2; exit 1; }
              ' "$1" < /tmp/catalog-databases
            """;
    }

    /** Schema {@code bootstrap-catalog.sql} owns; the catalog views read it, so snapshots leave it alone. */
    public static final String BOOTSTRAP_SCHEMA = "floci_internal";

    public void takeSnapshot(String accountId, String clusterIdentifier, String username, String dbname, Path outputFile) {
        takeSnapshot(accountId, clusterIdentifier, username, dbname, outputFile, false);
    }

    /** Prints the users in base64, for their names and comments may be in any encoding. */
    private static final String DUMP_ROLES_SCRIPT =
            "set -e; roles=$(pg_dumpall -U \"$1\" -l \"$2\" --roles-only); printf %s \"$roles\" | base64";

    /**
     * Dumps the database with pg_dump, and the users with their own passwords and lasting groups. With
     * {@code skipBootstrapSchema} the {@link #BOOTSTRAP_SCHEMA} is left out, which a dump meant to be replayed into a
     * live, already bootstrapped container needs.
     */
    public void takeSnapshot(String accountId, String clusterIdentifier, String username, String dbname,
                             Path outputFile, boolean skipBootstrapSchema) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);

        String effectiveUser = userOrDefault(username);
        String effectiveDb = databaseOrDefault(dbname);

        String[] cmd = skipBootstrapSchema
                ? new String[]{"pg_dump", "-U", effectiveUser, "--exclude-schema=" + BOOTSTRAP_SCHEMA, effectiveDb,
                        "-f", "/tmp/dump.sql"}
                : new String[]{"pg_dump", "-U", effectiveUser, effectiveDb, "-f", "/tmp/dump.sql"};
        try {
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd, SCRIPT_EXEC_SECONDS);
            if (result.exitCode() != 0) {
                LOG.warnv("pg_dump failed for cluster {0} (exit {1}): {2}", clusterIdentifier, result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", "Failed to create snapshot for cluster " + clusterIdentifier + ": " + result.stderr(), 500);
            }

            // After the dump, or it could name a user of whom nobody would know more.
            String line = DumpedRoles.line(bytesAsText(effectiveUser),
                    dumpRoles(accountId, clusterIdentifier, handle, effectiveUser, effectiveDb));

            try (InputStream in = lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(handle.getContainerId(), "/tmp/dump.sql").exec();
                TarArchiveInputStream tar = new TarArchiveInputStream(in);
                OutputStream out = dumpFile(outputFile)) {
                tar.getNextTarEntry();
                out.write(line.getBytes(StandardCharsets.US_ASCII));
                tar.transferTo(out);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error executing pg_dump for cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to execute pg_dump for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
        }
    }

    /** Readable to its owner alone from before its first byte on, for a dump has the password hashes of the users. */
    private static OutputStream dumpFile(Path file) throws IOException {
        if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return Files.newOutputStream(file);
        }
        Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
        if (Files.exists(file)) {
            try {
                Files.setPosixFilePermissions(file, ownerOnly);
            } catch (IOException e) {
                LOG.warnv(e, "Could not make the snapshot dump {0} readable to its owner alone", file);
            }
        }
        return Channels.newOutputStream(Files.newByteChannel(file, Set.of(StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING),
                PosixFilePermissions.asFileAttribute(ownerOnly)));
    }

    private String dumpRoles(String accountId, String clusterIdentifier, RedshiftContainerHandle handle, String user,
                             String database) {
        try (RedshiftDbIdentityProvisioner.TemporaryAccess temporary =
                     identityProvisioner.temporaryAccess(accountId + ":" + clusterIdentifier)) {
            ContainerExec.Result roles = execInContainer(handle.getContainerId(),
                    new String[]{"sh", "-c", DUMP_ROLES_SCRIPT, "sh", user, database}, SCRIPT_EXEC_SECONDS);
            if (roles.exitCode() != 0) {
                LOG.warnv("pg_dumpall failed for cluster {0} (exit {1}): {2}", clusterIdentifier, roles.exitCode(),
                        roles.stderr());
                throw new AwsException("InternalFailure", "Failed to create snapshot for cluster " + clusterIdentifier
                        + ": " + roles.stderr(), 500);
            }
            return DumpedRoles.lasting(new String(Base64.getMimeDecoder().decode(roles.stdout()),
                    StandardCharsets.ISO_8859_1), temporary);
        }
    }

    public void takeSnapshot(String accountId, String clusterIdentifier, String username, Path outputFile) {
        takeSnapshot(accountId, clusterIdentifier, username, "dev", outputFile);
    }

    public void alterUserPassword(String accountId, String clusterIdentifier, String username, String newPassword) {
        alterUserPassword(accountId, clusterIdentifier, username, newPassword, DEFAULT_DATABASE);
    }

    /** As the four-argument form, connecting to {@code databaseName} instead of {@code dev}. */
    public void alterUserPassword(String accountId, String clusterIdentifier, String username, String newPassword,
                                  String databaseName) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String effectiveUser = userOrDefault(username);
        // Validate effectiveUser against safe SQL identifier pattern to prevent SQL injection.
        // psql runs every ;-separated statement of the script it reads, so a username like
        // "postgres; DROP TABLE ..." would run its own.
        if (!effectiveUser.matches("^[A-Za-z_][A-Za-z0-9_]*$")) {
            throw new AwsException("InvalidParameterValue", "Username must be a valid SQL identifier", 400);
        }
        // AWS ModifyCluster rejects ', ", \, / and @ in MasterUserPassword and enforces an
        // 8-64 length plus at least one uppercase, one lowercase and one digit, and we enforce
        // the same set for parity. The single-quote rejection is doubly load-bearing: the
        // password is spliced into a SQL literal here, so ' would also break that
        // literal, but it is AWS-correct regardless, so do not "fix" it away by escaping.
        if (newPassword != null) {
            for (char forbidden : new char[]{'\'', '"', '\\', '/', '@'}) {
                if (newPassword.indexOf(forbidden) >= 0) {
                    throw new AwsException("InvalidParameterValue",
                            "MasterUserPassword must not contain ', \", \\, / or @", 400);
                }
            }
            if (newPassword.length() < 8 || newPassword.length() > 64) {
                throw new AwsException("InvalidParameterValue",
                        "MasterUserPassword must be between 8 and 64 characters in length", 400);
            }
            if (!newPassword.matches(".*[A-Z].*") || !newPassword.matches(".*[a-z].*")
                    || !newPassword.matches(".*[0-9].*")) {
                throw new AwsException("InvalidParameterValue",
                        "MasterUserPassword must contain at least one uppercase letter, one lowercase letter and one number", 400);
            }
        }
        // The statement reaches psql through the exec's environment, which Docker does not record,
        // unlike the exec's command line.
        String sql = "ALTER USER " + effectiveUser + " PASSWORD '" + newPassword + "';";
        String[] cmd = ExecInput.command("psql", "-X", "-q", "-v", "ON_ERROR_STOP=1",
                "-U", effectiveUser, "-d", databaseName, "-f", "-");
        try {
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd,
                    List.of(ExecInput.environment(sql)), 15);
            if (result.exitCode() != 0) {
                // Deliberately omit result.stderr() from the log and the exception: psql echoes
                // the failing ALTER USER statement, which contains the password literal.
                LOG.warnv("ALTER USER command failed for cluster {0} (exit {1})", clusterIdentifier, result.exitCode());
                throw new AwsException("InternalFailure", "Failed to change master password for cluster " + clusterIdentifier, 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error changing master password for cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to change master password for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
        }
    }

    public void createSnapshot(String accountId, Cluster cluster, Path outputFile) {
        if (cluster == null) {
            throw new AwsException("InvalidParameterValue", "Cluster cannot be null", 400);
        }
        takeSnapshot(accountId, cluster.getClusterIdentifier(), cluster.getMasterUsername(), "dev", outputFile);
    }

    /**
     * Replays the dump of a cluster into this one, which is new and has the same master user. Its users come with it,
     * and nobody but the master user may connect to the database before all of it is there.
     */
    public void restoreSnapshot(String accountId, String clusterIdentifier, String username, String dbname, Path sqlDumpFile) {
        requireHandle(accountId, clusterIdentifier);
        if (sqlDumpFile == null || !Files.exists(sqlDumpFile)) {
            LOG.infov("Empty snapshot dump for cluster {0}, skipping restore", clusterIdentifier);
            return;
        }
        String superuser = userOrDefault(username);
        String database = databaseOrDefault(dbname);
        Contents contents;
        try {
            contents = contents(superuser, database, Map.of(), true, sqlDumpFile, superuser);
        } catch (IOException | IllegalArgumentException e) {
            throw new AwsException("InternalFailure", "Failed to restore snapshot for cluster " + clusterIdentifier
                    + ": " + e.getMessage(), 500);
        }
        replay(accountId, clusterIdentifier, superuser, database, contents);
    }

    /** The script that brings a dump into one backend. */
    public record Contents(byte[] script) {}

    /**
     * Reads a dump for a backend that is in use, so nobody takes away what the backend has before it is known that the
     * dump can be read.
     *
     * @param dumpedBy the superuser of the backend that an earlier version's dump is from, null where nobody knows him:
     *                 what was his then belongs to a user of his name without a password
     */
    public Contents readContents(String accountId, String clusterIdentifier, String username, String dbname,
                                 Path sqlDumpFile, String dumpedBy) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String superuser = userOrDefault(username);
        String database = databaseOrDefault(dbname);
        try {
            ContainerExec.Result roles = execInContainer(handle.getContainerId(), new String[]{"psql", "-X", "-q", "-A",
                    "-t", "-v", "ON_ERROR_STOP=1", "-U", superuser, "-d", database, "-c", OTHER_ROLES_SQL}, 30);
            if (roles.exitCode() != 0) {
                throw new AwsException("InternalFailure", "Failed to read the users of " + clusterIdentifier + ": "
                        + roles.stderr(), 500);
            }
            return contents(superuser, database, otherRoles(roles.stdout()), false, sqlDumpFile, dumpedBy);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalFailure", "Failed to read the snapshot for " + clusterIdentifier + ": "
                    + e.getMessage(), 500);
        }
    }

    /** In hexadecimal digits, for a name may hold anything. */
    private static final String OTHER_ROLES_SQL = "SELECT encode(rolname::text::bytea, 'hex'), rolsuper FROM pg_roles"
            + " WHERE oid <> 10";

    private static Map<String, Boolean> otherRoles(String output) {
        return output.lines().filter(line -> !line.isBlank()).map(line -> line.split("\\|")).collect(Collectors.toMap(
                role -> new String(HexFormat.of().parseHex(role[0]), StandardCharsets.ISO_8859_1),
                role -> role[1].equals("t")));
    }

    private static Contents contents(String superuser, String database, Map<String, Boolean> others, boolean isNew,
                                     Path sqlDumpFile, String dumpedBy) throws IOException {
        DumpedRoles dumped = DumpedRoles.of(Files.readString(sqlDumpFile, StandardCharsets.ISO_8859_1),
                dumpedBy == null ? null : bytesAsText(dumpedBy));
        return new Contents(PostgresDatabaseRestore.script(
                new PostgresDatabaseRestore.Source(dumped.dump(), dumped.roles(), dumped.superuser()),
                new PostgresDatabaseRestore.Target(bytesAsText(database), bytesAsText(superuser), others, isNew,
                        BOOTSTRAP_SCHEMA, CATALOG_PRIVILEGES_SQL)));
    }

    /**
     * Brings {@code contents} into the backend they were read for, after {@link #resetUserSchemas}. The users it has
     * keep their passwords and groups, those it has not come with the contents, and all open sessions of the database
     * end.
     *
     * @return the OIDs of the roles that came
     */
    public List<Long> replaceData(String accountId, String clusterIdentifier, String username, String dbname,
                                  Contents contents) {
        return replay(accountId, clusterIdentifier, userOrDefault(username), databaseOrDefault(dbname), contents);
    }

    private List<Long> replay(String accountId, String clusterIdentifier, String username, String dbname,
                              Contents contents) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        try {
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), handle.getContainerId(), "/tmp",
                    "restore.sql", contents.script(), 0600, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS,
                    retryBackoffMillis);
            ContainerExec.Result result = runScript(handle.getContainerId(), username, dbname, "/tmp/restore.sql",
                    RESTORE_ENVIRONMENT);
            if (result.timedOut() || result.exitCode() != 0) {
                String reason = result.timedOut() || result.exitCode() == 137
                        ? "it ran longer than " + SCRIPT_PSQL_SECONDS + " seconds" : result.stderr();
                LOG.warnv("psql restore failed for cluster {0} (exit {1}): {2}", clusterIdentifier,
                        result.exitCode(), reason);
                throw new AwsException("InternalFailure", "Failed to restore snapshot for cluster "
                        + clusterIdentifier + ": " + reason, 500);
            }
            if (!result.stderr().isBlank()) {
                LOG.warnv("Restored a snapshot into cluster {0}: {1}", clusterIdentifier, result.stderr().strip());
            }
            return result.stdout().lines().filter(line -> !line.isBlank()).map(Long::valueOf).toList();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error restoring snapshot for cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to restore snapshot for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
        }
    }

    /** One character for each byte, as a dump is read whose databases may have any encoding. */
    private static String bytesAsText(String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    /** psql hands it on to the connections of users, who may not set what only a superuser may. */
    private static final String RESTORE_ENVIRONMENT = "PGOPTIONS=" + PostgresSuperuserSession.OPTIONS_BUT_SEARCH_PATH;

    /** How long a script may run before psql is killed; the exec timeout leaves it room to finish. */
    static final int SCRIPT_PSQL_SECONDS = 600;
    private static final int SCRIPT_EXEC_SECONDS = SCRIPT_PSQL_SECONDS + 30;

    /**
     * Runs a script in one psql and removes it from the container once psql has ended, whichever way it ended. psql is
     * killed by {@code timeout} on its own deadline, so a script that is too slow does not run on after the caller has
     * reported a failure.
     */
    private ContainerExec.Result runScript(String containerId, String username, String dbname, String script,
                                           String environment) {
        String[] cmd = {"sh", "-c", "timeout -s KILL " + SCRIPT_PSQL_SECONDS
                + " psql -X -q -U \"$1\" -d \"$2\" -v ON_ERROR_STOP=1 -f \"$3\"; status=$?; rm -f \"$3\"; exit $status",
                "sh", username, dbname, script};
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, List.of(environment),
                SCRIPT_EXEC_SECONDS);
    }

    /** Replays a table restore script in one psql run. One that is too slow ends before it commits. */
    public void runTableRestoreScript(String accountId, String clusterIdentifier, String username, String dbname,
                                      Path script) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String fileName = script.getFileName().toString();
        try {
            RetryingTarCopier.copyHostResource(lifecycleManager.getDockerClient(), handle.getContainerId(),
                    "/tmp", script.toString(), RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, retryBackoffMillis);
            ContainerExec.Result result = runScript(handle.getContainerId(), userOrDefault(username),
                    databaseOrDefault(dbname), "/tmp/" + fileName,
                    PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS);
            if (result.timedOut() || result.exitCode() == 137) {
                throw new AwsException("InternalFailure", "ERROR:  the restore ran longer than "
                        + SCRIPT_PSQL_SECONDS + " seconds and was stopped", 500);
            }
            if (result.exitCode() != 0) {
                LOG.warnv("Table restore failed in cluster {0} (exit {1}): {2}", clusterIdentifier,
                        result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", result.stderr(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error restoring a table in cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to restore a table in cluster " + clusterIdentifier + ": "
                    + e.getMessage(), 500);
        }
    }

    /**
     * What a restore that failed, or that Floci was stopped in, has left behind goes too: see
     * {@link PostgresDatabaseRestore#cleanUpSql}. An event trigger could keep the rest from going, and its function
     * goes anyway. {@code public} is as initdb makes it, since a dump tells of its rights only where they differ.
     */
    static String dropUserSchemasSql(List<Long> roles) {
        return DROP_USER_SCHEMAS_SQL + PostgresDatabaseRestore.cleanUpSql(roles) + "COMMIT;";
    }

    private static final String DROP_USER_SCHEMAS_SQL = """
            BEGIN;
            DO $floci$
            DECLARE
                dropped name;
            BEGIN
                PERFORM pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', false);
                PERFORM pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database()
                    AND pid <> pg_backend_pid() AND backend_type = 'client backend';
                FOR dropped IN SELECT evtname FROM pg_event_trigger LOOP
                    EXECUTE format('DROP EVENT TRIGGER %I', dropped);
                END LOOP;
                PERFORM lo_unlink(oid) FROM pg_largeobject_metadata;
                FOR dropped IN SELECT nspname FROM pg_namespace WHERE nspname <> 'information_schema'
                        AND nspname <> '@BOOTSTRAP@' AND nspname !~ '^pg_'
                        AND NOT (nspname ~ '^floci_[0-9a-f]{16}_roles$' AND nspowner = 10) LOOP
                    EXECUTE format('DROP SCHEMA %I CASCADE', dropped);
                END LOOP;
                IF current_setting('server_version_num')::int >= 150000 THEN
                    CREATE SCHEMA public AUTHORIZATION pg_database_owner;
                    GRANT USAGE ON SCHEMA public TO PUBLIC;
                ELSE
                    CREATE SCHEMA public;
                    GRANT ALL ON SCHEMA public TO PUBLIC;
                END IF;
                COMMENT ON SCHEMA public IS 'standard public schema';
            END
            $floci$;
            """.replace("@BOOTSTRAP@", BOOTSTRAP_SCHEMA);

    /**
     * Ends all open sessions of the database, drops every large object and every user schema except the bootstrap
     * one, and recreates an empty {@code public} one, so a following {@link #replaceData} replays into a clean
     * database rather than appending to what is already there.
     *
     * @param roles the OIDs of the roles that go too, those that a restore has brought which did not hold
     */
    public void resetUserSchemas(String accountId, String clusterIdentifier, String username, String dbname,
                                 List<Long> roles) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String effectiveUser = userOrDefault(username);
        String effectiveDb = databaseOrDefault(dbname);
        String[] cmd = new String[]{"psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-U", effectiveUser, "-d",
                effectiveDb, "-c", dropUserSchemasSql(roles)};
        try {
            ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(),
                    handle.getContainerId(), cmd, List.of(PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS), 60);
            if (result.exitCode() != 0) {
                LOG.warnv("Schema reset failed for cluster {0} (exit {1}): {2}", clusterIdentifier,
                        result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", "Failed to reset the database of " + clusterIdentifier
                        + ": " + result.stderr(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error resetting the database of cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to reset the database of " + clusterIdentifier
                    + ": " + e.getMessage(), 500);
        }
    }

    public void restoreSnapshot(String accountId, String clusterIdentifier, String username, Path sqlDumpFile) {
        restoreSnapshot(accountId, clusterIdentifier, username, "dev", sqlDumpFile);
    }

    public void restoreSnapshot(String accountId, Cluster cluster, Path sqlDumpFile) {
        if (cluster == null) {
            throw new AwsException("InvalidParameterValue", "Cluster cannot be null", 400);
        }
        restoreSnapshot(accountId, cluster.getClusterIdentifier(), cluster.getMasterUsername(), "dev", sqlDumpFile);
    }

    private ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        return execInContainer(containerId, cmd, List.of(), timeoutSeconds);
    }

    /** Runs {@code cmd}, a PostgreSQL client or a script of them, with {@link PostgresSuperuserSession#ENVIRONMENT}. */
    private ContainerExec.Result execInContainer(String containerId, String[] cmd, List<String> env,
                                                 int timeoutSeconds) {
        List<String> environment = new ArrayList<>(env);
        environment.add(PostgresSuperuserSession.ENVIRONMENT);
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, environment, timeoutSeconds);
    }

    private void waitForReady(String containerName, String containerId, String username, String dbName) {
        String effectiveUser = userOrDefault(username);
        String[] cmd = {
                "psql",
                "-h", "127.0.0.1",
                "-v", "ON_ERROR_STOP=1",
                "-U", effectiveUser,
                "-d", dbName,
                "-c", "SELECT 1"
        };
        execUntilSuccess(containerName, containerId, cmd, "PostgreSQL readiness check");
    }

    private void execUntilSuccess(String containerName, String containerId, String[] cmd, String description) {
        String lastOutput = "";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READINESS_TIMEOUT_SECONDS);
        do {
            try {
                ContainerExec.Result result = execInContainer(containerId, cmd, 5);
                lastOutput = result.stderr();
                if (result.exitCode() == 0) {
                    LOG.infov("Initialized {0} in Redshift container {1}", description, containerName);
                    return;
                }
            } catch (Exception e) {
                lastOutput = e.getMessage();
            }
            try {
                TimeUnit.MILLISECONDS.sleep(READINESS_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted initializing " + description + " in " + containerName, e);
            }
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Timed out initializing " + description + " in " + containerName + ": " + lastOutput);
    }

    /**
     * Bootstraps Redshift catalog and system views in the dev database so BI
     * and migration tooling can inspect metadata without relation-does-not-exist errors.
     */
    void bootstrapCatalog(String containerId, String username, String dbName) {
        String effectiveUser = userOrDefault(username);
        String effectiveDb = (dbName != null && !dbName.isBlank()) ? dbName : "dev";
        try (InputStream in = getClass().getResourceAsStream("/redshift/bootstrap-catalog.sql")) {
            if (in == null) {
                LOG.warnv("Redshift bootstrap-catalog.sql not found on classpath; skipping catalog seed for container {0}", containerId);
                return;
            }
            byte[] sqlBytes = in.readAllBytes();
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, "/tmp",
                    "bootstrap-catalog.sql", sqlBytes, 0644,
                    RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, retryBackoffMillis);

            List<String> targetDbs = effectiveDb.equals("template1")
                    ? List.of("template1")
                    : List.of("template1", effectiveDb);
            for (String db : targetDbs) {
                String[] cmd = new String[]{
                        "psql",
                        "-h", "127.0.0.1",
                        "-v", "ON_ERROR_STOP=1",
                        "-U", effectiveUser,
                        "-d", db,
                        "-f", "/tmp/bootstrap-catalog.sql"
                };
                ContainerExec.Result result = execInContainer(containerId, cmd, 30);
                if (result.exitCode() != 0) {
                    LOG.warnv("Redshift catalog bootstrap for {0} exited with code {1}: {2}", db, result.exitCode(), result.stderr());
                } else {
                    LOG.infov("Redshift catalog views bootstrapped successfully for {0} in container {1}", db, containerId);
                }
            }
        } catch (Exception e) {
            LOG.warnv(e, "Error bootstrapping Redshift catalog views for container {0}", containerId);
        }
    }

    private static final String PGDATE_PART_START = "-- floci:pgdate_part-start";
    private static final String PGDATE_PART_END = "-- floci:pgdate_part-end";

    static String datePartMigrationSql() {
        try (InputStream in = RedshiftContainerManager.class.getResourceAsStream("/redshift/bootstrap-catalog.sql")) {
            if (in == null) {
                return "";
            }
            String full = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int start = full.indexOf(PGDATE_PART_START);
            int end = full.indexOf(PGDATE_PART_END);
            if (start < 0 || end <= start) {
                return "";
            }
            String body = full.substring(start + PGDATE_PART_START.length(), end).strip();
            return "CREATE SCHEMA IF NOT EXISTS floci_internal;\n"
                    + "GRANT USAGE ON SCHEMA floci_internal TO PUBLIC;\n"
                    + body;
        } catch (IOException e) {
            LOG.warnv(e, "Failed to read pgdate_part migration SQL from bootstrap-catalog.sql");
            return "";
        }
    }

    /**
     * Gives every database of a container that may be an earlier version's {@code pgdate_part}, which the proxy calls
     * for {@code DATE_PART}, and its helpers. A cluster where that fails comes up without them, with a warning.
     */
    void migrateDatePartFunctions(String containerId, String username, String dbName) {
        String migrationSql = datePartMigrationSql();
        if (migrationSql.isEmpty()) {
            return;
        }
        String[] cmd = {"sh", "-c", inEveryDatabase(migrationSql), "sh", userOrDefault(username),
                databaseOrDefault(dbName)};
        try {
            ContainerExec.Result result = execInContainer(containerId, cmd, 30);
            if (result.exitCode() != 0) {
                LOG.warnv("pgdate_part migration in container {0} exited with code {1}: {2}", containerId,
                        result.exitCode(), result.stderr());
            }
        } catch (Exception e) {
            LOG.warnv(e, "Error migrating pgdate_part functions in container {0}", containerId);
        }
    }

}
