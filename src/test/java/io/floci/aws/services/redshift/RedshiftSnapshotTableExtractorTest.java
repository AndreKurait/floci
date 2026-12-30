package io.floci.aws.services.redshift;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftSnapshotTableExtractorTest {

    private static final String DUMP = String.join("\n",
            "SET search_path = '';",
            "CREATE TABLE public.orders (",
            "    id integer NOT NULL,",
            "    note character varying(20)",
            ");",
            "COPY public.orders (id, note) FROM stdin;",
            "1\tCREATE TABLE public.sneaky (",
            "2\thello",
            "\\.",
            "CREATE TABLE public.empty_table (",
            "    id integer",
            ");",
            "CREATE TABLE sales.\"Mixed Case\" (",
            "    id integer",
            ");",
            "COPY sales.\"Mixed Case\" (id) FROM stdin;",
            "7",
            "\\.",
            "");

    private Path dump;

    @BeforeEach
    void writeDump(@TempDir Path directory) throws IOException {
        dump = Files.writeString(directory.resolve("snapshot.sql"), DUMP);
    }

    private Optional<String> script(String schema, String table, String targetSchema, String newTable,
                                    boolean caseSensitive) throws IOException {
        return RedshiftSnapshotTableExtractor.restoreScript(dump, schema, table, targetSchema, newTable,
                caseSensitive);
    }

    @Test
    void renamesTheTableAndKeepsItsRowsInOneTransaction() throws IOException {
        String script = script("public", "orders", "archive", "orders_copy", false).orElseThrow();

        assertEquals("BEGIN;", script.lines().filter(line -> !line.startsWith("\\")).findFirst().orElseThrow());
        assertTrue(script.contains(String.join("\n", "",
                "CREATE TABLE \"archive\".\"orders_copy\" (",
                "    id integer NOT NULL,",
                "    note character varying(20)",
                ");",
                "")), script);
        assertTrue(script.contains(String.join("\n", "",
                "COPY \"archive\".\"orders_copy\" (id, note) FROM stdin;",
                "1\tCREATE TABLE public.sneaky (",
                "2\thello",
                "\\.",
                "")), script);
        assertTrue(script.endsWith("\nCOMMIT;\n"), script);
        assertFalse(script.contains("public.orders"), script);
    }

    @Test
    void aTableWithoutRowsHasNoCopyBlock() throws IOException {
        String script = script("public", "empty_table", "public", "copy", false).orElseThrow();

        assertTrue(script.contains("CREATE TABLE \"public\".\"copy\" ("), script);
        assertFalse(script.contains("COPY"), script);
    }

    @Test
    void anUnknownTableOrOneInsideRowDataIsNotFound() throws IOException {
        assertTrue(script("public", "missing", "public", "x", false).isEmpty());
        assertTrue(script("public", "sneaky", "public", "x", false).isEmpty());
        assertTrue(script("other", "orders", "public", "x", false).isEmpty());
    }

    @Test
    void namesMatchIgnoringCaseUnlessTheRequestIsCaseSensitive() throws IOException {
        assertTrue(script("SALES", "mixed case", "public", "x", false).isPresent());
        assertTrue(script("sales", "mixed case", "public", "x", true).isEmpty());
        assertTrue(script("sales", "Mixed Case", "public", "x", true).isPresent());
    }

    @Test
    void anUnloggedTableKeepsItsQualifierAndItsRows() throws IOException {
        Files.writeString(dump, String.join("\n",
                "CREATE UNLOGGED TABLE public.scratch (",
                "    id integer",
                ");",
                "COPY public.scratch (id) FROM stdin;",
                "5",
                "\\.",
                ""));

        String script = script("public", "scratch", "public", "scratch_copy", false).orElseThrow();

        assertTrue(script.contains("CREATE UNLOGGED TABLE \"public\".\"scratch_copy\" ("), script);
        assertTrue(script.contains("COPY \"public\".\"scratch_copy\" (id) FROM stdin;"), script);
    }

    @Test
    void aPartitionedTableIsRefusedBecauseItsRowsLiveInItsPartitions() throws IOException {
        Files.writeString(dump, String.join("\n",
                "CREATE TABLE public.events (",
                "    id integer",
                ")",
                "PARTITION BY RANGE (id);",
                "CREATE TABLE public.events_1 (",
                "    id integer",
                ");",
                ""));

        assertThrows(RedshiftSnapshotTableExtractor.UnsupportedTableException.class,
                () -> script("public", "events", "public", "copy", false));
        assertTrue(script("public", "events_1", "public", "copy", false).isPresent());
    }

    @Test
    void aTargetNameWithAQuoteStaysOneIdentifier() throws IOException {
        String script = script("public", "orders", "public", "a\"; DROP TABLE x; --", false).orElseThrow();

        assertTrue(script.contains("CREATE TABLE \"public\".\"a\"\"; DROP TABLE x; --\" ("), script);
    }

    /** What a user wrote into a function or a comment is no statement of the dump. */
    @Test
    void theTextOfAFunctionIsNoTable() throws IOException {
        Files.writeString(dump, String.join("\n",
                "CREATE FUNCTION public.f() RETURNS void LANGUAGE plpgsql AS $_$",
                "BEGIN",
                "CREATE TABLE public.orders (id integer); ALTER ROLE mallory SUPERUSER;",
                "END",
                "$_$;",
                "CREATE TABLE public.orders (",
                "    id integer DEFAULT 1,",
                "    note text DEFAULT '",
                "COPY public.orders (id) FROM stdin;'::text",
                ");",
                "COMMENT ON TABLE public.orders IS '",
                "ALTER TABLE public.orders OWNER TO mallory;';",
                ""));

        String script = script("public", "orders", "public", "copy", false).orElseThrow();

        assertFalse(script.contains("mallory"), script);
        assertTrue(script.contains("CREATE TABLE \"public\".\"copy\" (\n    id integer DEFAULT 1,"), script);
    }

    @Test
    void theOwnerAndRowLevelSecurityComeWithTheTable() throws IOException {
        Files.writeString(dump, String.join("\n",
                "CREATE TABLE public.\"Orders\" (",
                "    id integer",
                ");",
                "ALTER TABLE public.\"Orders\" OWNER TO \"bob's\";",
                "CREATE TABLE public.orders (",
                "    id integer",
                ");",
                "ALTER TABLE public.orders OWNER TO mallory;",
                "ALTER TABLE public.\"Orders\" ENABLE ROW LEVEL SECURITY;",
                "ALTER TABLE ONLY public.\"Orders\" FORCE ROW LEVEL SECURITY;",
                ""));

        String script = script("public", "orders", "public", "copy", false).orElseThrow();

        assertTrue(script.contains("set_config('floci.owner', E'bob''s', true)"), script);
        assertFalse(script.contains("mallory"), script);
        assertTrue(script.contains("\nALTER TABLE \"public\".\"copy\" ENABLE ROW LEVEL SECURITY;\n"
                + "ALTER TABLE \"public\".\"copy\" FORCE ROW LEVEL SECURITY;\n"
                + "UPDATE pg_catalog.pg_event_trigger "), script);
    }

    /** The superuser would run the function of whoever wrote it. */
    @Test
    void aTableThatComputesAColumnIsRefused() throws IOException {
        Files.writeString(dump, String.join("\n",
                "CREATE TABLE public.computed (",
                "    id integer DEFAULT 1,",
                "    twice integer GENERATED ALWAYS AS (public.f(id)) STORED",
                ");",
                "CREATE TABLE public.plain (",
                "    note text DEFAULT ' GENERATED ALWAYS AS (x)'::text",
                ");",
                ""));

        assertThrows(RedshiftSnapshotTableExtractor.UnsupportedTableException.class,
                () -> script("public", "computed", "public", "copy", false));
        assertTrue(script("public", "plain", "public", "copy", false).isPresent());
    }

    @Test
    void aTableThatInheritsFromAnotherIsRefused() throws IOException {
        Files.writeString(dump, String.join("\n",
                "CREATE TABLE public.child (",
                "    id integer DEFAULT 1",
                ")",
                "INHERITS (public.parent);",
                ""));

        assertThrows(RedshiftSnapshotTableExtractor.UnsupportedTableException.class,
                () -> script("public", "child", "public", "copy", false));
    }

    /** The function of an event trigger may be a user's, and the superuser would run it. */
    @Test
    void noEventTriggerFiresForAnyStatementOfTheScript() throws IOException {
        Files.writeString(dump, DUMP + "ALTER TABLE public.orders ENABLE ROW LEVEL SECURITY;\n");
        String script = script("public", "orders", "public", "copy", false).orElseThrow();

        assertTrue(script.indexOf("SET evtenabled = 'D'") < script.indexOf("CREATE TABLE \"public\".\"copy\""), script);
        String after = script.substring(script.indexOf("SET evtenabled = pg_catalog.right(former, 1)"));
        assertTrue(after.endsWith("pg_catalog.left(former, -1);\nCOMMIT;\n"), script);
        assertFalse(after.contains("ALTER TABLE"), script);
    }
}
