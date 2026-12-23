package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The PostgreSQL 16 container behind each cluster, set up as DSQL's database is. The data is
 * kept as RDS keeps an instance's (a Docker volume of its own, or a directory under the host
 * persistent path), so a cluster survives a restart of Floci when its storage does, and is removed
 * with the cluster under the same policy. The database trusts its connections, as ElastiCache's
 * backends do behind their proxy, so it is on DSQL's own backend network ({@link BackendNetworks}), which no
 * workload container joins: its port is published on the loopback address only, or, when Floci runs in Docker,
 * reached on that network, which Floci joins, without being published. Clients reach it through Floci's endpoint,
 * which authenticates every one with its IAM token. {@code floci.services.dsql.docker-network} puts it on another
 * network instead.
 */
@ApplicationScoped
public class DockerDsqlBackend implements DsqlBackend {

    private static final Logger LOG = Logger.getLogger(DockerDsqlBackend.class);
    private static final int PORT = 5432;
    /** The service whose backend network the database is on. */
    static final String SERVICE = "dsql";
    private static final String DATABASE = "postgres";
    private static final String SUPERUSER = "dbowner";
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(90);
    private static final String DATA_PATH = "/var/lib/postgresql/data";
    /** The Floci process run that created a cluster's database container; its data volume outlives runs. */
    static final String RUN_LABEL = FlociLabels.key("dsql.run");
    private static final String RUN_ID = UUID.randomUUID().toString();

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final BackendNetworks backendNetworks;

    @Inject
    public DockerDsqlBackend(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                             ContainerDetector containerDetector, EmulatorConfig config,
                             BackendNetworks backendNetworks) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.backendNetworks = backendNetworks;
        this.config = config;
    }

    /** Starts the cluster's database, waits until it answers, and sets it up as DSQL's database is. */
    @Override
    public DsqlDatabases.Backend start(DsqlCluster cluster) throws SQLException, IOException {
        String name = containerName(cluster);
        Optional<Integer> memoryMb = config.services().dsql().containerMemoryMb();
        Optional<Integer> cpuUnits = config.services().dsql().containerCpuUnits();
        ContainerStorageHelper.requirePositiveLimits("floci.services.dsql", memoryMb, cpuUnits);
        Map<String, String> labels = ContainerStorageHelper.resourceIdentityLabels(
                "dsql", cluster.getIdentifier(), cluster.getAccountId(), cluster.getRegion());
        // A stale container under the name goes only when this Floci created it, by its ID; a name held by
        // anything else fails the start and is kept.
        ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycleManager, name, true);
        Map<String, String> containerLabels = new LinkedHashMap<>(ContainerStorageHelper.ownedIdentityLabels(
                config, "dsql", cluster.getIdentifier(), cluster.getAccountId(), cluster.getRegion()));
        containerLabels.put(RUN_LABEL, RUN_ID);
        containerLabels.putAll(BackendNetworks.memberLabels(SERVICE));
        ContainerBuilder.Builder spec = containerBuilder.newContainer(config.services().dsql().image())
                .withName(name)
                .withEnv(List.of("POSTGRES_USER=" + SUPERUSER, "POSTGRES_DB=" + DATABASE, "POSTGRES_HOST_AUTH_METHOD=trust"))
                .withNetworkMode(backendNetworks.network(SERVICE, config.services().dsql().dockerNetwork()))
                .withLogRotation()
                .withLabels(containerLabels);
        ContainerStorageHelper.applyLimits(spec, memoryMb, cpuUnits);
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            lifecycleManager.ensureOwnedVolume(name, labels);
            spec.withNamedVolume(name, DATA_PATH);
        } else {
            String hostPath = ContainerStorageHelper.hostResourcePath(config, "dsql", cluster.getIdentifier()).toString();
            ContainerStorageHelper.ensureHostDir(containerDetector, hostPath);
            spec.withBind(hostPath, DATA_PATH);
        }
        if (containerDetector.isRunningInContainer()) {
            spec.withExposedPort(PORT);
        } else {
            spec.withLoopbackPortBinding(PORT, 0);
        }
        ContainerSpec built = spec.build();
        String containerId = lifecycleManager.create(built);
        try {
            ContainerLifecycleManager.EndpointInfo endpoint =
                    lifecycleManager.startCreated(containerId, built).getEndpoint(PORT);
            DsqlDatabases.Backend backend = new DsqlDatabases.Backend(endpoint.host(), endpoint.port(), DATABASE,
                    SUPERUSER, null, RoleNames.IDENTITY, BackendCredentials.TRUST);
            awaitReady(backend);
            bootstrap(backend);
            LOG.infov("DSQL cluster {0} serves from {1}:{2}", cluster.getIdentifier(), backend.host(),
                    String.valueOf(backend.port()));
            return backend;
        } catch (SQLException | RuntimeException e) {
            // A database that never served does not keep running: its cluster is FAILED, and deleting
            // the cluster removes its data.
            try {
                lifecycleManager.removeIfExistsStrict(containerId, true);
            } catch (RuntimeException removal) {
                e.addSuppressed(removal);
            }
            throw e;
        }
    }

    /**
     * Stops the cluster's database and, with {@code dropData}, removes its volume as Floci removes
     * a deleted resource's: always with in-memory storage, otherwise when
     * {@code prune-volumes-on-delete} is on. A host directory is left in place, as RDS leaves it.
     * Throws when Docker cannot remove either, so a deletion is not taken for done.
     */
    @Override
    public void stop(DsqlCluster cluster, boolean dropData) {
        String name = containerName(cluster);
        // Only a container this Floci created under the name goes, by its ID; anything else fails the stop.
        ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycleManager, name, true);
        if (dropData && ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeOwnedNamedVolumeStrict(config, lifecycleManager, name);
        }
    }

    @Override
    public List<String> rolesToDrop(DsqlCluster cluster) {
        return List.of();
    }

    @Override
    public boolean givesUpForReset(DsqlCluster cluster, boolean holds) {
        return lifecycleManager.givesUpForReset(containerName(cluster), holds);
    }

    private String containerName(DsqlCluster cluster) {
        return ContainerStorageHelper.dockerName(config, "dsql-" + cluster.getIdentifier());
    }

    /**
     * Waits up to 90 seconds, trying every 250 ms, until the container's PostgreSQL lets the
     * superuser in and answers {@code SELECT 1}. Any failure is tried again, a refused login
     * included: the container trusts its connections, so nothing about a login is configured
     * that waiting could not outlast.
     */
    private static void awaitReady(DsqlDatabases.Backend backend) throws SQLException {
        DsqlDatabases.awaitConnection(() -> answering(DsqlDatabases.superuser(backend)), READY_TIMEOUT,
                DsqlDatabases.READY_INTERVAL, false, "The database").close();
    }

    /** {@code connection} once it answers {@code SELECT 1}; closed, and the failure thrown, if not. */
    private static Connection answering(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            return connection;
        } catch (SQLException e) {
            try {
                connection.close();
            } catch (SQLException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    private static void bootstrap(DsqlDatabases.Backend backend) throws SQLException {
        String script = DsqlBootstrap.render(DATABASE, SUPERUSER, DsqlEndpoint.ADMIN, "", "", false);
        try (Connection connection = DsqlDatabases.superuser(backend); Statement statement = connection.createStatement()) {
            statement.execute(script);
        }
    }
}
