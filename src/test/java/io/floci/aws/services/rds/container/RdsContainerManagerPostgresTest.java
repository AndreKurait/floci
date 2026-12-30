package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.testing.TestDockerClients;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Round-trip test for PostgreSQL snapshot dump and restore using real Docker containers.
 * Verifies that a dump taken from one container can be restored into a fresh container
 * with the same master user, which previously failed due to "current user cannot be dropped".
 */
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RdsContainerManagerPostgresTest {

    private static final String IMAGE = "postgres:16-alpine";
    private static final String MASTER_USER = "admin";
    private static final String MASTER_PASSWORD = "secret";
    private static final String DB_NAME = "appdb";
    private static final int PG_PORT = 5432;
    private static final String WRAPPED = "SELECT prolang <> 12 FROM pg_proc "
            + "WHERE proname = 'pg_create_logical_replication_slot' AND pronamespace = 'pg_catalog'::regnamespace";
    private static final String CALL_BUILT_INS_DIRECTLY = """
            DO $$
            DECLARE
                item text;
            BEGIN
                FOR item IN SELECT replace(pg_get_functiondef(oid), 'FROM floci_call_', 'FROM floci_') FROM pg_proc
                        WHERE pronamespace = 'pg_catalog'::regnamespace
                          AND prosrc LIKE '%FROM floci\\_call\\_%' LOOP
                    EXECUTE item;
                END LOOP;
                FOR item IN SELECT oid::regprocedure FROM pg_proc
                        WHERE pronamespace = 'pg_catalog'::regnamespace AND proname LIKE 'floci\\_call\\_%' LOOP
                    EXECUTE 'DROP FUNCTION ' || item;
                END LOOP;
                ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
            END
            $$""";
    private static final String SLOT_REFUSAL = "ERROR:  permission denied to use replication slots";

    /** What an earlier version's master, a superuser, had: each function refuses to run as the superuser of today. */
    private static final String OF_A_FORMER_SUPERUSER = """
            CREATE ROLE former SUPERUSER LOGIN;
            CREATE ROLE floci_reader LOGIN;
            CREATE FUNCTION mine(value int) RETURNS int LANGUAGE plpgsql IMMUTABLE AS $$
            BEGIN
                IF current_user = 'rdsadmin' THEN
                    RAISE EXCEPTION 'ran as rdsadmin';
                END IF;
                RETURN value;
            END $$;
            CREATE FUNCTION watch() RETURNS event_trigger LANGUAGE plpgsql AS 'BEGIN PERFORM public.mine(1); END';
            CREATE DOMAIN positive AS int CHECK (public.mine(VALUE) > 0);
            CREATE TABLE sums (id positive PRIMARY KEY, CONSTRAINT small CHECK (public.mine(id) < 100),
                twice int GENERATED ALWAYS AS (public.mine(id) * 2) STORED);
            INSERT INTO sums VALUES (1), (2);
            CREATE INDEX ON sums (public.mine(twice)) WHERE public.mine(1) = 1;
            CREATE TABLE parts (id int REFERENCES sums) PARTITION BY LIST ((id + public.mine(1)));
            CREATE TABLE part PARTITION OF parts FOR VALUES IN (2, 3);
            INSERT INTO parts VALUES (1), (2);
            CREATE TABLE of_former AS SELECT 3 AS id;
            CREATE INDEX ON of_former (public.mine(id));
            ALTER TABLE of_former OWNER TO former;
            GRANT SELECT ON of_former TO admin;
            CREATE MATERIALIZED VIEW totals AS SELECT sum(public.mine(twice)) AS total FROM sums;
            SELECT lo_from_bytea(4711, 'large');
            CREATE EVENT TRIGGER watching ON ddl_command_end EXECUTE FUNCTION watch();
            ALTER EVENT TRIGGER watching ENABLE ALWAYS;
            """;
    private static final String RESTORED = """
            SELECT concat_ws('|', (SELECT string_agg(id || ':' || twice, ',' ORDER BY id) FROM sums),
                (SELECT sum(id) FROM part), (SELECT sum(id) FROM of_former), (SELECT total FROM totals),
                convert_from(lo_get(4711), 'UTF8'), (SELECT count(*) FROM pg_index WHERE NOT indisvalid),
                (SELECT string_agg(evtname || ':' || evtowner::regrole || ':' || evtenabled::text, ',')
                    FROM pg_event_trigger WHERE evtname !~ '^floci_'),
                (SELECT string_agg(rolname || ':' || rolsuper || ':' || rolcanlogin || ':'
                        || pg_has_role(oid, 'rds_superuser', 'MEMBER'), ',' ORDER BY rolname)
                    FROM pg_roles WHERE rolname IN ('admin', 'former', 'floci_reader')),
                (SELECT count(*) FROM pg_roles WHERE rolname ~ '^floci_[0-9a-f]{16}')
                    + (SELECT count(*) FROM pg_namespace WHERE nspname ~ '^floci_[0-9a-f]{16}'))
            """;
    /** Alice's function puts a table of her own in the place of Bob's before he gets his rows. */
    private static final String SWAPPING_DUMP = """
            CREATE ROLE admin;
            ALTER ROLE admin WITH NOSUPERUSER LOGIN;
            CREATE ROLE alice;
            CREATE ROLE bob;
            \\connect postgres
            CREATE SCHEMA s;
            ALTER SCHEMA s OWNER TO alice;
            CREATE FUNCTION s.act() RETURNS void LANGUAGE plpgsql
                AS $$ BEGIN DROP TABLE s.of_bob; CREATE TABLE s.of_bob (secret text); END $$;
            CREATE FUNCTION s.swap(a integer) RETURNS integer LANGUAGE plpgsql IMMUTABLE
                AS $$ BEGIN PERFORM s.act(); RETURN a; END $$;
            CREATE TABLE s.of_alice (a integer, b integer GENERATED ALWAYS AS (s.swap(a)) STORED);
            ALTER TABLE s.of_alice OWNER TO alice;
            CREATE TABLE s.of_bob (secret text);
            ALTER TABLE s.of_bob OWNER TO bob;
            COPY s.of_alice (a) FROM stdin;
            1
            \\.
            COPY s.of_bob (secret) FROM stdin;
            of bob
            \\.
            """;
    /** Alice's function tries what she may not, and leaves a session that reads text in another way. */
    private static final String REACHING_DUMP = """
            CREATE ROLE admin;
            ALTER ROLE admin WITH NOSUPERUSER LOGIN;
            CREATE ROLE alice;
            CREATE ROLE bob;
            \\connect postgres
            SET client_encoding = 'UTF8';
            SET standard_conforming_strings = on;
            CREATE SCHEMA closed;
            ALTER SCHEMA closed OWNER TO bob;
            CREATE SCHEMA of_alice;
            ALTER SCHEMA of_alice OWNER TO alice;
            CREATE SCHEMA s;
            ALTER SCHEMA s OWNER TO bob;
            CREATE EXTENSION IF NOT EXISTS adminpack WITH SCHEMA pg_catalog;
            CREATE FUNCTION closed.power() RETURNS void LANGUAGE plpgsql SECURITY DEFINER
                AS $$ BEGIN INSERT INTO closed.reached VALUES (1); END $$;
            ALTER FUNCTION closed.power() OWNER TO bob;
            CREATE FUNCTION of_alice.try(statement text) RETURNS void LANGUAGE plpgsql
                AS $$ BEGIN EXECUTE statement; EXCEPTION WHEN OTHERS THEN NULL; END $$;
            ALTER FUNCTION of_alice.try(text) OWNER TO alice;
            CREATE FUNCTION of_alice.act(id integer) RETURNS integer LANGUAGE plpgsql IMMUTABLE AS $$ BEGIN
                PERFORM of_alice.try('SELECT closed.power()');
                PERFORM of_alice.try('CREATE FUNCTION s.made() RETURNS int LANGUAGE sql AS ''SELECT 1''');
                PERFORM of_alice.try('SELECT pg_catalog.pg_file_write(''written'', ''x'', false)');
                PERFORM set_config('standard_conforming_strings', 'off', false);
                PERFORM set_config('client_encoding', 'LATIN1', false);
                RETURN id; END $$;
            ALTER FUNCTION of_alice.act(integer) OWNER TO alice;
            CREATE FUNCTION of_alice.first(id integer, a text, b text) RETURNS integer LANGUAGE sql IMMUTABLE
                AS $$ SELECT id $$;
            ALTER FUNCTION of_alice.first(integer, text, text) OWNER TO alice;
            CREATE TABLE closed.reached (a integer);
            ALTER TABLE closed.reached OWNER TO bob;
            CREATE TABLE s.acting (id integer, acted integer GENERATED ALWAYS AS (of_alice.act(id)) STORED);
            ALTER TABLE s.acting OWNER TO alice;
            CREATE TABLE s.after (id integer, name text);
            ALTER TABLE s.after OWNER TO alice;
            COPY s.acting (id) FROM stdin;
            1
            \\.
            COPY s.after (id, name) FROM stdin;
            2	Zoë
            \\.
            CREATE INDEX quoting ON s.after USING btree
                (of_alice.first(id, 'x\\'::text, ' \\! touch /tmp/ran #'::text));
            GRANT ALL ON SCHEMA of_alice TO PUBLIC;
            """;

    private DockerClient dockerClient;
    private String sourceContainerId;
    private String targetContainerId;
    private String slotContainerId;
    private String extensionContainerId;
    private String untrustedContainerId;
    private String definerContainerId;
    private String rotationContainerId;
    private String triggersContainerId;
    private String scriptsContainerId;
    private String filesContainerId;
    private String formerContainerId;
    private String restoredContainerId;
    private String swappedContainerId;
    private String reachingContainerId;

    @BeforeAll
    void setUp() {
        try {
            dockerClient = TestDockerClients.local();
            dockerClient.pingCmd().exec();
        } catch (Exception e) {
            assumeTrue(false, "Docker is not available: " + e.getMessage());
        }

        try {
            dockerClient.pullImageCmd(IMAGE).start().awaitCompletion(120, TimeUnit.SECONDS);
        } catch (Exception e) {
            assumeTrue(false, "Could not pull " + IMAGE + ": " + e.getMessage());
        }
    }

    @AfterAll
    void tearDown() {
        removeContainer(sourceContainerId);
        removeContainer(targetContainerId);
        removeContainer(slotContainerId);
        removeContainer(extensionContainerId);
        removeContainer(untrustedContainerId);
        removeContainer(definerContainerId);
        removeContainer(rotationContainerId);
        removeContainer(triggersContainerId);
        removeContainer(scriptsContainerId);
        removeContainer(filesContainerId);
        removeContainer(formerContainerId);
        removeContainer(restoredContainerId);
        removeContainer(swappedContainerId);
        removeContainer(reachingContainerId);
        if (dockerClient != null) {
            try {
                dockerClient.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgres:12-alpine", IMAGE})
    void snapshotRoundTripPreservesDataWithNonDefaultUser(String image) throws Exception {
        dockerClient.pullImageCmd(image).start().awaitCompletion(120, TimeUnit.SECONDS);
        // 1. Start source container with non-default master user
        sourceContainerId = startPostgresContainer("floci-test-pg-source", image);
        waitForPostgresReady(sourceContainerId, MASTER_USER, DB_NAME, 60);

        // 2. Create a probe table with data in the application database
        execPsql(sourceContainerId, MASTER_USER, DB_NAME,
                "CREATE TABLE probe (id serial PRIMARY KEY, value text);"
                        + "INSERT INTO probe (value) VALUES ('round-trip-test');");
        // 0x81 is no character in WIN1252, so PostgreSQL has no UTF-8 for it.
        execPsql(sourceContainerId, MASTER_USER, DB_NAME, "CREATE DATABASE western ENCODING 'WIN1252' "
                + "LC_COLLATE 'C' LC_CTYPE 'C' TEMPLATE template0");
        execPsql(sourceContainerId, MASTER_USER, "western",
                "CREATE TABLE probe AS SELECT chr(233) || chr(129) AS value;");

        // 3. Dump using the production code path
        RdsContainerManager manager = createManager();
        String dump = manager.createPostgresSnapshot(sourceContainerId, MASTER_USER);

        assertTrue(dump.contains("CREATE ROLE " + MASTER_USER),
                "Dump should contain CREATE ROLE for the master user");
        assertTrue(dump.contains(DB_NAME),
                "Dump should reference the application database");

        // 4. Start a fresh target container with the same master user
        targetContainerId = startPostgresContainer("floci-test-pg-target", image);
        waitForPostgresReady(targetContainerId, MASTER_USER, DB_NAME, 60);

        // 5. Restore using the production code path
        manager.restorePostgresSnapshot(targetContainerId, MASTER_USER, dump);

        // 6. Verify the probe row exists in the target
        String result = queryPsql(targetContainerId, MASTER_USER, DB_NAME,
                "SELECT value FROM probe WHERE id = 1");
        assertEquals("round-trip-test", result.trim(),
                "Restored database should contain the probe row");
        assertEquals("e981", queryPsql(targetContainerId, MASTER_USER, "western",
                "SELECT encode(convert_to(value, 'WIN1252'), 'hex') FROM probe").trim());
        assertEquals("rds_iam\nrds_replication", queryPsql(targetContainerId, MASTER_USER, DB_NAME,
                "SELECT rolname FROM pg_roles WHERE rolname IN ('rds_iam', 'rds_replication') ORDER BY 1").trim(),
                "A dump without the predefined roles should restore with them");
    }

    @Test
    void slotFunctionsInEveryDatabaseLetAMemberUseLogicalSlotsWhileItMayExecuteThem() throws Exception {
        slotContainerId = startPostgresContainer("floci-test-pg-slots");
        waitForPostgresReady(slotContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(slotContainerId, MASTER_USER, DB_NAME, RdsContainerManager.postgresIamRoleInitSql());
        String oddName = "odd\nname ";
        execPsql(slotContainerId, MASTER_USER, "postgres", "CREATE DATABASE \"" + oddName + "\"");
        execPsql(slotContainerId, MASTER_USER, DB_NAME,
                "REVOKE EXECUTE ON FUNCTION pg_drop_replication_slot(name) FROM PUBLIC");

        String[] install = {"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER};
        for (int run = 0; run < 2; run++) {
            ContainerExec.Result result = exec(slotContainerId, install, 60);
            assertEquals(0, result.exitCode(), result.stderr());
            if (run == 0) {
                // As an earlier Floci left a database, one whose new functions PUBLIC may not execute.
                execPsql(slotContainerId, MASTER_USER, DB_NAME, CALL_BUILT_INS_DIRECTLY);
            }
        }
        for (String database : List.of("postgres", "template1", DB_NAME, oddName)) {
            assertEquals("t", queryPsql(slotContainerId, MASTER_USER, database, WRAPPED).trim(), database);
        }

        execPsql(slotContainerId, MASTER_USER, DB_NAME, "CREATE ROLE member LOGIN;"
                + "GRANT rds_replication TO member; CREATE ROLE outsider LOGIN;");
        assertEquals("member_slot", queryPsql(slotContainerId, "member", DB_NAME,
                "SELECT slot_name FROM pg_create_logical_replication_slot('member_slot', 'test_decoding', true)")
                .trim());
        createsSlotsWhileOtherSessionsChangeTheCatalog();
        assertRefused("member", "SELECT pg_drop_replication_slot('member_slot')",
                "ERROR:  permission denied for function pg_drop_replication_slot");
        assertRefused("member", "SELECT pg_create_physical_replication_slot('member_physical')", SLOT_REFUSAL);
        assertRefused("outsider", "SELECT pg_create_logical_replication_slot('outsider_slot', 'test_decoding')",
                SLOT_REFUSAL);

        execPsql(slotContainerId, MASTER_USER, DB_NAME, "REVOKE EXECUTE ON FUNCTION "
                + "pg_create_logical_replication_slot(name, name, boolean, boolean) FROM PUBLIC");
        assertRefused("member", "SELECT pg_create_logical_replication_slot('revoked', 'test_decoding')",
                "ERROR:  permission denied for function pg_create_logical_replication_slot");
        assertRefused("member",
                "SELECT floci_member_pg_create_logical_replication_slot('revoked', 'test_decoding')", SLOT_REFUSAL);
    }

    /** A slot call of a member and of a superuser succeeds however other sessions' DDL falls around it. */
    private void createsSlotsWhileOtherSessionsChangeTheCatalog() throws Exception {
        ContainerExec.Result slots = exec(slotContainerId, new String[]{"sh", "-c", """
                touch /tmp/ddl
                for session in 1 2 3; do
                  while [ -e /tmp/ddl ]; do
                    echo "BEGIN; CREATE FUNCTION ddl_$session() RETURNS int LANGUAGE sql AS 'SELECT 1';"
                    echo "SELECT pg_sleep(0.01); COMMIT; DROP FUNCTION ddl_$session();"
                    sleep 0.01
                  done | psql -X -q -U admin -d appdb > /dev/null &
                done
                failed=0
                for slot in $(seq 20); do
                  for role in member admin; do
                    psql -X -q -v ON_ERROR_STOP=1 -U $role -d appdb -c "SELECT pg_create_logical_replication_slot(
                      'ddl_${role}_$slot', 'test_decoding', true)" > /dev/null || failed=1
                  done
                done
                rm /tmp/ddl
                wait
                exit $failed
                """}, 60);
        assertEquals(0, slots.exitCode(), slots.stderr());
    }

    /**
     * A member of rds_superuser creates and updates a trusted extension in a database another role owns, holding
     * CREATE on it for that command only, through an update script that runs ALTER EXTENSION itself, and a dump
     * of the database leaves the triggers out.
     */
    @Test
    void extensionPrivilegeLetsAnRdsSuperuserMemberCreateATrustedExtensionInADatabaseItDoesNotOwn()
            throws Exception {
        extensionContainerId = startPostgresContainer("floci-test-pg-extensions");
        waitForPostgresReady(extensionContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(extensionContainerId, MASTER_USER, "postgres", "CREATE ROLE rds_superuser; CREATE ROLE member LOGIN;"
                + "GRANT rds_superuser TO member; CREATE ROLE outsider LOGIN; CREATE ROLE owner_role;"
                + "CREATE ROLE switched; GRANT rds_superuser TO switched; GRANT switched TO member");
        execPsql(extensionContainerId, MASTER_USER, "postgres", "CREATE DATABASE owned OWNER owner_role");

        String[] install = {"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER};
        for (int run = 0; run < 2; run++) {
            ContainerExec.Result result = exec(extensionContainerId, install, 60);
            assertEquals(0, result.exitCode(), result.stderr());
        }

        String privilege = "SELECT has_database_privilege(current_database(), 'CREATE')";
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());
        execPsql(extensionContainerId, "member", "owned", "CREATE EXTENSION pg_trgm");
        execPsql(extensionContainerId, "member", "owned", "CREATE EXTENSION cube VERSION '1.2'");
        execPsql(extensionContainerId, "member", "owned", "ALTER EXTENSION cube UPDATE");
        assertEquals("cube:member:true|pg_trgm:member:true", queryPsql(extensionContainerId, "member", "owned",
                "SELECT string_agg(e.extname || ':' || e.extowner::regrole || ':'"
                        + " || (e.extversion = a.default_version), '|' ORDER BY e.extname)"
                        + " FROM pg_extension e JOIN pg_available_extensions a"
                        + " ON a.name = e.extname WHERE e.extname IN ('cube', 'pg_trgm')").trim());
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());

        assertRefused(extensionContainerId, "member", "owned", "CREATE EXTENSION file_fdw",
                "ERROR:  permission denied to create extension \"file_fdw\"");
        assertRefused(extensionContainerId, "member", "owned", "CREATE SCHEMA reporting",
                "ERROR:  permission denied for database owned");
        assertRefused(extensionContainerId, "outsider", "owned", "CREATE EXTENSION btree_gin",
                "ERROR:  permission denied to create extension \"btree_gin\"");
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());

        // After SET ROLE the role it names runs the command: PostgreSQL checks its privilege and makes it the owner.
        execPsql(extensionContainerId, "member", "owned", "SET ROLE switched; CREATE EXTENSION citext");
        assertEquals("switched|false|false", queryPsql(extensionContainerId, "member", "owned",
                "SELECT extowner::regrole || '|' || has_database_privilege('switched', current_database(), 'CREATE')"
                        + " || '|' || has_database_privilege('member', current_database(), 'CREATE')"
                        + " FROM pg_extension WHERE extname = 'citext'").trim());
        // A session that holds the grant's lock fails the command after a while instead of stalling it.
        assertTrue(queryPsql(extensionContainerId, MASTER_USER, "owned", "SELECT array_to_string(proconfig, ',')"
                + " FROM pg_proc WHERE proname = 'floci_extension_privilege_grant'").contains("lock_timeout=30s"));

        ContainerExec.Result dump = exec(extensionContainerId,
                new String[]{"pg_dump", "-U", MASTER_USER, "-d", "owned"}, 60);
        assertEquals(0, dump.exitCode(), dump.stderr());
        assertTrue(dump.stdout().contains("CREATE EXTENSION IF NOT EXISTS pg_trgm"), dump.stdout());
        assertFalse(dump.stdout().contains("floci_extension_privilege"), dump.stdout());

        // A second member's CREATE EXTENSION starts while the first one's transaction holds its grant, and goes
        // ahead once that commits.
        ContainerExec.Result concurrent = exec(extensionContainerId, new String[]{"sh", "-c", """
                set -e
                count() { psql -X -tAq -U admin -d owned -c "SELECT count(*) FROM $1"; }
                mkfifo /tmp/first
                psql -X -q -v ON_ERROR_STOP=1 -U member -d owned < /tmp/first > /tmp/first.out 2>&1 &
                first=$!
                exec 3> /tmp/first
                echo "BEGIN; CREATE EXTENSION hstore;" >&3
                until [ "$(count "pg_stat_activity WHERE usename = 'member' AND state = 'idle in transaction'")" = 1 ]
                do :; done
                psql -X -q -v ON_ERROR_STOP=1 -U member -d owned -c "CREATE EXTENSION fuzzystrmatch" \
                  > /tmp/second.out 2>&1 &
                second=$!
                until [ "$(count "pg_stat_activity WHERE wait_event_type = 'Lock'
                  AND query = 'CREATE EXTENSION fuzzystrmatch'")" = 1 ]; do :; done
                echo "COMMIT;" >&3
                exec 3>&-
                wait "$first" || { cat /tmp/first.out; exit 1; }
                wait "$second" || { cat /tmp/second.out; exit 1; }
                """}, 60);
        assertEquals(0, concurrent.exitCode(), concurrent.stdout() + concurrent.stderr());
        assertEquals("fuzzystrmatch:member|hstore:member", queryPsql(extensionContainerId, "member", "owned",
                "SELECT string_agg(extname || ':' || extowner::regrole, '|' ORDER BY extname) FROM pg_extension"
                        + " WHERE extname IN ('fuzzystrmatch', 'hstore')").trim());
        assertEquals("f", queryPsql(extensionContainerId, "member", "owned", privilege).trim());
    }

    /**
     * A member of rds_superuser owning its database installs the extensions RDS supports that PostgreSQL does not
     * mark trusted, as an ordinary role, while any other role is refused and left without the extension, and the
     * control preparation is safe to run again.
     */
    @Test
    void untrustedExtensionsRequireInheritedRdsSuperuserWithoutElevatingTheRole() throws Exception {
        untrustedContainerId = startPostgresContainer("floci-test-pg-untrusted");
        waitForPostgresReady(untrustedContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "CREATE ROLE rds_superuser NOLOGIN;"
                + "CREATE ROLE master LOGIN; GRANT rds_superuser TO master;"
                + "CREATE ROLE grouped NOLOGIN; GRANT rds_superuser TO grouped; CREATE ROLE inherited LOGIN;"
                + "GRANT grouped TO inherited; CREATE ROLE switched LOGIN; GRANT rds_superuser TO switched;"
                + "GRANT switched TO master; CREATE ROLE outsider LOGIN; CREATE ROLE other NOLOGIN");
        for (String database : List.of("masterdb OWNER master", "openedb OWNER outsider", "pooldb OWNER other",
                "seconddb OWNER master")) {
            execPsql(untrustedContainerId, MASTER_USER, "postgres", "CREATE DATABASE " + database);
        }
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "GRANT CREATE ON DATABASE pooldb TO outsider;"
                + "GRANT CREATE ON DATABASE seconddb TO outsider; GRANT outsider TO master");

        for (int run = 0; run < 2; run++) {
            ContainerExec.Result functions = exec(untrustedContainerId,
                    new String[]{"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER},
                    60);
            assertEquals(0, functions.exitCode(), functions.stderr());
            ContainerExec.Result controls = exec(untrustedContainerId, new String[]{"sh", "-c",
                    RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", MASTER_USER}, 60);
            assertEquals(0, controls.exitCode(), controls.stderr());
        }
        String controls = exec(untrustedContainerId, new String[]{"sh", "-c",
                "cat $(pg_config --sharedir)/extension/dblink.control"}, 30).stdout();
        assertEquals(1, controls.lines().filter(line -> line.equals("trusted = true")).count(), controls);

        execPsql(untrustedContainerId, "master", "masterdb", "CREATE EXTENSION dblink;"
                + "CREATE EXTENSION pg_stat_statements");
        assertEquals("dblink:master:false:off|pg_stat_statements:master:false:off", queryPsql(untrustedContainerId, "master",
                "masterdb", "SELECT string_agg(e.extname || ':' || e.extowner::regrole || ':' || r.rolsuper || ':'"
                        + " || current_setting('is_superuser'), '|' ORDER BY e.extname) FROM pg_extension e"
                        + " JOIN pg_roles r ON r.oid = e.extowner WHERE e.extname IN ('dblink', 'pg_stat_statements')")
                .trim());
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "CREATE DATABASE inheriteddb OWNER inherited");
        execPsql(untrustedContainerId, "inherited", "inheriteddb", "CREATE EXTENSION dblink");
        execPsql(untrustedContainerId, "master", "masterdb", "BEGIN; SET ROLE switched; CREATE EXTENSION IF NOT EXISTS"
                + " dblink; COMMIT");

        String refusal = "ERROR:  permission denied to create extension";
        assertRefused(untrustedContainerId, "outsider", "openedb", "CREATE EXTENSION dblink", refusal);
        assertRefused(untrustedContainerId, "outsider", "openedb", "CREATE EXTENSION pg_stat_statements", refusal);
        ContainerExec.Result named = exec(untrustedContainerId, new String[]{"psql", "-v", "ON_ERROR_STOP=1",
                "-v", "VERBOSITY=verbose", "-U", "outsider", "-d", "openedb", "-c", "CREATE EXTENSION dblink"}, 30);
        assertTrue(named.stderr().contains("ERROR:  42501: permission denied to create extension \"dblink\"\n"),
                named.stderr());
        assertTrue(named.stderr().contains("HINT:  Must be superuser to create this extension.\n"),
                named.stderr());
        assertRefused(untrustedContainerId, "outsider", "pooldb", "CREATE EXTENSION dblink", refusal);
        assertRefused(untrustedContainerId, "master", "seconddb", "SET ROLE outsider; CREATE EXTENSION dblink",
                refusal);
        assertEquals("0", queryPsql(untrustedContainerId, MASTER_USER, "seconddb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());
        assertEquals("0", queryPsql(untrustedContainerId, MASTER_USER, "openedb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());
        assertEquals("0", queryPsql(untrustedContainerId, MASTER_USER, "pooldb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());

        // Trusted extensions keep their own rule, and a role that is not a member gains nothing by it.
        execPsql(untrustedContainerId, "outsider", "openedb", "CREATE EXTENSION pg_trgm");
        execPsql(untrustedContainerId, "master", "seconddb", "SET ROLE outsider; CREATE EXTENSION pg_trgm");
        assertRefused(untrustedContainerId, "master", "masterdb", "CREATE EXTENSION file_fdw",
                "ERROR:  permission denied to create extension \"file_fdw\"");
        assertRefused(untrustedContainerId, "master", "masterdb", "CREATE ROLE escalated SUPERUSER",
                "ERROR:  permission denied");
        assertEquals("f", queryPsql(untrustedContainerId, MASTER_USER, "postgres",
                "SELECT rolsuper FROM pg_roles WHERE rolname = 'master'").trim());

        // A member dropped from rds_superuser is refused on its next command.
        execPsql(untrustedContainerId, MASTER_USER, "postgres", "REVOKE rds_superuser FROM master;"
                + "REVOKE switched FROM master");
        execPsql(untrustedContainerId, MASTER_USER, "masterdb", "DROP EXTENSION dblink");
        assertRefused(untrustedContainerId, "master", "masterdb", "CREATE EXTENSION dblink", refusal);
        // The guard cannot be switched off or changed by the role it restricts.
        assertRefused(untrustedContainerId, "outsider", "openedb", "ALTER EVENT TRIGGER floci_extension_guard DISABLE",
                "ERROR:  must be owner of event trigger floci_extension_guard");
    }

    /**
     * The guard judges the role the command runs as, so a SECURITY DEFINER function installs an untrusted
     * extension for its owner's standing, not its caller's.
     */
    @Test
    void guardJudgesTheCurrentRoleInsideASecurityDefinerFunction() throws Exception {
        definerContainerId = startPostgresContainer("floci-test-pg-definer");
        waitForPostgresReady(definerContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(definerContainerId, MASTER_USER, "postgres", "CREATE ROLE rds_superuser NOLOGIN;"
                + "CREATE ROLE definer_member LOGIN; GRANT rds_superuser TO definer_member;"
                + "CREATE ROLE caller_outsider LOGIN; CREATE ROLE definer_outsider LOGIN;"
                + "CREATE ROLE caller_member LOGIN; GRANT rds_superuser TO caller_member");
        execPsql(definerContainerId, MASTER_USER, "postgres", "CREATE DATABASE memberdb OWNER definer_member");
        execPsql(definerContainerId, MASTER_USER, "postgres", "CREATE DATABASE outsiderdb OWNER definer_outsider");
        ContainerExec.Result functions = exec(definerContainerId,
                new String[]{"sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER}, 60);
        assertEquals(0, functions.exitCode(), functions.stderr());
        ContainerExec.Result controls = exec(definerContainerId, new String[]{"sh", "-c",
                RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", MASTER_USER}, 60);
        assertEquals(0, controls.exitCode(), controls.stderr());

        String createFunction = "CREATE FUNCTION install_dblink() RETURNS void LANGUAGE plpgsql SECURITY DEFINER"
                + " AS $$ BEGIN CREATE EXTENSION dblink; END $$; GRANT EXECUTE ON FUNCTION install_dblink() TO ";
        execPsql(definerContainerId, "definer_member", "memberdb", createFunction + "caller_outsider");
        execPsql(definerContainerId, "caller_outsider", "memberdb", "SELECT install_dblink()");
        assertEquals("definer_member", queryPsql(definerContainerId, MASTER_USER, "memberdb",
                "SELECT extowner::regrole FROM pg_extension WHERE extname = 'dblink'").trim());

        execPsql(definerContainerId, "definer_outsider", "outsiderdb", createFunction + "caller_member");
        assertRefused(definerContainerId, "caller_member", "outsiderdb", "SELECT install_dblink()",
                "ERROR:  permission denied to create extension \"dblink\"");
        assertEquals("0", queryPsql(definerContainerId, MASTER_USER, "outsiderdb",
                "SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'").trim());
    }

    /**
     * A rotation's statement goes through psql, which runs a backslash command it finds outside a literal. The master
     * may turn standard_conforming_strings off for its own role, and then a backslash escapes the quote after it.
     */
    @Test
    void aRotationSetsAPasswordWithABackslashExactlyWhenTheRoleTurnsStandardConformingStringsOff() throws Exception {
        rotationContainerId = startPostgresContainer("floci-test-pg-rotation");
        waitForPostgresReady(rotationContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(rotationContainerId, MASTER_USER, "postgres",
                "ALTER ROLE " + MASTER_USER + " SET standard_conforming_strings = off");
        String password = "a\\';\\! touch /tmp/escaped #";

        createManager().rotateMasterPassword("floci-test-pg-rotation", rotationContainerId, DatabaseEngine.POSTGRES,
                MASTER_USER, MASTER_PASSWORD, password);

        assertEquals(1, exec(rotationContainerId, new String[]{"test", "-e", "/tmp/escaped"}, 10).exitCode(),
                "psql ran the shell command after the password's quote");
        // Loopback is trusted in the image, so log in over the container's own address, which asks for the password.
        String addresses = exec(rotationContainerId, new String[]{"hostname", "-i"}, 10).stdout().trim();
        String[] login = {"psql", "-h", addresses.split("\\s+")[0], "-U", MASTER_USER, "-d", "postgres", "-tAc", "SELECT 1"};
        ContainerExec.Result rotated = ContainerExec.run(dockerClient, rotationContainerId, login,
                List.of("PGPASSWORD=" + password), 30);
        assertEquals(0, rotated.exitCode(), rotated.stderr());
        assertNotEquals(0, ContainerExec.run(dockerClient, rotationContainerId, login,
                List.of("PGPASSWORD=" + MASTER_PASSWORD), 30).exitCode(), "The old password still logs in");
    }

    /**
     * A restore makes the bootstrap superuser of an earlier backend an RDS master, who keeps his event triggers. One
     * enabled for every session fires in those that ask for none too, from version 17 on at the sign-in.
     */
    @Test
    void theEventTriggersOfAFormerSuperuserFireInTheSessionsOfUsersAlone() throws Exception {
        String image = "postgres:17-alpine";
        dockerClient.pullImageCmd(image).start().awaitCompletion(120, TimeUnit.SECONDS);
        triggersContainerId = startPostgresContainer("floci-test-pg-triggers", image);
        waitForPostgresReady(triggersContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(triggersContainerId, MASTER_USER, DB_NAME, "CREATE ROLE former SUPERUSER LOGIN;"
                + "ALTER DATABASE " + DB_NAME + " SET default_transaction_isolation = 'repeatable read';"
                + "GRANT CREATE ON SCHEMA public TO former; CREATE TABLE fired(by text, event text);"
                + "GRANT ALL ON fired TO PUBLIC");
        execPsql(triggersContainerId, "former", DB_NAME, "CREATE FUNCTION watch() RETURNS event_trigger"
                + " LANGUAGE plpgsql AS $$ BEGIN INSERT INTO public.fired VALUES (current_user, tg_event); END $$;"
                + "CREATE EVENT TRIGGER plain ON ddl_command_end EXECUTE FUNCTION watch();"
                + "CREATE EVENT TRIGGER replica ON ddl_command_end EXECUTE FUNCTION watch();"
                + "CREATE EVENT TRIGGER signin ON login EXECUTE FUNCTION watch();"
                + "ALTER EVENT TRIGGER replica ENABLE REPLICA; ALTER EVENT TRIGGER signin ENABLE ALWAYS");
        execPsql(triggersContainerId, MASTER_USER, DB_NAME, "ALTER ROLE former NOSUPERUSER");
        assertEquals("login\n", queryPsql(triggersContainerId, "former", DB_NAME,
                "SELECT DISTINCT event FROM fired WHERE by = '" + MASTER_USER + "'"), "what must not go on");
        execPsql(triggersContainerId, "former", DB_NAME, "DELETE FROM fired");

        for (int run = 0; run < 2; run++) {
            asFloci(triggersContainerId, " -c event_triggers=off", "sh", "-c",
                    RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER);
        }
        asFloci(triggersContainerId, "", "psql", "-v", "ON_ERROR_STOP=1", "-U", MASTER_USER, "-d", DB_NAME, "-c",
                "CREATE TABLE public.of_floci(a int)");

        assertEquals("plain:admin:O|replica:admin:D|signin:admin:O", asFloci(triggersContainerId, "", "psql", "-U",
                MASTER_USER, "-d", DB_NAME, "-tAc", "SELECT string_agg(evtname || ':' || evtowner::regrole || ':' || evtenabled::text, '|'"
                        + " ORDER BY evtname) FROM pg_event_trigger WHERE evtname !~ '^floci_'").trim());
        execPsql(triggersContainerId, "former", DB_NAME, "CREATE TABLE of_former(a int)");
        assertEquals("former:ddl_command_end|former:login", queryPsql(triggersContainerId, "former", DB_NAME,
                "SELECT string_agg(DISTINCT by || ':' || event, '|') FROM fired").trim());
        assertRefused(triggersContainerId, "former", DB_NAME, "ALTER EVENT TRIGGER plain DISABLE",
                "ERROR:  must be owner of event trigger plain");
        execPsql(triggersContainerId, "former", DB_NAME, "DROP FUNCTION watch() CASCADE");
        assertEquals("0", queryPsql(triggersContainerId, "former", DB_NAME,
                "SELECT count(*) FROM pg_event_trigger WHERE evtname !~ '^floci_'").trim());
    }

    /**
     * Before version 16 a role with CREATEROLE may grant every role that is no superuser. A routine and a view that
     * belong to such a role have its rights.
     */
    @Test
    void noRoleButTheSuperuserGetsTheRolesThatReachTheServersFiles() throws Exception {
        String image = "postgres:15-alpine";
        dockerClient.pullImageCmd(image).start().awaitCompletion(120, TimeUnit.SECONDS);
        filesContainerId = startPostgresContainer("floci-test-pg-files", image);
        waitForPostgresReady(filesContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(filesContainerId, MASTER_USER, DB_NAME, "CREATE ROLE rds_superuser;"
                + "CREATE ROLE master LOGIN CREATEROLE; GRANT rds_superuser TO master;"
                + "ALTER DATABASE " + DB_NAME + " SET default_transaction_isolation = 'serializable';"
                + "GRANT CREATE ON SCHEMA public TO PUBLIC");
        execPsql(filesContainerId, "master", DB_NAME, "GRANT pg_execute_server_program TO master;"
                + "CREATE ROLE gone CREATEROLE; GRANT gone TO master; CREATE ROLE reader LOGIN; SET ROLE gone;"
                + "GRANT pg_read_server_files TO reader; RESET ROLE; DROP ROLE gone");
        execPsql(filesContainerId, "master", DB_NAME, "CREATE FUNCTION run(\"an arg\" int) RETURNS void"
                + " LANGUAGE plpgsql SECURITY DEFINER AS $$ BEGIN COPY (SELECT 1) TO PROGRAM 'cat > /dev/null'; END $$;"
                + "CREATE VIEW \"All roles\" AS SELECT rolname FROM pg_authid;"
                + "ALTER FUNCTION run(int) OWNER TO pg_execute_server_program;"
                + "ALTER VIEW \"All roles\" OWNER TO pg_execute_server_program");
        execPsql(filesContainerId, "master", DB_NAME, "SELECT run(1)");

        for (int run = 0; run < 2; run++) {
            execPsql(filesContainerId, MASTER_USER, DB_NAME, RdsContainerManager.postgresServerFileRolesSql());
            ContainerExec.Result databases = exec(filesContainerId, new String[]{"sh", "-c",
                    RdsContainerManager.postgresDatabaseFunctionsScript(), "sh", MASTER_USER}, 60);
            assertEquals(0, databases.exitCode(), databases.stderr());
        }

        assertEquals("0", queryPsql(filesContainerId, MASTER_USER, DB_NAME, "SELECT count(*) FROM pg_auth_members "
                + "WHERE roleid::regrole::text LIKE '%server%'").trim());
        String program = "ERROR:  must be superuser or ";
        assertRefused(filesContainerId, "master", DB_NAME, "COPY (SELECT 1) TO PROGRAM 'cat > /dev/null'", program);
        assertRefused(filesContainerId, "master", DB_NAME, "SELECT run(1)", program);
        assertRefused(filesContainerId, "master", DB_NAME, "TABLE \"All roles\"",
                "ERROR:  permission denied for table pg_authid");
        execPsql(filesContainerId, "master", DB_NAME, "DROP FUNCTION run(int); DROP VIEW \"All roles\"");
        for (String role : List.of("pg_execute_server_program", "pg_read_server_files", "pg_write_server_files")) {
            assertRefused(filesContainerId, "master", DB_NAME, "GRANT " + role + " TO master",
                    "ERROR:  must be superuser to alter superusers");
            assertRefused(filesContainerId, "master", DB_NAME, "SET ROLE " + role, "ERROR:  permission denied");
        }
    }

    /**
     * PostgreSQL runs the script as the bootstrap superuser. The trigger {@code start} fires behind Floci's own,
     * resets the session and creates an extension itself, neither of which must bring it back into the script.
     */
    @ParameterizedTest
    @ValueSource(strings = {"postgres:13-alpine", "postgres:17-alpine"})
    void noEventTriggerOfAFormerSuperuserRunsInTheScriptOfAnExtension(String image) throws Exception {
        dockerClient.pullImageCmd(image).start().awaitCompletion(120, TimeUnit.SECONDS);
        scriptsContainerId = startPostgresContainer("floci-test-pg-scripts", image);
        waitForPostgresReady(scriptsContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(scriptsContainerId, MASTER_USER, DB_NAME, "CREATE ROLE rds_superuser;"
                + "CREATE ROLE former SUPERUSER LOGIN; GRANT rds_superuser TO former;"
                + "GRANT CREATE ON SCHEMA public TO former; CREATE TABLE fired(by text, event text, tag text);"
                + "GRANT ALL ON fired TO PUBLIC");
        execPsql(scriptsContainerId, "former", DB_NAME, "CREATE FUNCTION watch() RETURNS event_trigger"
                + " LANGUAGE plpgsql AS $$ BEGIN INSERT INTO public.fired VALUES (current_user, tg_event, tg_tag);"
                + " IF EXISTS (SELECT FROM pg_event_trigger WHERE evtenabled = 'R') THEN RESET ALL;"
                + " IF NOT EXISTS (SELECT FROM pg_extension WHERE extname = 'hstore') THEN CREATE EXTENSION hstore;"
                + " END IF; END IF; END $$;"
                + "CREATE EVENT TRIGGER start ON ddl_command_start EXECUTE FUNCTION watch();"
                + "CREATE EVENT TRIGGER stop ON ddl_command_end EXECUTE FUNCTION watch();"
                + "CREATE EVENT TRIGGER never ON ddl_command_end EXECUTE FUNCTION watch();"
                + "ALTER EVENT TRIGGER never DISABLE");
        execPsql(scriptsContainerId, MASTER_USER, DB_NAME, "ALTER ROLE former NOSUPERUSER");
        asFloci(scriptsContainerId, "", "sh", "-c", RdsContainerManager.postgresDatabaseFunctionsScript(), "sh",
                MASTER_USER);
        execPsql(scriptsContainerId, MASTER_USER, DB_NAME, "TRUNCATE fired");

        execPsql(scriptsContainerId, "former", DB_NAME, "CREATE EXTENSION cube VERSION '1.2'");
        execPsql(scriptsContainerId, "former", DB_NAME, "ALTER EXTENSION cube UPDATE");
        assertRefused(scriptsContainerId, "former", DB_NAME, "CREATE EXTENSION file_fdw",
                "ERROR:  permission denied to create extension \"file_fdw\"");
        execPsql(scriptsContainerId, "former", DB_NAME, "CREATE TABLE of_former(a int)");

        assertEquals("former:ddl_command_start:CREATE EXTENSION|former:ddl_command_start:ALTER EXTENSION"
                        + "|former:ddl_command_start:CREATE TABLE|former:ddl_command_end:CREATE TABLE",
                queryPsql(scriptsContainerId, MASTER_USER, DB_NAME,
                        "SELECT string_agg(by || ':' || event || ':' || tag, '|' ORDER BY ctid) FROM fired").trim());
        assertEquals("never:D|start:O|stop:O", queryPsql(scriptsContainerId, MASTER_USER, DB_NAME,
                "SELECT string_agg(evtname || ':' || evtenabled::text, '|' ORDER BY evtname) FROM pg_event_trigger"
                        + " WHERE evtname !~ '^floci_'").trim());
    }

    /** A snapshot of an earlier version in a backend of today, while its roles try to sign in all through. */
    @ParameterizedTest
    @ValueSource(strings = {"postgres:13-alpine", "postgres:17-alpine"})
    void aRestoreRunsNoFunctionOfAUserAsTheSuperuserAndLetsNobodyInBeforeItsEnd(String image) throws Exception {
        dockerClient.pullImageCmd(image).start().awaitCompletion(120, TimeUnit.SECONDS);
        formerContainerId = startPostgresContainer("floci-test-pg-former", image);
        waitForPostgresReady(formerContainerId, MASTER_USER, DB_NAME, 60);
        execPsql(formerContainerId, MASTER_USER, DB_NAME, OF_A_FORMER_SUPERUSER);
        restoredContainerId = startPostgresContainer("floci-test-pg-restored", image, "rdsadmin");
        waitForPostgresReady(restoredContainerId, "rdsadmin", DB_NAME, 60);
        execPsql(restoredContainerId, "rdsadmin", "postgres", "CREATE ROLE admin LOGIN");
        RdsContainerManager manager = managerOfRdsadmin(restoredContainerId);
        String dump = manager.createPostgresSnapshot(formerContainerId, MASTER_USER);

        CompletableFuture<ContainerExec.Result> signIns = CompletableFuture.supplyAsync(() -> exec(restoredContainerId,
                new String[]{"sh", "-c", "until [ -e /tmp/restored ]; do for role in admin former; do"
                        + " psql -U $role -d postgres -tAc \"SELECT count(*) FROM pg_namespace"
                        + " WHERE nspname ~ '^floci_[0-9a-f]{16}'\" 2>/dev/null || echo refused; done; done"}, 120));
        try {
            manager.restorePostgresSnapshot(restoredContainerId, MASTER_USER, dump);
        } finally {
            exec(restoredContainerId, new String[]{"touch", "/tmp/restored"}, 30);
        }

        assertEquals(Set.of("refused", "0"), Set.copyOf(signIns.get(60, TimeUnit.SECONDS).stdout().lines().toList()),
                "nobody signs in while there is something of the restore");
        assertEquals("1:2,2:4|3|3|6|large|0|watching:rdsadmin:O"
                        + "|admin:false:true:true,floci_reader:false:true:false,former:false:true:true|0",
                queryPsql(restoredContainerId, MASTER_USER, DB_NAME, RESTORED).trim());
        assertRefused(restoredContainerId, MASTER_USER, DB_NAME, "INSERT INTO sums VALUES (100)",
                "ERROR:  new row for relation \"sums\" violates check constraint \"small\"");
        assertRefused(restoredContainerId, MASTER_USER, DB_NAME, "INSERT INTO sums VALUES (0)",
                "ERROR:  value for domain positive violates check constraint \"positive_check\"");
    }

    @Test
    void aRestoreEndsWhereAFunctionPutsAnotherTableInThePlaceOfOneAndNobodySignsInAfterwards() throws Exception {
        swappedContainerId = startPostgresContainer("floci-test-pg-swapped", IMAGE, "rdsadmin");
        waitForPostgresReady(swappedContainerId, "rdsadmin", DB_NAME, 60);
        RdsContainerManager manager = managerOfRdsadmin(swappedContainerId);

        String failure = assertThrows(RuntimeException.class,
                () -> manager.restorePostgresSnapshot(swappedContainerId, MASTER_USER, SWAPPING_DUMP)).getMessage();

        assertTrue(failure.contains("table s.of_bob of the dump is not there any more"), failure);
        ContainerExec.Result signIn = exec(swappedContainerId,
                new String[]{"psql", "-U", MASTER_USER, "-d", "postgres", "-c", "SELECT 1"}, 30);
        assertTrue(signIn.stderr().contains("role \"admin\" is not permitted to log in"), signIn.stderr());
    }

    @Test
    void whatAFunctionDoesWhileItsOwnersRowsGoInReachesNeitherOthersNorTheNextStatement() throws Exception {
        reachingContainerId = startPostgresContainer("floci-test-pg-reaching", IMAGE, "rdsadmin");
        waitForPostgresReady(reachingContainerId, "rdsadmin", DB_NAME, 60);

        managerOfRdsadmin(reachingContainerId).restorePostgresSnapshot(reachingContainerId, MASTER_USER, REACHING_DUMP);

        assertEquals("rows of Bob's 0, function in Bob's schema f, file of the server f, command of psql f, 1, Zoë",
                queryPsql(reachingContainerId, "rdsadmin", "postgres", """
                        SELECT format('rows of Bob''s %s, function in Bob''s schema %s, file of the server %s, '
                                || 'command of psql %s, %s, %s',
                            (SELECT count(*) FROM closed.reached), to_regproc('s.made') IS NOT NULL,
                            (pg_stat_file('written', true)).size IS NOT NULL,
                            (pg_stat_file('/tmp/ran', true)).size IS NOT NULL,
                            (SELECT acted FROM s.acting), (SELECT name FROM s.after))
                        """).trim());
    }

    /** One that knows the container as a start leaves it, with {@code rdsadmin} for the bootstrap superuser. */
    private RdsContainerManager managerOfRdsadmin(String containerId) {
        RdsContainerManager manager = spy(createManager());
        doReturn("rdsadmin").when(manager).postgresSuperuser(containerId, MASTER_USER);
        return manager;
    }

    /** Runs {@code cmd} in the container with the settings of Floci's superuser sessions. */
    private String asFloci(String containerId, String options, String... cmd) {
        List<String> command = new ArrayList<>(List.of("env",
                PostgresSuperuserSession.ENVIRONMENT_WITHOUT_TRIGGERS + options));
        command.addAll(List.of(cmd));
        ContainerExec.Result result = exec(containerId, command.toArray(String[]::new), 60);
        assertEquals(0, result.exitCode(), result.stderr());
        return result.stdout();
    }

    private void assertRefused(String user, String sql, String error) {
        assertRefused(slotContainerId, user, DB_NAME, sql, error);
    }

    private void assertRefused(String containerId, String user, String database, String sql, String error) {
        ContainerExec.Result result = exec(containerId,
                new String[]{"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", database, "-c", sql}, 30);
        assertEquals(1, result.exitCode(), result.stdout());
        assertTrue(result.stderr().startsWith(error), result.stderr());
    }

    private String startPostgresContainer(String name) {
        return startPostgresContainer(name, IMAGE);
    }

    private String startPostgresContainer(String name, String image) {
        return startPostgresContainer(name, image, MASTER_USER);
    }

    private String startPostgresContainer(String name, String image, String superuser) {
        removeContainerByName(name);

        ExposedPort pgPort = ExposedPort.tcp(PG_PORT);
        CreateContainerResponse container = dockerClient.createContainerCmd(image)
                .withName(name)
                .withExposedPorts(pgPort)
                .withHostConfig(HostConfig.newHostConfig()
                        .withPortBindings(new Ports(pgPort, Ports.Binding.empty())))
                .withEnv(
                        "POSTGRES_USER=" + superuser,
                        "POSTGRES_PASSWORD=" + MASTER_PASSWORD,
                        "POSTGRES_DB=" + DB_NAME,
                        "POSTGRES_HOST_AUTH_METHOD=md5"
                )
                .withCmd("postgres", "-c", "wal_level=logical")
                .exec();

        dockerClient.startContainerCmd(container.getId()).exec();
        return container.getId();
    }

    private void waitForPostgresReady(String containerId, String user, String dbName, int maxSeconds) {
        String[] cmd = {"psql", "-h", "127.0.0.1", "-U", user, "-d", dbName, "-c", "SELECT 1"};
        await().alias("PostgreSQL ready within " + maxSeconds + "s")
                .atMost(Duration.ofSeconds(maxSeconds)).pollDelay(Duration.ZERO).pollInterval(Duration.ofSeconds(1))
                .ignoreExceptions()
                .until(() -> exec(containerId, cmd, 5).exitCode() == 0);
    }

    private void execPsql(String containerId, String user, String db, String sql) throws Exception {
        String[] cmd = {"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", db, "-c", sql};
        ContainerExec.Result result = exec(containerId, cmd, 30);
        if (result.exitCode() != 0) {
            throw new RuntimeException("psql exec failed (exit " + result.exitCode() + "): "
                    + result.stderr() + " | " + result.stdout());
        }
    }

    private String queryPsql(String containerId, String user, String db, String sql) throws Exception {
        String[] cmd = {"psql", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", db, "-tAc", sql};
        ContainerExec.Result result = exec(containerId, cmd, 30);
        if (result.exitCode() != 0) {
            throw new RuntimeException("psql query failed (exit " + result.exitCode() + "): "
                    + result.stderr() + " | " + result.stdout());
        }
        return result.stdout();
    }

    private ContainerExec.Result exec(String containerId, String[] cmd, int timeoutSeconds) {
        return ContainerExec.run(dockerClient, containerId, cmd, timeoutSeconds);
    }

    private RdsContainerManager createManager() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        return new RdsContainerManager(
                mock(ContainerBuilder.class),
                lifecycleManager,
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(EmulatorConfig.class),
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
    }

    private void removeContainer(String containerId) {
        if (containerId == null || dockerClient == null) {
            return;
        }
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
        } catch (DockerException ignored) {
            // already stopped or gone
        }
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
        } catch (DockerException ignored) {
            // already removed
        }
    }

    private void removeContainerByName(String name) {
        try {
            List<Container> containers = dockerClient
                    .listContainersCmd()
                    .withShowAll(true)
                    .withNameFilter(List.of(name))
                    .exec();
            for (Container c : containers) {
                removeContainer(c.getId());
            }
        } catch (DockerException ignored) {
            // best effort
        }
    }
}
