package io.floci.aws.services.rds.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresDumpReaderTest {

    @Test
    void eachDatabaseHasTheStatementsAfterItsConnect() {
        List<PostgresDumpReader.Section> sections = PostgresDumpReader.read("""
                --
                -- PostgreSQL database cluster dump
                --

                \\restrict 5Rk0aB

                SET default_transaction_read_only = off;
                CREATE ROLE admin;
                \\unrestrict 5Rk0aB
                \\connect template1
                SELECT 1;
                \\connect -reuse-previous=on "dbname='da ta \\\\\\'x\\' ""b"" '"
                \\encoding SQL_ASCII
                ALTER DATABASE x SET work_mem TO '8MB';
                \\connect -reuse-previous=on "dbname='da ta \\\\\\'x\\' ""b"" '"
                SELECT 2;
                \\connect postgres
                """);

        assertEquals(List.of(section(null, "SET default_transaction_read_only = off;", "CREATE ROLE admin;"),
                section("template1", "SELECT 1;"),
                section("da ta \\'x' \"b\" ", "ALTER DATABASE x SET work_mem TO '8MB';", "SELECT 2;"),
                section("postgres")), sections, "the second connect to a database goes on with it");
    }

    static List<String> statements() {
        return List.of("CREATE TABLE \"a;\"\"b\n;\" (a text DEFAULT ';'';', b text DEFAULT E'\\';',\n"
                        + "    c text DEFAULT 'e\\');",
                "CREATE FUNCTION f() RETURNS text LANGUAGE sql AS $_$ SELECT ';$$;' || $1; $_$;",
                "CREATE FUNCTION f(a integer) RETURNS integer LANGUAGE sql\n    BEGIN ATOMIC\n SELECT 1;\n"
                        + " SELECT CASE WHEN true THEN 1 ELSE 2 END;\nEND;",
                "CREATE PROCEDURE p(\"begin\" integer)\n    LANGUAGE sql\n    BEGIN ATOMIC\nEND;",
                "CREATE TABLE t (begin integer, \"case\" integer, name$x integer);",
                "CREATE RULE r AS ON INSERT TO t DO INSTEAD ( SELECT 1; SELECT 2; );",
                "CREATE TABLE \u00C3\u00A9 (\u00FC$a integer);",
                "SELECT pg_catalog.lo_create('4711');");
    }

    /** What stands before and behind it does not belong to it, whatever it holds itself. */
    @ParameterizedTest
    @MethodSource("statements")
    void aStatementEndsAtTheSemicolonThatIsPartOfNothing(String statement) {
        assertEquals(List.of(section(null, "SELECT 1;", statement, "SELECT 2;")),
                PostgresDumpReader.read("-- it's\nSELECT 1;\n" + statement + "\n\n-- one; more\nSELECT 2;\n"));
    }

    @Test
    void commentsAreNoPartOfAStatement() {
        assertEquals(List.of(section(null, "SELECT 1 - 2 \n , 3;")),
                PostgresDumpReader.read("/* a; /* b; */ c; */ SELECT 1 - 2 -- it's; \n/*'*/, 3;"));
    }

    /** Rows hold anything but a line that is a backslash and a period, which their end is. */
    @Test
    void theRowsOfACopyAreNotRead() {
        String dump = """
                COPY public.t (a, b) FROM stdin;
                ';$$	\\\\.
                \\connect other
                \\.


                COPY public.empty (a) FROM stdin;
                \\.
                SELECT 1;
                """;

        List<PostgresDumpReader.Statement> statements = PostgresDumpReader.read(dump).getFirst().statements();

        assertEquals(List.of("COPY public.t (a, b) FROM stdin;", "COPY public.empty (a) FROM stdin;", "SELECT 1;"),
                statements.stream().map(PostgresDumpReader.Statement::sql).toList());
        assertEquals(List.of("';$$\t\\\\.\n\\connect other\n", ""), statements.stream()
                .filter(PostgresDumpReader.Statement::hasRows)
                .map(statement -> dump.substring(statement.rowsFrom(), statement.rowsTo())).toList());
    }

    /** Clients before August 2025 wrote the name of a role or of a partition's root into a comment as it is. */
    @Test
    void aLineBreakOfANameInACommentIsPartOfTheComment() {
        assertEquals(List.of(
                section(null, "CREATE ROLE \"a\n\\! b\";", "ALTER ROLE \"a\n\\! b\" SET work_mem TO '8MB';"),
                section("app", "ALTER ROLE \"a\n\\! b\" SET work_mem TO '9MB';", "COPY s.p (a) FROM stdin;")),
                PostgresDumpReader.read("""
                        CREATE ROLE "a
                        \\! b";
                        --
                        -- User Configurations
                        --
                        -- User Config "a
                        \\! b"
                        ALTER ROLE "a
                        \\! b" SET work_mem TO '8MB';
                        \\connect app
                        -- User "a
                        \\! b" Database "app" Config
                        ALTER ROLE "a
                        \\! b" SET work_mem TO '9MB';
                        -- load via partition root s."t
                        \\! c"
                        COPY s.p (a) FROM stdin;
                        \\.
                        """).stream().map(section -> new PostgresDumpReader.Section(section.database(),
                        section.statements().stream().map(statement ->
                                new PostgresDumpReader.Statement(statement.sql(), -1, -1)).toList())).toList());
    }

    /** None of it is what pg_dumpall writes, and what psql would do with it nobody can tell from here. */
    @ParameterizedTest
    @ValueSource(strings = {"\\! touch /tmp/x\n", "\\i /tmp/x\n", "\\connect a b\n", "\\connect - admin\n",
            "\\connect \"dbname='a' user='b'\"\n", "\\copy t FROM PROGRAM 'x'\n", "SELECT 1 \\gexec\n",
            "SELECT 1 \\; SELECT 2;\n", "SELECT 1\n", "SELECT 'a;\n", "SELECT \"a;\n", "SELECT $a$ $b$;\n", "/* a\n",
            "COPY t (a) FROM stdin;\n1\n", "SELECT (1;\n", "-- User Config \"unknown\"\n"})
    void whatPgDumpallDoesNotWriteIsRefused(String dump) {
        String message = assertThrows(IllegalArgumentException.class, () -> PostgresDumpReader.read(dump)).getMessage();

        assertTrue(message.startsWith("the dump holds "), message);
    }

    private static PostgresDumpReader.Section section(String database, String... statements) {
        return new PostgresDumpReader.Section(database, List.of(statements).stream()
                .map(sql -> new PostgresDumpReader.Statement(sql, -1, -1)).toList());
    }
}
