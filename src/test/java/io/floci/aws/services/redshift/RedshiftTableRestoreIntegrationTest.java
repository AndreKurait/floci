package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.TableRestoreStatus;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Restores one table of a snapshot on a real cluster: write rows, snapshot, restore under a new name, read them back. */
@QuarkusTest
class RedshiftTableRestoreIntegrationTest {

    @Inject
    RedshiftService service;

    @Inject
    RedshiftTableRestoreService tableRestores;

    private String clusterId;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for Redshift table restore integration tests");
    }

    @AfterEach
    void cleanUp() {
        if (clusterId != null) {
            service.deleteCluster(clusterId);
        }
    }

    private RedshiftTableRestoreService.Request restore(String snapshotId, String sourceTable, String newTable) {
        return new RedshiftTableRestoreService.Request(clusterId, snapshotId, "dev", null, sourceTable, null, null,
                newTable, false);
    }

    private TableRestoreStatus finished(String requestId) {
        return Awaitility.await().atMost(Duration.ofSeconds(30)).until(
                () -> tableRestores.describeTableRestoreStatus(clusterId, requestId, null, null).items().getFirst(),
                status -> !TableRestoreStatus.PENDING.equals(status.getStatus())
                        && !TableRestoreStatus.IN_PROGRESS.equals(status.getStatus()));
    }

    private static List<String> notes(Connection connection, String table) throws SQLException {
        List<String> notes = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT note FROM " + table + " ORDER BY id")) {
            while (rows.next()) {
                notes.add(rows.getString(1));
            }
        }
        return notes;
    }

    @Test
    void aTableOfASnapshotIsRestoredUnderANewNameWithItsRows() throws Exception {
        clusterId = "tbl-restore-" + UUID.randomUUID().toString().substring(0, 8);
        String snapshotId = clusterId + "-snap";
        Cluster cluster = service.createCluster(clusterId, "dc2.large", "admin", "Secret123");

        try (Connection connection = RedshiftConnections.waitForConnection(cluster);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE orders (id integer, note varchar(40))");
            statement.execute("INSERT INTO orders VALUES (1, 'first'), (2, 'it''s, quoted'), (3, 'third')");
            service.createSnapshot(snapshotId, clusterId);
            statement.execute("INSERT INTO orders VALUES (4, 'after the snapshot')");

            TableRestoreStatus accepted = tableRestores.restoreTable(restore(snapshotId, "orders", "orders_restored"));
            assertEquals(TableRestoreStatus.PENDING, accepted.getStatus());
            TableRestoreStatus done = finished(accepted.getTableRestoreRequestId());
            assertEquals(TableRestoreStatus.SUCCEEDED, done.getStatus(), done.getMessage());

            assertEquals(List.of("first", "it's, quoted", "third"), notes(connection, "orders_restored"));
            assertEquals(4, notes(connection, "orders").size(), "the source table is left as it was");

            TableRestoreStatus again = finished(
                    tableRestores.restoreTable(restore(snapshotId, "orders", "orders_restored"))
                            .getTableRestoreRequestId());
            assertEquals(TableRestoreStatus.FAILED, again.getStatus());
            assertTrue(again.getMessage().contains("already exists"), again.getMessage());
            assertEquals(List.of("first", "it's, quoted", "third"), notes(connection, "orders_restored"));
        } finally {
            service.deleteSnapshot(snapshotId);
        }
    }

    /** Another user's function has the statements that a reader by lines would take for the table's. */
    @Test
    void aTableOfAUserComesBackAsItsOwnersAndRunsNoCodeOfUsers() throws Exception {
        clusterId = "tbl-owner-" + UUID.randomUUID().toString().substring(0, 8);
        String snapshotId = clusterId + "-snap";
        Cluster cluster = service.createCluster(clusterId, "dc2.large", "admin", "Secret123");

        try (Connection connection = RedshiftConnections.waitForConnection(cluster);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE USER alice PASSWORD 'Secret123'");
            statement.execute("CREATE USER mallory PASSWORD 'Secret123'");
            statement.execute("GRANT ALL ON SCHEMA public TO PUBLIC");
            statement.execute("SET SESSION AUTHORIZATION mallory");
            statement.execute("CREATE FUNCTION a_text() RETURNS void LANGUAGE plpgsql AS $$\nBEGIN\n"
                    + "CREATE TABLE public.orders (id integer); ALTER USER mallory SUPERUSER;\nEND $$");
            statement.execute("SET SESSION AUTHORIZATION alice");
            statement.execute("CREATE FUNCTION positive(a integer) RETURNS boolean LANGUAGE plpgsql AS $$ BEGIN"
                    + " IF current_setting('is_superuser') = 'on' THEN RAISE EXCEPTION 'as the superuser'; END IF;"
                    + " RETURN a > 0; END $$");
            statement.execute("CREATE DOMAIN amount AS integer CHECK (positive(VALUE))");
            statement.execute("CREATE TABLE orders (id integer CHECK (positive(id)), note varchar(40), total amount)");
            statement.execute("INSERT INTO orders VALUES (1, 'first', 5)");
            statement.execute("ALTER TABLE orders ENABLE ROW LEVEL SECURITY");
            statement.execute("CREATE FUNCTION on_change() RETURNS event_trigger LANGUAGE plpgsql AS $$ BEGIN"
                    + " RAISE EXCEPTION 'for every session'; END $$");
            statement.execute("RESET SESSION AUTHORIZATION");
            statement.execute("CREATE EVENT TRIGGER always ON ddl_command_end EXECUTE FUNCTION on_change()");
            statement.execute("ALTER EVENT TRIGGER always ENABLE ALWAYS");
            service.createSnapshot(snapshotId, clusterId);

            TableRestoreStatus done = finished(tableRestores.restoreTable(
                    restore(snapshotId, "orders", "orders_restored")).getTableRestoreRequestId());
            assertEquals(TableRestoreStatus.SUCCEEDED, done.getStatus(), done.getMessage());

            assertEquals(List.of("first"), notes(connection, "orders_restored"));
            try (ResultSet restored = statement.executeQuery("SELECT tableowner, rowsecurity,"
                    + " (SELECT rolsuper FROM pg_roles WHERE rolname = 'mallory'),"
                    + " (SELECT evtenabled FROM pg_event_trigger WHERE evtname = 'always') FROM pg_tables"
                    + " WHERE tablename = 'orders_restored'")) {
                assertTrue(restored.next());
                assertEquals("alice t f A", restored.getString(1) + " " + restored.getString(2) + " "
                        + restored.getString(3) + " " + restored.getString(4));
            }
            statement.execute("SET SESSION AUTHORIZATION alice");
            for (String row : List.of("-1, 'the check of the table is back', 5", "2, 'and that of the domain', -5")) {
                SQLException refused = assertThrows(SQLException.class,
                        () -> statement.execute("INSERT INTO orders_restored VALUES (" + row + ")"));
                assertEquals("23514", refused.getSQLState(), row);
            }
        } finally {
            service.deleteSnapshot(snapshotId);
        }
    }
}
