package io.floci.aws.services.rds.container;

import io.floci.aws.core.common.PostgresSuperuserSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where the statements of a dump come to stand; what the script does in PostgreSQL needs a server. */
class PostgresRestorePlanTest {

    private static final String PREFIX = "floci_0a1b";
    private static final PostgresRestorePlan.Additions ADDITIONS = new PostgresRestorePlan.Additions(
            "SELECT 'added to the roles';", "SELECT 'added to a database';", "SELECT 'added to a schema';",
            "SELECT 'added to the end';", false);
    private static final String TABLES = """
            CREATE TABLE s.t (a integer);
            ALTER TABLE s.t OWNER TO alice;
            CREATE TABLE s.u (a integer);
            ALTER TABLE s.u OWNER TO bob;
            """;
    private static final String ROWS = """
            COPY s.t (a) FROM stdin;
            1
            \\.
            """;

    /** What may call a function of a user goes over the owner's connection, all else while these have no body. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            CREATE FUNCTION s.f() RETURNS integer LANGUAGE sql AS $$ SELECT 1 $$; | superuser, quiet
            CREATE TABLE s.p (a integer) PARTITION BY LIST (s.f(1)); | superuser, quiet
            GRANT SELECT ON TABLE s.t TO bob; | superuser, quiet
            SELECT pg_catalog.setval('s.q', 1, true); | superuser, quiet
            CREATE TRIGGER g BEFORE INSERT ON s.t FOR EACH ROW EXECUTE FUNCTION s.g(); | superuser, quiet
            ALTER TABLE s.t ENABLE ROW LEVEL SECURITY; | superuser, quiet
            COMMENT ON CONSTRAINT c ON s.t IS 'c'; | superuser, quiet
            CREATE INDEX i ON s.t USING btree (s.f(a)) WHERE (s.f(a) > 1); | owner of s.t
            CREATE UNIQUE INDEX "I i" ON ONLY s.t USING btree (a); | owner of s.t
            ALTER TABLE ONLY s.t ADD CONSTRAINT k PRIMARY KEY (a); | owner of s.t
            ALTER TABLE ONLY s.t ADD CONSTRAINT k UNIQUE (a); | owner of s.t
            ALTER TABLE ONLY s.t ADD CONSTRAINT k EXCLUDE USING gist (a WITH =); | owner of s.t
            ALTER TABLE ONLY s.t ADD CONSTRAINT k FOREIGN KEY (a) REFERENCES s.u(a) ON DELETE CASCADE; | owner of s.t
            ALTER TABLE s.t ADD CONSTRAINT k FOREIGN KEY (a, "b)") REFERENCES s.u("(", b) NOT VALID; | owner of s.t
            CREATE EVENT TRIGGER e ON ddl_command_end EXECUTE FUNCTION s.e(); | superuser, loud
            """)
    void eachStatementRunsInTheSessionItMayRunIn(String statement, String session) {
        assertEquals(List.of(session), sessionsOf(statement, script(TABLES + ROWS + statement + "\n")));
    }

    @Test
    void theRowsAreTheOwnersAndByteForByteWhatTheDumpHas() {
        String rows = "\u00E9\\t\u0081\n\\\\.\n";

        String script = script(TABLES + "COPY s.t (a) FROM stdin;\n" + rows + "\\.\n");

        assertTrue(script.contains("\nCOPY s.t (a) FROM stdin;\n" + rows + "\\.\n"), script);
        assertEquals(List.of("owner of s.t"), sessionsOf("COPY s.t (a) FROM stdin;", script));
    }

    @Test
    void aMaterializedViewGetsItsRowsLastAndOneItsOwnerCannotFillEndsNoRestore() {
        String script = script(TABLES + ROWS + """
                CREATE MATERIALIZED VIEW s.late AS SELECT a FROM s.t GROUP BY a WITH NO DATA;
                CREATE INDEX of_view ON s.late USING btree (a);
                REFRESH MATERIALIZED VIEW s.late;
                ALTER TABLE ONLY s.t ADD CONSTRAINT k FOREIGN KEY (a) REFERENCES s.u(a);
                """);

        String refresh = "DO $floci_0a1b$ BEGIN REFRESH MATERIALIZED VIEW s.late; EXCEPTION WHEN OTHERS THEN"
                + " RAISE WARNING 'materialized view % has no rows: %', E's.late', SQLERRM; END $floci_0a1b$;";
        assertEquals(List.of("owner of s.late"), sessionsOf(refresh, script));
        assertInOrder(script, "CREATE MATERIALIZED VIEW s.late", "ADD CONSTRAINT k FOREIGN KEY",
                "CREATE INDEX of_view", refresh);
    }

    /** A restore ends without its end only where rows themselves cannot be had. */
    @Test
    void anIndexItsOwnerMayNotMakeIsLeftOutWithAllThatNamesIt() {
        String script = script(TABLES + ROWS + """
                CREATE INDEX i ON s.t USING btree (s.f(a));
                CREATE INDEX part ON s.u USING btree (s.f(a));
                ALTER TABLE s.t CLUSTER ON i;
                ALTER INDEX s.i ATTACH PARTITION s.part;
                COMMENT ON INDEX s.i IS 'a % b';
                COMMENT ON TABLE s.t IS 'c';
                """);

        for (String index : List.of("CREATE INDEX i ON s.t USING btree (s.f(a));|s.t",
                "CREATE INDEX part ON s.u USING btree (s.f(a));|s.u")) {
            String[] parts = index.split("\\|");
            String made = "DO $floci_0a1b$ BEGIN " + parts[0] + " EXCEPTION WHEN insufficient_privilege THEN RAISE"
                    + " WARNING 'an index of % is left out: %', E'" + parts[1] + "', SQLERRM; END $floci_0a1b$;";
            assertEquals(List.of("owner of " + parts[1]), sessionsOf(made, script), script);
        }
        for (String naming : List.of("ALTER TABLE s.t CLUSTER ON i;", "ALTER INDEX s.i ATTACH PARTITION s.part;",
                "COMMENT ON INDEX s.i IS 'a % b';")) {
            assertTrue(script.contains("\nDO $floci_0a1b$ BEGIN " + naming + " EXCEPTION WHEN undefined_table OR"
                    + " undefined_object THEN RAISE WARNING '%', SQLERRM; END $floci_0a1b$;\n"), naming + script);
        }
        assertTrue(script.contains("\nCOMMENT ON TABLE s.t IS 'c';\n"), script);
    }

    @Test
    void aDatabaseIsLoadedInTheOrderThatRunsNoFunctionOfAUserAsTheSuperuser() {
        assertInOrder(script(TABLES + ROWS + "CREATE INDEX i ON s.t USING btree (a);\n"
                        + "GRANT SELECT ON TABLE s.t TO bob;\n"),
                "\\connect -reuse-previous=on \"dbname='app' user='rdsadmin'\"",
                "SELECT 'added to a database';", "SELECT floci_0a1b.quiet();", "CREATE TABLE s.t",
                "GRANT SELECT ON TABLE s.t", "SELECT 'added to a schema';", "INSERT INTO floci_0a1b.tables",
                "SELECT floci_0a1b.hide_checks();", "SELECT floci_0a1b.prepare(false);",
                "SELECT floci_0a1b.open();", "\\connect - :floci_0a1b_role", "COPY s.t",
                "\\connect -reuse-previous=on \"dbname='app'", "SELECT floci_0a1b.close();",
                "SELECT floci_0a1b.closed();", "SELECT floci_0a1b.prepare(true);", "CREATE INDEX i",
                "SELECT floci_0a1b.closed();", "SELECT floci_0a1b.show_checks();",
                "SELECT floci_0a1b.drop_roles();", "SELECT floci_0a1b.loud();", "DROP SCHEMA floci_0a1b CASCADE;");
    }

    /** Between two of its own the owner of the first would sign in again, and each new session takes its time. */
    @Test
    void theStatementsOfAnOwnerFollowEachOther() {
        String script = script(TABLES + "CREATE TABLE s.v (a integer);\nALTER TABLE s.v OWNER TO alice;\n"
                + ROWS + ROWS.replace("s.t", "s.u") + ROWS.replace("s.t", "s.v"));

        assertInOrder(script, "COPY s.t", "COPY s.v", "COPY s.u");
        assertTrue(script.contains("VALUES (0,E's.t',NULL),(1,E's.v',NULL),(2,E's.u',NULL);"), script);
    }

    /** It asks for a sort of rows a role may see alone, and all of them met it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ALTER TABLE s.t ADD CONSTRAINT c CHECK (s.f(a)); |\
             ALTER TABLE s.t ADD CONSTRAINT c CHECK (s.f(a)) NOT VALID;
            ALTER TABLE s.t ADD CONSTRAINT c CHECK (s.f(a)) NOT VALID; | ''
            ALTER TABLE s.t ADD CONSTRAINT c CHECK (s.f(a)) NOT ENFORCED; | ''
            """)
    void aCheckTheDumpAddsAfterTheRowsIsNotAsked(String statement, String unasked) {
        String script = script(TABLES + ROWS + statement + "\n");

        assertEquals(!unasked.isEmpty(), script.contains("SET convalidated = true"), script);
        assertInOrder(script, unasked.isEmpty() ? statement : "BEGIN;\n" + unasked + "\nUPDATE");
    }

    /** A function of the one before may have left others, which decide how psql reads the next statement. */
    @Test
    void theSettingsOfTheDumpComeAgainBeforeEachStatementOfAnOwner() {
        String script = script("SET standard_conforming_strings = on;\nSELECT pg_catalog.set_config('search_path', '',"
                + " false);\n" + TABLES + "SET default_tablespace = 'fast';\n" + ROWS
                + "CREATE INDEX i ON s.t USING btree (s.f(a, 'x\\'));\nCREATE INDEX j ON s.t USING btree (a);\n");

        String settings = "SET standard_conforming_strings = on;\n"
                + "SELECT pg_catalog.set_config('search_path', '', false);\n";
        String again = "\\endif\n\\if :floci_0a1b_discards\nDISCARD ALL;\n\\endif\n" + settings
                + "SET default_tablespace = 'fast';\n";
        assertInOrder(script, "SELECT floci_0a1b.quiet();\n" + settings + "CREATE TABLE s.t", again + "COPY s.t",
                again + "DO $floci_0a1b$ BEGIN CREATE INDEX i", again + "DO $floci_0a1b$ BEGIN CREATE INDEX j");
    }

    @Test
    void noRoleSignsInBeforeTheLastDatabaseIsLoaded() {
        String script = script("""
                CREATE ROLE rdsadmin;
                ALTER ROLE rdsadmin WITH SUPERUSER LOGIN PASSWORD 'x';
                CREATE ROLE alice;
                ALTER ROLE alice WITH NOSUPERUSER LOGIN;
                CREATE TABLESPACE fast OWNER alice LOCATION '/fast';
                GRANT ALL ON TABLESPACE fast TO bob;
                \\connect template1
                ALTER DATABASE app CONNECTION LIMIT = 3;
                \\connect app
                """ + TABLES, false);

        assertFalse(script.contains("CREATE ROLE rdsadmin;"), "it is there already");
        assertInOrder(script, "BEGIN;", "ALTER ROLE rdsadmin WITH SUPERUSER LOGIN PASSWORD 'x';",
                "CREATE ROLE alice;", "ALTER ROLE alice WITH NOSUPERUSER LOGIN;", "CREATE SCHEMA floci_0a1b_roles;",
                "SELECT 'added to the roles';", "is a member of rds_superuser now",
                "NOLOGIN NOCREATEROLE NOSUPERUSER", "COMMIT;", "CREATE TABLESPACE fast", "GRANT ALL ON TABLESPACE fast",
                "dbname='template1'", "dbname='app'", "dbname='postgres'", "SELECT 'added to the end';",
                "ALTER DATABASE app CONNECTION LIMIT = 3;", "THEN ' LOGIN'");
        assertTrue(script.substring(script.lastIndexOf("\\connect")).startsWith(
                "\\connect -reuse-previous=on \"dbname='postgres' user='rdsadmin' options='"
                        + PostgresSuperuserSession.OPTIONS_WITHOUT_TRIGGERS + "'\"\n"),
                "the event triggers of that database are there by then");
    }

    /** Behind the first tablespace nothing stands in the transaction that takes LOGIN from the roles. */
    @Test
    void aRoleThatOnlySpeaksOfATablespaceStaysInTheTransaction() {
        assertInOrder(script("""
                CREATE ROLE alice;
                COMMENT ON ROLE alice IS 'has the TABLESPACE fast';
                CREATE ROLE " ON TABLESPACE x TO ";
                GRANT " ON TABLESPACE x TO " TO alice;
                CREATE ROLE zoe;
                \\connect app
                """, false), "COMMENT ON ROLE alice", "CREATE ROLE \" ON", "GRANT \" ON", "CREATE ROLE zoe;",
                "NOLOGIN NOCREATEROLE NOSUPERUSER", "COMMIT;");
    }

    /** Its functions run as him all the time, and no other role has more than he. */
    @Test
    void aMasterWhoIsTheSuperuserKeepsSuperusersAndRunsHisOwnFunctions() {
        String script = script("CREATE ROLE admin;\nALTER ROLE admin WITH SUPERUSER LOGIN;\n\\connect app\n" + TABLES
                + ROWS, true);

        assertFalse(script.contains("is a member of rds_superuser now"), script);
        assertInOrder(script, "SELECT floci_0a1b.prepare(false);\nSELECT floci_0a1b.loud_superuser();\n", "COPY s.t");
    }

    /** They belong to the superuser and fire in the sessions of users alone. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ALTER EVENT TRIGGER e OWNER TO alice; | \
            DO $floci_0a1b$ BEGIN RAISE WARNING 'event trigger % in database "%" belongs to % now', E'e', \
            pg_catalog.current_database(), current_user; END $floci_0a1b$;
            ALTER EVENT TRIGGER e ENABLE ALWAYS; | ALTER EVENT TRIGGER e ENABLE;
            ALTER EVENT TRIGGER e ENABLE REPLICA; | ALTER EVENT TRIGGER e DISABLE;
            ALTER EVENT TRIGGER e DISABLE; | ALTER EVENT TRIGGER e DISABLE;
            COMMENT ON EVENT TRIGGER e IS 'c'; | COMMENT ON EVENT TRIGGER e IS 'c';
            COMMENT ON EVENT TRIGGER floci_extension_guard IS 'c'; |\
             COMMENT ON EVENT TRIGGER floci_extension_guard_of_dump IS 'c';
            ALTER EVENT TRIGGER floci_extension_guard ENABLE ALWAYS; |\
             ALTER EVENT TRIGGER floci_extension_guard_of_dump ENABLE;
            """)
    void anEventTriggerComesBackAsRdsKeepsIt(String statement, String restored) {
        String script = script(TABLES + statement + "\n");

        assertTrue(script.contains(restored + "\n"), script);
        assertEquals(restored.equals(statement), script.contains(statement + "\n"), script);
    }

    @Test
    void anEventTriggerWithANameOfFlocisGetsAnotherOneAndTheLogTellsIt() {
        assertInOrder(script(TABLES + "CREATE EVENT TRIGGER floci_extension_guard ON login EXECUTE FUNCTION s.e();\n"),
                "DROP SCHEMA floci_0a1b CASCADE;",
                "RAISE WARNING 'event trigger % in database \"%\" is called % now', E'floci_extension_guard',"
                        + " pg_catalog.current_database(), E'floci_extension_guard_of_dump';",
                "CREATE EVENT TRIGGER floci_extension_guard_of_dump ON login EXECUTE FUNCTION s.e();");
    }

    /** PostgreSQL wants a superuser for the owner of these, and the dump has one who was. */
    @Test
    void theOwnerOfAForeignDataWrapperIsASuperuserForThatStatementAlone() {
        String owner = "ALTER FOREIGN DATA WRAPPER w OWNER TO alice;";

        assertInOrder(script(TABLES + owner + "\n"), "BEGIN;\nALTER ROLE alice SUPERUSER;\n" + owner
                + "\nALTER ROLE alice NOSUPERUSER;\nCOMMIT;\n");
    }

    @Test
    void largeObjectsStandBeforeTheGrantsThatNameThem() {
        assertInOrder(script(TABLES + ROWS + """
                SELECT pg_catalog.lo_create('4711');
                ALTER LARGE OBJECT 4711 OWNER TO alice;
                BEGIN;
                SELECT pg_catalog.lo_open('4711', 131072);
                COMMIT;
                GRANT SELECT ON LARGE OBJECT 4711 TO bob;
                """), "lo_create('4711')", "ALTER LARGE OBJECT 4711", "GRANT SELECT ON LARGE OBJECT 4711",
                "SELECT floci_0a1b.closed();", "BEGIN;\nSELECT pg_catalog.lo_open('4711', 131072);\nCOMMIT;");
    }

    /** In a database's name as psql and libpq read them, in a role's as SQL does. */
    @Test
    void aNameStaysAName() {
        String script = new String(PostgresRestorePlan.script(
                "\\connect -reuse-previous=on \"dbname='a \\\\\\'b\\' \"\"c\"\"'\"\n"
                        + "CREATE TABLE \"t ' ;\" (a integer);\n"
                        + "COPY \"t ' ;\" (a) FROM stdin;\n\\.\n", "rds admin", PREFIX, ADDITIONS),
                StandardCharsets.ISO_8859_1);

        assertInOrder(script, "\\connect -reuse-previous=on \"dbname='a \\\\\\'b\\' \"\"c\"\"' user='rds admin'\"\n",
                "VALUES (0,E'\"t '' ;\"',NULL);");
    }

    /** Where the dump turns the strings of the standard off, a backslash would end the literal of the superuser. */
    @Test
    void aBackslashInANameEndsNoLiteral() {
        assertInOrder(script("SET standard_conforming_strings = off;\nCREATE TABLE s.\"a\\',null);x;--\" (a integer);\n"
                        + "COPY s.\"a\\',null);x;--\" (a) FROM stdin;\n\\.\n"),
                "INSERT INTO floci_0a1b.tables VALUES (0,E's.\"a\\\\'',null);x;--\"',NULL);");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALTER ROLE rdsadmin WITH NOSUPERUSER LOGIN;\n",
            "CREATE TABLESPACE fast LOCATION '/fast';\nCREATE ROLE zoe;\n",
            "ALTER ROLE \"rdsadmin\" WITH NOSUPERUSER LOGIN;\n", "CREATE ROLE floci_0a1b_1;\n", "\\! x\n"})
    void aDumpThatWouldGetInTheWayIsRefused(String roles) {
        assertThrows(IllegalArgumentException.class, () -> script(roles + "\\connect app\n", false));
    }

    private static String script(String database) {
        return script("\\connect app\n" + database, false);
    }

    private static String script(String dump, boolean masterIsSuperuser) {
        PostgresRestorePlan.Additions additions = new PostgresRestorePlan.Additions(ADDITIONS.roles(),
                ADDITIONS.database(), ADDITIONS.schema(), ADDITIONS.end(), masterIsSuperuser);
        return new String(PostgresRestorePlan.script(dump, masterIsSuperuser ? "admin" : "rdsadmin", PREFIX, additions),
                StandardCharsets.ISO_8859_1);
    }

    private static void assertInOrder(String script, String... parts) {
        int at = 0;
        for (String part : parts) {
            int next = script.indexOf(part, at);
            assertTrue(next >= 0, part + "\nis not there behind what comes before it in\n" + script);
            at = next + part.length();
        }
    }

    /**
     * The sessions in which {@code statement} runs: the superuser's with the functions of users or without, or that of
     * the owner of the table that the script last asked the database for.
     */
    private static List<String> sessionsOf(String statement, String script) {
        List<String> sessions = new ArrayList<>();
        List<String> tables = new ArrayList<>();
        String functions = "loud";
        String table = null;
        // What stands in a condition only changes the connection.
        for (String line : script.replaceAll("(?s)\\\\if :floci_0a1b_turns.*?\\\\else.*?\\\\endif.*?\\\\endif\n", "")
                .split("\n")) {
            if (line.startsWith("INSERT INTO floci_0a1b.tables VALUES ")) {
                for (String row : line.substring(line.indexOf('(') + 1).split("\\),\\(")) {
                    tables.add(row.split("'")[1]);
                }
            } else if (line.equals("SELECT floci_0a1b.quiet();") || line.equals("SELECT floci_0a1b.closed();")) {
                functions = "quiet";
                table = null;
            } else if (line.equals("SELECT floci_0a1b.loud();")) {
                functions = "loud";
            } else if (line.startsWith("SELECT * FROM floci_0a1b.turn(")) {
                table = tables.get(Integer.parseInt(line.replaceAll(".*turn\\(|\\).*", "")));
            } else if (line.equals(statement) || line.startsWith("DO $floci_0a1b$ BEGIN " + statement + " EXC")) {
                sessions.add(table == null ? "superuser, " + functions : "owner of " + table);
            }
        }
        return sessions;
    }
}
