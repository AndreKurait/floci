package io.floci.aws.services.dsql;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.dsql.dataplane.DsqlDatabases;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.TestDockerClients;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A throwaway PostgreSQL 16 in Docker for integration tests, normally bound to a free port
 * on 127.0.0.1, whose superuser is {@code postgres}. The explicit pinned-image fixture uses its caller's
 * network address without publishing a port. {@link #close()} removes the container and
 * always closes the Docker client. The container carries this run's
 * {@link SidecarContainersProfile#namespace() sidecar namespace}, so the next run on the host
 * removes it when this one is killed before it could.
 */
public final class ExternalPostgresServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ExternalPostgresServer.class);

    public static final String IMAGE = "postgres:16-alpine";
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);

    private final DockerClient dockerClient;
    private final String containerId;
    private final String host;
    private final int port;
    private final String password;

    private ExternalPostgresServer(DockerClient dockerClient, String containerId, String host, int port, String password) {
        this.dockerClient = dockerClient;
        this.containerId = containerId;
        this.host = host;
        this.port = port;
        this.password = password;
    }

    /**
     * The superuser {@code postgres} of a test server, by default on 127.0.0.1, for the SQL a test runs on it
     * directly, outside Floci.
     */
    public record Superuser(String host, int port, String password) {

        public Superuser(int port, String password) {
            this("127.0.0.1", port, password);
        }

        public String url(String database) {
            return jdbcUrl(host, port, database);
        }

        public Connection connect(String database) throws SQLException {
            return JdbcConnections.open(url(database), "postgres", password);
        }

        /** The first column of the one row {@code sql} returns in {@code database}. */
        public String single(String database, String sql) throws SQLException {
            try (Connection connection = connect(database); Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery(sql)) {
                assertTrue(row.next(), sql);
                return row.getString(1);
            }
        }

        /** The first column of the one row {@code sql} returns in the database {@code postgres}. */
        public String single(String sql) throws SQLException {
            return single("postgres", sql);
        }

        /** Runs {@code sql} in the database {@code postgres}. */
        public void execute(String sql) throws SQLException {
            try (Connection connection = connect("postgres"); Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }
    }

    /**
     * Docker is not there, or, outside CI, the image; a test skips rather than fails. Its cause
     * says why.
     */
    public static final class DockerUnavailableException extends Exception {
        DockerUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Pulls {@code image} only when the daemon does not have it, so a lane with pre-seeded, pinned images and
     * pulls refused still runs the fixture; an absent image is pulled, waiting up to 120 seconds.
     */
    static void ensureImageCached(DockerClient dockerClient, String image) throws InterruptedException {
        try {
            dockerClient.inspectImageCmd(image).exec();
            return;
        } catch (NotFoundException absent) {
            LOG.debugv("{0} is not cached; pulling it", image);
        }
        if (!dockerClient.pullImageCmd(image).start().awaitCompletion(120, TimeUnit.SECONDS)) {
            throw new DockerClientException("Timed out pulling " + image);
        }
    }

    /**
     * Starts a container named {@code name} plus a random suffix, with {@code env} besides
     * {@code POSTGRES_USER=postgres}, and waits until {@code postgres} logs in with
     * {@code password} (empty where the server trusts its connections), through the readiness loop
     * the DSQL backends wait for a server with.
     */
    public static ExternalPostgresServer start(String name, String password, String... env)
            throws DockerUnavailableException, SQLException, InterruptedException {
        return start(name, password, List.of(), env);
    }

    /** Starts the disposable server with additional PostgreSQL command-line options. */
    public static ExternalPostgresServer start(String name, String password, List<String> options, String... env)
            throws DockerUnavailableException, SQLException, InterruptedException {
        BoundedFixture bounded = BoundedFixture.fromSystemProperties();
        DockerClient dockerClient = TestDockerClients.local();
        String containerId = null;
        try {
            if (!DockerAvailability.answers(dockerClient)) {
                throw new DockerUnavailableException("Docker does not answer", null);
            }
            String image = IMAGE;
            if (bounded == null) {
                try {
                    ensureImageCached(dockerClient, IMAGE);
                } catch (RuntimeException e) {
                    if ("true".equals(System.getenv("CI"))) {
                        // In CI a missing image fails, as a sidecar's does, so a vanished tag cannot pass silently.
                        throw e;
                    }
                    throw new DockerUnavailableException("Docker or " + IMAGE + " is not available: " + e.getMessage(), e);
                }
            } else {
                image = bounded.image();
                if (!image.equals(dockerClient.inspectImageCmd(image).exec().getId())) {
                    throw new IllegalStateException("The explicitly pinned PostgreSQL image is not cached as requested");
                }
            }
            List<String> environment = new ArrayList<>(List.of("POSTGRES_USER=postgres"));
            environment.addAll(List.of(env));
            List<String> command = new ArrayList<>(List.of("postgres"));
            command.addAll(options);
            ExposedPort exposed = ExposedPort.tcp(5432);
            String namespace = bounded == null ? SidecarContainersProfile.namespace() : bounded.namespace();
            String containerName = (bounded == null ? name : "floci-" + namespace + "-" + name) + "-" + UUID.randomUUID();
            HostConfig hostConfig = bounded == null ? HostConfig.newHostConfig()
                    .withTmpFs(Map.of("/var/lib/postgresql/data", "rw,size=256m"))
                    .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), exposed))
                    : bounded.hostConfig();
            CreateContainerCmd create = dockerClient.createContainerCmd(image)
                    .withName(containerName)
                    .withLabels(Map.of("floci_namespace", namespace))
                    .withEnv(environment)
                    .withExposedPorts(exposed)
                    .withHostConfig(hostConfig);
            if (bounded == null || !options.isEmpty()) {
                // The bounded fixture names no command of its own; it runs the image's unless options are given.
                create.withCmd(command);
            }
            if (bounded != null) {
                create.withUser(bounded.uid() + ":" + bounded.gid());
            }
            containerId = create.exec().getId();
            dockerClient.startContainerCmd(containerId).exec();
            InspectContainerResponse inspected = dockerClient.inspectContainerCmd(containerId).exec();
            String host;
            int port;
            if (bounded == null) {
                host = "127.0.0.1";
                port = Integer.parseInt(
                        inspected.getNetworkSettings().getPorts().getBindings().get(exposed)[0].getHostPortSpec());
            } else {
                ContainerNetwork network = inspected.getNetworkSettings().getNetworks().values().stream()
                        .filter(item -> bounded.network().equals(item.getNetworkID())).findFirst()
                        .orElseThrow(() -> new IllegalStateException("PostgreSQL did not join its requested fixture network"));
                host = network.getIpAddress();
                if (host == null || host.isBlank()) {
                    throw new IllegalStateException("PostgreSQL has no address on its requested fixture network");
                }
                port = 5432;
            }
            DsqlDatabases.awaitConnection(() -> JdbcConnections.open(jdbcUrl(host, port, "postgres"), "postgres",
                    password), READY_TIMEOUT, DsqlDatabases.READY_INTERVAL, false, "The test's PostgreSQL").close();
            return new ExternalPostgresServer(dockerClient, containerId, host, port, password);
        } catch (DockerUnavailableException | SQLException | InterruptedException | RuntimeException e) {
            close(dockerClient, containerId, e);
            throw e;
        }
    }

    public int port() {
        return port;
    }

    public String host() {
        return host;
    }

    public String jdbcUrl(String database) {
        return jdbcUrl(host, port, database);
    }

    public Superuser superuser() {
        return new Superuser(host, port, password);
    }

    private static String jdbcUrl(String host, int port, String database) {
        String address = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        return "jdbc:postgresql://" + address + ":" + port + "/" + database;
    }

    /** Explicit opt-in for an already-cached image on a caller-owned, unpublished fixture network. */
    private record BoundedFixture(String image, String network, String namespace, String uid, String gid) {
        private static BoundedFixture fromSystemProperties() {
            String prefix = "floci.test.external-postgres.";
            String image = System.getProperty(prefix + "image");
            String network = System.getProperty(prefix + "network");
            String namespace = System.getProperty(prefix + "namespace");
            String uid = System.getProperty(prefix + "uid");
            String gid = System.getProperty(prefix + "gid");
            if (image == null && network == null && namespace == null && uid == null && gid == null) {
                return null;
            }
            if (image == null || !image.matches("sha256:[a-f0-9]{64}")
                    || network == null || !network.matches("[a-f0-9]{64}")
                    || namespace == null || !namespace.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,62}")
                    || uid == null || !uid.matches("[1-9][0-9]{0,8}")
                    || gid == null || !gid.matches("[1-9][0-9]{0,8}")) {
                throw new IllegalArgumentException("The bounded PostgreSQL fixture requires an image digest, "
                        + "network ID, namespace and non-root UID/GID");
            }
            return new BoundedFixture(image, network, namespace, uid, gid);
        }

        private HostConfig hostConfig() {
            String owner = ",uid=" + uid + ",gid=" + gid;
            return HostConfig.newHostConfig().withNetworkMode(network)
                    .withMemory(512L * 1024 * 1024).withMemorySwap(512L * 1024 * 1024)
                    .withNanoCPUs(1_000_000_000L).withPidsLimit(128L)
                    .withReadonlyRootfs(true).withCapDrop(Capability.ALL)
                    .withSecurityOpts(List.of("no-new-privileges:true"))
                    .withTmpFs(Map.of(
                            "/var/lib/postgresql/data", "rw,nosuid,nodev,noexec,size=134217728,mode=0700" + owner,
                            "/var/run/postgresql", "rw,nosuid,nodev,noexec,size=8388608,mode=0775" + owner,
                            "/tmp", "rw,nosuid,nodev,noexec,size=16777216,mode=1777" + owner));
        }
    }

    @Override
    public void close() {
        close(dockerClient, containerId, null);
    }

    /** Removes the container, if any, then closes the client whatever the removal did. */
    private static void close(DockerClient dockerClient, String containerId, Exception failure) {
        try {
            if (containerId != null) {
                dockerClient.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
            }
        } catch (DockerException e) {
            // The container is a throwaway; Docker reaps what it could not remove here.
            report(failure, "Could not remove " + containerId, e);
        } finally {
            try {
                dockerClient.close();
            } catch (IOException e) {
                report(failure, "Could not close the Docker client", e);
            }
        }
    }

    private static void report(Exception failure, String what, Exception e) {
        if (failure != null) {
            failure.addSuppressed(e);
        } else {
            LOG.warnv(e, "{0}", what);
        }
    }
}
