package io.floci.aws.services.redshift;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.AwsTestClients;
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
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.RedshiftException;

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run in memory that starts from seed files leaves a Redshift cluster of theirs its container, which has the only
 * copy of its data: the next Floci on the state directory serves the rows an earlier one took.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 6, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class RedshiftSeededMemoryRunDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = "seeded-cluster";
    private static final String PASSWORD = "Secret123";

    @TempDir
    Path directory;

    private PackagedFloci floci;
    private int clusterPort;
    private List<String> settings;

    @BeforeEach
    void prepare() throws IOException, InterruptedException {
        int[] ports = FreePorts.anyInterfacePorts(2);
        clusterPort = ports[1];
        settings = List.of("-Dfloci.services.redshift.proxy-base-port=" + clusterPort,
                "-Dfloci.services.redshift.proxy-max-port=" + clusterPort);
        floci = new PackagedFloci(directory, "redshift-seeds", ports[0]);
    }

    @AfterEach
    void cleanUp() throws IOException, InterruptedException {
        if (floci != null) {
            floci.close();
        }
    }

    // Catches: a run in memory that removes the container of a cluster it read from a seed file.
    @ParameterizedTest
    @EnumSource(SeededRunEnd.class)
    void aSeededClusterKeepsItsData(SeededRunEnd end) throws Throwable {
        floci.start("persistent", settings);
        try (RedshiftClient redshift = AwsTestClients.create(RedshiftClient.builder(), ACCOUNT, Region.US_EAST_1,
                floci.endpoint())) {
            create(redshift);
            execute("CREATE TABLE kept (word varchar(16))");
            execute("INSERT INTO kept VALUES ('persistent')");
            String container = onlyContainer().getId();
            floci.stop();

            floci.startSeededInMemory(settings);
            assertEquals(List.of("persistent"), words());
            assertEquals(container, onlyContainer().getId(), "the run in memory took the container over");
            execute("INSERT INTO kept VALUES ('memory')");
            end.of(floci, () -> {
                redshift.deleteCluster(r -> r.clusterIdentifier(CLUSTER).skipFinalClusterSnapshot(true));
                assertThrows(ClusterNotFoundException.class,
                        () -> redshift.describeClusters(r -> r.clusterIdentifier(CLUSTER)));
                // A new cluster of the name would take the kept container's place.
                RedshiftException taken = assertThrows(RedshiftException.class, () -> create(redshift));
                assertTrue(taken.getMessage().contains("The name is taken by the container"), taken::getMessage);
            });
            Container kept = onlyContainer();
            assertEquals(container, kept.getId());
            // The end of a run leaves a cluster's container running, for the next start to adopt.
            if (end != SeededRunEnd.END_OF_THE_RUN) {
                assertEquals("exited", kept.getState(), "it is stopped and kept");
            }

            floci.start("persistent", settings);
            assertEquals(List.of("memory", "persistent"), words());
            assertEquals(container, onlyContainer().getId());
            // Floci's own to remove again, so that nothing above passes for want of a removal that works.
            redshift.deleteCluster(r -> r.clusterIdentifier(CLUSTER).skipFinalClusterSnapshot(true));
            floci.awaitOrLog("the cluster's container to go with it", Duration.ofSeconds(30),
                    () -> containers().isEmpty());
        }
    }

    private static void create(RedshiftClient redshift) {
        redshift.createCluster(r -> r.clusterIdentifier(CLUSTER).nodeType("dc2.large").masterUsername("admin")
                .masterUserPassword(PASSWORD));
    }

    private Connection connect() throws SQLException {
        return RedshiftConnections.waitForConnection("127.0.0.1", clusterPort, "admin", PASSWORD);
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private List<String> words() throws SQLException {
        List<String> words = new ArrayList<>();
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT word FROM kept ORDER BY word")) {
            while (row.next()) {
                words.add(row.getString(1));
            }
        }
        return words;
    }

    private Container onlyContainer() {
        List<Container> found = containers();
        assertEquals(1, found.size(), () -> "containers of the cluster: " + found);
        return found.getFirst();
    }

    private List<Container> containers() {
        return floci.docker().listContainersCmd().withShowAll(true)
                .withNameFilter(List.of(floci.namespace())).withLabelFilter(
                        ContainerStorageHelper.resourceIdentityLabels("redshift", CLUSTER, ACCOUNT, null)).exec();
    }
}
