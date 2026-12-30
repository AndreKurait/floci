package io.floci.aws.services.rds.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the script says of the roles and the database; what it does in PostgreSQL needs a server. */
class PostgresDatabaseRestoreTest {

    private static final String DUMP = """
            CREATE TABLE public.t (a integer);
            ALTER TABLE public.t OWNER TO alice;
            CREATE TABLE public.own (a integer);
            ALTER TABLE public.own OWNER TO admin;
            COPY public.t (a) FROM stdin;
            1
            \\.
            GRANT SELECT ON TABLE public.t TO bob;
            CREATE EVENT TRIGGER e ON ddl_command_end EXECUTE FUNCTION public.e();
            ALTER EVENT TRIGGER e OWNER TO alice;
            """;
    private static final String ROLES = """
            CREATE ROLE admin;
            ALTER ROLE admin WITH SUPERUSER LOGIN PASSWORD 'hash of admin';
            ALTER ROLE admin SET search_path TO 'app';
            CREATE ROLE alice;
            ALTER ROLE alice WITH NOSUPERUSER LOGIN PASSWORD 'hash of alice';
            CREATE ROLE root2;
            ALTER ROLE root2 WITH SUPERUSER LOGIN;
            CREATE ROLE staff;
            GRANT staff TO alice WITH INHERIT TRUE GRANTED BY admin;
            """;

    @Test
    void nobodyGetsInBeforeAllOfItIsThere() {
        assertInOrder(script(DUMP, ROLES, "admin", true), "\nBEGIN;\n",
                "SET datacl = ARRAY[pg_catalog.makeaclitem(10, 10, 'CONNECT', false)]", "CREATE ROLE alice;",
                "\nCOMMIT;\n", "\\o\nSELECT r.oid FROM floci_0a1b_roles.created c ", "\n\\o /dev/null\n",
                "pg_terminate_backend", "CREATE TABLE public.t", "GRANT SELECT ON TABLE public.t",
                "SELECT 'after the grants';", "COPY public.t", "ALTER ROLE admin SET search_path", "\nBEGIN;\n",
                "SET datacl = (SELECT datacl FROM floci_0a1b_roles.access)", "CREATE EVENT TRIGGER e", "\nCOMMIT;\n");
    }

    /** The server compares them with the roles it has, and quotes them where it makes one. */
    @Test
    void whomTheDumpNamesTheServerLooksUp() {
        String script = script(DUMP.replace("bob", "\"b\"\" 'c'\""), "", null, false);

        assertTrue(script.contains("FROM pg_catalog.unnest(ARRAY[E'alice',E'admin_of_dump',E'b\" ''c''']"
                + "::pg_catalog.name[])"), script);
        assertTrue(script.contains("EXECUTE pg_catalog.format('CREATE ROLE %I LOGIN', missing);"), script);
        assertFalse(script.contains("CREATE ROLE alice"), script);
        assertFalse(script.matches("(?s).*[^O]SUPERUSER.*"), script);
    }

    /** Users may connect, and have made what they like, until the first transaction has ended. */
    @Test
    void theFirstStatementLeavesNoNameToTheSchemasOfUsers() {
        assertTrue(script(DUMP, ROLES, "admin", false)
                .startsWith("SET search_path = pg_catalog, pg_temp;\nSET log_min_error_statement = panic;\n"));
    }

    /** Else what a user has written would run as a superuser. */
    @Test
    void aUserWithTheNameOfASuperuserHereIsSomebodyElseUnlessHeWasOneToo() {
        Map<String, Boolean> others = Map.of("alice", true, "root2", true, "bob", true, "bob_of_dump", false);
        String dump = DUMP + "ALTER TABLE public.t2 OWNER TO root2;\n";

        String script = script(dump, ROLES, "admin", others, false);

        assertOwner(script, "public.t", "alice_of_dump");
        assertOwner(script, "public.t2", "root2");
        assertTrue(script.contains("CREATE ROLE \"alice_of_dump\";"), script);
        assertTrue(script.contains("GRANT SELECT ON TABLE public.t TO \"bob_of_dump_2\";"), script);
        // Of an earlier version's dump nobody knows who was a superuser.
        assertOwner(script(dump, "", null, others, false), "public.t2", "root2_of_dump");
    }

    /** PostgreSQL would cut a longer one, so two could become one. */
    @ParameterizedTest
    @CsvSource({"n, 60, 55", "n, 50, 50", "\u00c3\u00a9, 30, 27"})
    void theOtherNameIsNoLongerThanPostgresqlKeeps(String character, int length, int kept) {
        String name = character.repeat(length);

        String script = script("ALTER TABLE public.t OWNER TO \"" + name + "\";\n", "", null, Map.of(name, true),
                false);

        assertOwner(script, "public.t", character.repeat(kept) + "_of_dump");
    }

    /** It has no role, and what everybody may set on a server is not the dump's to say. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aParameterGrantToEverybodyCountsInANewBackendAlone(boolean isNew) {
        String grant = "GRANT SET ON PARAMETER log_duration TO PUBLIC;";

        assertEquals(isNew, script(DUMP, ROLES + grant + "\n", "admin", isNew).contains(grant));
    }

    @Test
    void whatEndsAFailedRestoreTakesTheRolesItBrought() {
        assertTrue(PostgresDatabaseRestore.cleanUpSql(List.of(16400L, 16401L)).contains("'{16400,16401}'"));
        assertTrue(PostgresDatabaseRestore.cleanUpSql(List.of()).contains("'{}'"));
        // PostgreSQL keeps a role whose rights in the database were taken out of the catalog instead of revoked.
        assertInOrder(PostgresDatabaseRestore.cleanUpSql(List.of()), "DROP OWNED BY", "DROP ROLE",
                "UPDATE pg_database SET datacl", "DROP SCHEMA");
    }

    /** A user who is there keeps his password and his groups. */
    @Test
    void aRoleOfTheSourceCountsWhereTheBackendHasItNot() {
        String script = script(DUMP, ROLES, "admin", false);

        for (String statement : new String[]{"CREATE ROLE alice;", "CREATE ROLE staff;",
                "ALTER ROLE alice WITH NOSUPERUSER LOGIN PASSWORD 'hash of alice';",
                "GRANT staff TO alice WITH INHERIT TRUE;"}) {
            assertTrue(script.contains("\\if :floci_0a1b_new\n" + statement + "\n\\endif\n"), statement + script);
        }
        assertTrue(script.contains("WHERE name = ANY (ARRAY[E'staff',E'alice']::pg_catalog.name[])"), script);
    }

    /** The backend has its superuser with the password that Floci gave him; his defaults are the user's to lose. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theSuperuserBringsHisDefaultsIntoANewBackendAlone(boolean isNew) {
        String script = script(DUMP, ROLES, "admin", isNew);

        assertEquals(isNew, script.contains("ALTER ROLE admin SET search_path TO 'app';"), script);
        assertFalse(script.contains("CREATE ROLE admin"), script);
        assertFalse(script.contains("hash of admin"), script);
    }

    /** The one of the source is the one here, and a user who has the name of this one is somebody else. */
    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"admin, admin, alice", "alice, admin_of_dump, admin",
            "null, admin_of_dump, alice"})
    void theSuperuserKeepsWhatWasHisAndNoUserIsTakenForHim(String superuser, String ofAdmin, String ofAlice) {
        String script = script(DUMP, "", superuser, false);

        assertOwner(script, "public.own", ofAdmin);
        assertOwner(script, "public.t", ofAlice);
    }

    private static void assertOwner(String script, String table, String owner) {
        assertTrue(script.matches("(?s).*\nALTER TABLE " + table + " OWNER TO \"?" + owner + "\"?;\n.*"), script);
    }

    /** Floci has made it already, maybe in another form, and no user has anything in it. */
    @Test
    void ofFlocisOwnSchemaOnlyTheRowsAreTaken() {
        String script = script("""
                CREATE SCHEMA floci_internal;
                ALTER SCHEMA floci_internal OWNER TO admin;
                CREATE TABLE floci_internal.log (a integer);
                CREATE INDEX i ON public.floci_internal USING btree (a);
                COPY floci_internal.log (a) FROM stdin;
                7
                \\.
                SELECT pg_catalog.setval('floci_internal.q', 3, true);
                GRANT ALL ON TABLE floci_internal.log TO PUBLIC;
                GRANT SELECT ON TABLE pg_catalog.pg_proc TO PUBLIC;
                CREATE TABLE public.t (floci_internal integer);
                """, "", "admin", true);

        assertFalse(script.contains("CREATE SCHEMA floci_internal;"), script);
        assertFalse(script.contains("ALTER SCHEMA floci_internal"), script);
        assertFalse(script.contains("CREATE TABLE floci_internal.log"), script);
        assertFalse(script.contains("GRANT ALL ON TABLE floci_internal.log"), script);
        assertTrue(script.contains("CREATE TABLE public.t (floci_internal integer);"), script);
        for (String statement : new String[]{"COPY floci_internal.log (a) FROM stdin;\n7\n\\.",
                "SELECT pg_catalog.setval('floci_internal.q', 3, true);",
                "GRANT SELECT ON TABLE pg_catalog.pg_proc TO PUBLIC;"}) {
            assertTrue(script.contains("\\set ON_ERROR_STOP off\n" + statement + "\n\\set ON_ERROR_STOP on\n"),
                    statement + script);
        }
        assertInOrder(script, "GRANT SELECT ON TABLE pg_catalog.pg_proc TO PUBLIC;", "SELECT 'after the grants';");
    }

    /** A sequence of the dump's would count again what those rows have already. */
    @Test
    void aBackendInUseKeepsItsRowsInFlocisOwnSchema() {
        String script = script("""
                COPY floci_internal.log (a) FROM stdin;
                7
                \\.
                SELECT pg_catalog.setval('floci_internal.q', 3, true);
                CREATE TABLE public.t (a integer);
                """, "", "admin", false);

        assertFalse(script.contains("floci_internal.log"), script);
        assertFalse(script.contains("floci_internal.q"), script);
        assertTrue(script.contains("CREATE TABLE public.t (a integer);"), script);
    }

    @Test
    void anEventTriggerWhoseOwnerIsNoSuperuserHereStaysTheSuperusers() {
        assertTrue(script(DUMP, "", "admin", false).contains("BEGIN ALTER EVENT TRIGGER e OWNER TO alice;"
                + " EXCEPTION WHEN insufficient_privilege THEN RAISE WARNING '%', SQLERRM; END"));
    }

    @Test
    void aDumpOfSomethingElseIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> script("SELECT 1;\n\\connect other\n", "", null, false));
        assertThrows(IllegalArgumentException.class, () -> script(DUMP, "DROP TABLE public.t;\n", "admin", false));
    }

    private static String script(String dump, String roles, String superuser, boolean isNew) {
        return script(dump, roles, superuser, Map.of(), isNew);
    }

    private static String script(String dump, String roles, String superuser, Map<String, Boolean> others,
                                 boolean isNew) {
        return new String(PostgresDatabaseRestore.script(new PostgresDatabaseRestore.Source(dump, roles, superuser),
                new PostgresDatabaseRestore.Target("dev", "admin", others, isNew, "floci_internal",
                        "SELECT 'after the grants';"), "floci_0a1b"), StandardCharsets.ISO_8859_1);
    }

    private static void assertInOrder(String script, String... parts) {
        int at = 0;
        for (String part : parts) {
            int next = script.indexOf(part, at);
            assertTrue(next >= 0, part + "\nis not there behind what comes before it in\n" + script);
            at = next + part.length();
        }
    }
}
