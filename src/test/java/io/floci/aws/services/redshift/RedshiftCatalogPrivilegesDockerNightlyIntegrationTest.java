package io.floci.aws.services.redshift;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RedshiftTestCluster;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a user who is no superuser reads of PostgreSQL's own catalog in a cluster, which holds password hashes, and how
 * the users of a cluster come back from its snapshot.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftCatalogPrivilegesDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String READER = "reader";
    private static final String OPEN_ALL = "GRANT SELECT ON ALL TABLES IN SCHEMA pg_catalog TO PUBLIC";
    private static final String ODD_NAME = "it's \"b\" = 1";
    private static final String WITHOUT_PGDATE_PART = "DO $$ DECLARE found record; BEGIN"
            + " FOR found IN SELECT oid::regprocedure AS name FROM pg_proc WHERE proname = 'pgdate_part' LOOP"
            + " EXECUTE 'DROP FUNCTION ' || found.name; END LOOP; END $$";

    /** Of PostgreSQL's own tables, views and columns there, whom each is open to. */
    private static final String PRIVILEGES = "SELECT c.relname, c.relacl FROM pg_class c"
            + " WHERE c.relnamespace = 'pg_catalog'::regnamespace AND c.oid < 16384 UNION ALL"
            + " SELECT a.attrelid::regclass || '.' || a.attname, a.attacl FROM pg_attribute a"
            + " WHERE a.attrelid < 16384 AND a.attacl IS NOT NULL ORDER BY 1";

    @Inject
    RedshiftService service;

    @Inject
    RedshiftContainerManager containers;

    @Inject
    RedshiftCredentialBroker credentials;

    @Inject
    DockerClient docker;

    private RedshiftTestCluster cluster;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for Redshift");
    }

    @BeforeEach
    void create() throws Exception {
        cluster = RedshiftTestCluster.create(service, "cat-priv");
        cluster.connect(RedshiftTestCluster.MASTER_USER).close();
        master("dev", "CREATE USER " + READER + " PASSWORD '" + RedshiftTestCluster.PASSWORD + "'",
                "CREATE TABLE seen (id integer PRIMARY KEY, name varchar(20))", "INSERT INTO seen VALUES (1, 'one')",
                "GRANT SELECT ON seen TO " + READER);
    }

    @AfterEach
    void delete() {
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void everybodyReadsOfPostgresCatalogWhatAFreshServerLetsThem() throws Exception {
        master("dev", "CREATE DATABASE later");

        // Floci adds nothing to this one, so it is as initdb made it.
        String fresh = master("postgres", PRIVILEGES);
        assertEquals(fresh, master("dev", PRIVILEGES));
        assertEquals(fresh, master("later", PRIVILEGES));
        for (String closed : List.of("pg_authid", "pg_shadow", "pg_statistic", "pg_user_mapping", "pg_largeobject",
                "pg_hba_file_rules")) {
            ContainerExec.Result refused = psql(READER, "dev", "SELECT * FROM pg_catalog." + closed);
            assertNotEquals(0, refused.exitCode(), closed);
            assertTrue(refused.stderr().contains("permission denied for"), refused.stderr());
        }
    }

    @Test
    void anOrdinaryUsersClientStillReadsTheCatalog() throws Exception {
        for (String command : List.of("\\d", "\\d+ seen", "\\dt+", "\\dv", "\\di", "\\dn+", "\\df", "\\dT", "\\du",
                "\\dp", "\\l", "\\db", "\\dx", "\\des", "\\deu", "\\drds", "\\dS")) {
            ContainerExec.Result answer = psql(READER, "dev", command);
            assertEquals(0, answer.exitCode(), command + ": " + answer.stderr());
            assertEquals("", answer.stderr().trim(), command);
        }
        List<String> views = master("dev", "SELECT relname FROM pg_class"
                + " WHERE relnamespace = 'pg_catalog'::regnamespace AND oid >= 16384 AND relkind = 'v'")
                .lines().toList();
        assertTrue(views.containsAll(List.of("pg_table_def", "svv_table_info", "svv_columns", "stv_sessions",
                "pg_user_info", "stl_load_errors", "svv_ml_model_info")), views.toString());
        for (String view : views) {
            ContainerExec.Result answer = psql(READER, "dev", "SELECT * FROM pg_catalog." + view + " LIMIT 1");
            assertEquals(0, answer.exitCode(), view + ": " + answer.stderr());
        }
        try (Connection connection = cluster.connect(READER)) {
            DatabaseMetaData metadata = connection.getMetaData();
            assertTrue(names(metadata.getTables(null, "public", "%", null), "TABLE_NAME").contains("seen"));
            assertEquals(List.of("id", "name"), names(metadata.getColumns(null, "public", "seen", "%"), "COLUMN_NAME"));
            assertEquals(List.of("id"), names(metadata.getPrimaryKeys(null, "public", "seen"), "COLUMN_NAME"));
            assertTrue(names(metadata.getSchemas(), "TABLE_SCHEM").contains("public"));
            assertTrue(names(metadata.getCatalogs(), "TABLE_CAT").contains("dev"));
            assertTrue(names(metadata.getTypeInfo(), "TYPE_NAME").contains("int4"));
            names(metadata.getFunctions(null, "public", "%"), "FUNCTION_NAME");
            names(metadata.getTablePrivileges(null, "public", "seen"), "PRIVILEGE");
            names(metadata.getIndexInfo(null, "public", "seen", false, false), "INDEX_NAME");
        }
    }

    /** An earlier version had opened the container to everybody, and so its dump, and had no {@code pgdate_part}. */
    @ParameterizedTest
    @ValueSource(strings = {"resume", "reboot", "restore"})
    void whatAnEarlierVersionOpenedIsClosedAgain(String way) throws Exception {
        master("dev", "CREATE DATABASE \"" + ODD_NAME.replace("\"", "\"\"") + "\"");
        List<String> databases = List.of("dev", "template1", ODD_NAME);
        for (String database : databases) {
            master(database, OPEN_ALL, WITHOUT_PGDATE_PART);
        }
        assertEquals(0, psql(READER, "dev", "SELECT rolpassword FROM pg_authid").exitCode());

        switch (way) {
            case "resume" -> {
                service.pauseCluster(cluster.identifier());
                service.resumeCluster(cluster.identifier());
            }
            case "reboot" -> service.rebootCluster(cluster.identifier());
            default -> {
                String snapshot = cluster.identifier() + "-opened";
                service.createSnapshot(snapshot, cluster.identifier());
                service.deleteCluster(cluster.identifier());
                service.restoreFromClusterSnapshot(cluster.identifier(), snapshot);
                service.deleteSnapshot(snapshot);
                databases = List.of("dev", "template1");
            }
        }

        String fresh = master("postgres", PRIVILEGES);
        for (String database : databases) {
            assertEquals(fresh, master(database, PRIVILEGES), database);
            assertEquals("2024", master(database, "SELECT pgdate_part('y', DATE '2024-05-06')").trim(), database);
        }
        assertEquals("1", master("dev", "SELECT count(*) FROM seen").trim());
    }

    /** A snapshot of an earlier version names the users as owners and grantees, and has nothing else of them. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRestoredClusterHasTheUsersOfItsSnapshot(boolean ofAnEarlierVersion) throws Exception {
        String own = "SET SESSION AUTHORIZATION " + READER;
        master("dev", "CREATE GROUP staff WITH USER " + READER, "GRANT ALL ON SCHEMA public TO " + READER, own,
                "CREATE FUNCTION doubled(a integer) RETURNS integer IMMUTABLE LANGUAGE plpgsql AS $$ BEGIN"
                        + " IF current_setting('is_superuser') = 'on' THEN RAISE EXCEPTION 'as the superuser'; END IF;"
                        + " RETURN 2 * a; END $$",
                "CREATE TABLE own (a integer)", "INSERT INTO own VALUES (4), (5)",
                "CREATE INDEX of_own ON own (doubled(a))");
        master("dev", "CREATE GROUP guests");
        String snapshot = cluster.identifier() + "-users";
        Path dump;
        // A group that a session has for its own time is not the user's.
        TempCredential visit = credentials.issue(ACCOUNT, cluster.identifier(), READER, List.of("guests"), 900);
        try (Connection session = RedshiftConnections.waitForConnection(cluster.jdbcUrl(), READER, visit.password())) {
            assertEquals("guests\nstaff", master("dev", "SELECT groname FROM pg_group JOIN pg_user"
                    + " ON usesysid = ANY (grolist) WHERE usename = '" + READER + "' ORDER BY 1").trim());
            dump = Path.of(service.createSnapshot(snapshot, cluster.identifier()).getSqlDump());
        }
        if (ofAnEarlierVersion) {
            String text = Files.readString(dump, StandardCharsets.ISO_8859_1);
            Files.writeString(dump, text.substring(text.indexOf('\n') + 1), StandardCharsets.ISO_8859_1);
        }
        service.deleteCluster(cluster.identifier());
        service.restoreFromClusterSnapshot(cluster.identifier(), snapshot);
        service.deleteSnapshot(snapshot);

        assertEquals(READER + "|of_own|9|1", master("dev", "SELECT tableowner,"
                + " (SELECT indexname FROM pg_indexes WHERE tablename = 'own'), (SELECT sum(a) FROM own),"
                + " (SELECT count(*) FROM seen) FROM pg_tables WHERE tablename = 'own'").trim());
        assertEquals(ofAnEarlierVersion ? "f|f|" : "f|t|staff", master("dev", "SELECT rolsuper,"
                + " rolpassword IS NOT NULL, (SELECT groname FROM pg_group WHERE pg_authid.oid = ANY (grolist))"
                + " FROM pg_authid WHERE rolname = '" + READER + "'").trim());
        assertEquals("", master("dev", "SELECT nspname FROM pg_namespace WHERE nspname LIKE 'floci\\_%\\_roles'"
                + " UNION SELECT rolname FROM pg_roles WHERE rolname LIKE 'floci\\_%'").trim());
        if (ofAnEarlierVersion) {
            master("dev", "ALTER USER " + READER + " PASSWORD '" + RedshiftTestCluster.PASSWORD + "'");
        }
        try (Connection connection = cluster.connect(READER);
                ResultSet seen = connection.createStatement().executeQuery("SELECT count(*) FROM seen")) {
            assertTrue(seen.next());
            assertEquals(1, seen.getInt(1));
        }
    }

    private static List<String> names(ResultSet rows, String column) throws Exception {
        List<String> names = new ArrayList<>();
        try (rows) {
            while (rows.next()) {
                names.add(rows.getString(column));
            }
        }
        return names;
    }

    private String master(String database, String... statements) {
        ContainerExec.Result result = psql(RedshiftTestCluster.MASTER_USER, database, statements);
        assertEquals(0, result.exitCode(), result.stderr());
        return result.stdout();
    }

    /** In the container, so that no proxy looks at the statement. */
    private ContainerExec.Result psql(String user, String database, String... statements) {
        List<String> command = new ArrayList<>(List.of("env", "PGDATABASE=" + database, "psql", "-h", "127.0.0.1", "-X",
                "-A", "-t", "-q", "-v", "ON_ERROR_STOP=1", "-U", user));
        for (String statement : statements) {
            command.addAll(List.of("-c", statement));
        }
        String container = containers.getContainer(ACCOUNT, cluster.identifier()).orElseThrow().getContainerId();
        return ContainerExec.run(docker, container, command.toArray(String[]::new), 30);
    }
}
