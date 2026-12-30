package io.floci.aws.services.dsql;

import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.testing.PackagedFloci;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SeededRunEnd;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A run in memory that starts from seed files leaves an Aurora DSQL cluster of theirs its database and roles on an
 * external PostgreSQL server: the next Floci on the state directory signs its admin in to the rows an earlier one took.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 6, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class DsqlSeededMemoryRunDockerNightlyIntegrationTest {

    @TempDir
    Path directory;

    private ExternalPostgresServer server;
    private ExternalPostgresServer.Superuser postgres;
    private PackagedFloci floci;
    private DsqlClusterFixture cluster;
    private DsqlClusterFixture own;
    private List<String> settings;

    @BeforeEach
    void prepare() throws Exception {
        int[] ports = FreePorts.anyInterfacePorts(2);
        floci = new PackagedFloci(directory, "dsql-seeds", ports[0]);
        server = ExternalPostgresServer.start("floci-dsql-seeds", ExternalPostgresResource.PASSWORD,
                "POSTGRES_PASSWORD=" + ExternalPostgresResource.PASSWORD,
                "POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256");
        postgres = server.superuser();
        settings = List.of("-Dfloci.services.dsql.port=" + ports[1],
                "-Dfloci.services.dsql.backend=external",
                "-Dfloci.services.dsql.external.host=" + server.host(),
                "-Dfloci.services.dsql.external.port=" + server.port(),
                "-Dfloci.services.dsql.external.password=" + ExternalPostgresResource.PASSWORD);
        DsqlEndpoint endpoint = mock();
        when(endpoint.port()).thenReturn(ports[1]);
        cluster = new DsqlClusterFixture(ports[0], endpoint);
        own = new DsqlClusterFixture(ports[0], endpoint);
    }

    @AfterEach
    void cleanUp() throws IOException, InterruptedException {
        try {
            if (floci != null) {
                floci.close();
            }
        } finally {
            if (server != null) {
                server.close();
            }
        }
    }

    // Catches: a run in memory that drops the database or a role of a cluster it read from a seed file.
    @ParameterizedTest
    @EnumSource(SeededRunEnd.class)
    void aSeededClusterKeepsItsDatabaseAndRoles(SeededRunEnd end) throws Throwable {
        floci.start("persistent", settings);
        cluster.create(floci.docker());
        execute("CREATE TABLE kept (word varchar(16))");
        execute("INSERT INTO kept VALUES ('persistent')");
        String roles = roles(cluster);
        assertNotNull(roles);
        floci.stop();

        floci.startSeededInMemory(settings);
        awaitWords("persistent");
        execute("INSERT INTO kept VALUES ('memory')");
        // A cluster of this run's own goes with the run however it ends, on the server too: the kept one's contrast.
        own.create(floci.docker());
        String ownRoles = roles(own);
        assertNotNull(ownRoles);
        end.of(floci, cluster::delete);
        assertEquals("1", databases(cluster));
        assertEquals(roles, roles(cluster));
        assertEquals("0", databases(own));
        assertNull(roles(own));

        floci.start("persistent", settings);
        awaitWords("memory", "persistent");
        assertEquals(roles, roles(cluster));
        // Floci's own to remove again, so that nothing above passes for want of a removal that works.
        cluster.delete();
        floci.awaitOrLog("the cluster's database to go with it", Duration.ofSeconds(30),
                () -> "0".equals(databases(cluster)) && roles(cluster) == null);
    }

    private void execute(String sql) throws Exception {
        try (Connection connection = cluster.connect("admin", cluster.adminToken());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Waits until the cluster, which a start of Floci brings back in the background, serves {@code words}. */
    private void awaitWords(String... words) {
        floci.awaitOrLog("the cluster to serve " + List.of(words), Duration.ofMinutes(1), () -> {
            List<String> found = new ArrayList<>();
            try (Connection connection = cluster.connect("admin", cluster.adminToken());
                 Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT word FROM kept ORDER BY word")) {
                while (row.next()) {
                    found.add(row.getString(1));
                }
            }
            return found.equals(List.of(words));
        });
    }

    private String databases(DsqlClusterFixture of) throws SQLException {
        return postgres.single("SELECT count(*)::text FROM pg_database WHERE datname = 'dsql_"
                + of.identifier() + "'");
    }

    /** The server's roles that name the cluster, or null without one. */
    private String roles(DsqlClusterFixture of) throws SQLException {
        return postgres.single("SELECT string_agg(rolname, ' ' ORDER BY rolname) FROM pg_roles WHERE rolname LIKE '%"
                + of.identifier() + "%'");
    }
}
