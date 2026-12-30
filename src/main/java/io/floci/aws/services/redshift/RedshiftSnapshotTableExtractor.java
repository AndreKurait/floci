package io.floci.aws.services.redshift;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.rds.container.PostgresDumpReader;
import io.floci.aws.services.redshift.container.DumpedRoles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the SQL that restores one table of a snapshot into a live database under another name. A
 * snapshot is a plain {@code pg_dump} script, so the table's {@code CREATE TABLE} statement and its
 * {@code COPY} data block are lifted out of it and renamed. Only the table's definition, rows, owner and row-level
 * security are restored: constraints and defaults that reference a sequence are not carried over.
 *
 * <p>The master user, who is a superuser, runs the script, so it must not run what another user wrote. The checks of
 * the table and of domains are away while the rows go in, which have met them before, and a table that computes a
 * column is refused. No trigger and no event trigger fires.
 */
public final class RedshiftSnapshotTableExtractor {

    private static final String TABLE = "(" + PostgresDumpReader.IDENTIFIER + ")\\.(" + PostgresDumpReader.IDENTIFIER
            + ")";
    private static final Pattern CREATE = Pattern.compile("(CREATE (?:UNLOGGED )?TABLE )" + TABLE + "(.*)",
            Pattern.DOTALL);
    private static final Pattern COPY = Pattern.compile("COPY " + TABLE + "( .*)", Pattern.DOTALL);
    private static final Pattern OWNER = Pattern.compile("ALTER TABLE " + TABLE + " OWNER TO ("
            + PostgresDumpReader.IDENTIFIER + ");");
    private static final Pattern ROW_SECURITY = Pattern.compile("ALTER TABLE (?:ONLY )?" + TABLE
            + "( (?:ENABLE|FORCE) ROW LEVEL SECURITY;)");
    private static final Pattern LEXICAL_SETTING = Pattern.compile(
            "SET (?:client_encoding|standard_conforming_strings) = '?[A-Za-z0-9_]+'?;");
    private static final Pattern QUOTED = Pattern.compile("\"[^\"]*+\"|'[^']*+'");
    private static final Pattern INHERITS = Pattern.compile("\\)\\s+INHERITS \\(");
    private static final Pattern PARTITIONED = Pattern.compile("\\)\\s+PARTITION BY ");
    private static final Pattern COMPUTED = Pattern.compile(" GENERATED ALWAYS AS \\(");

    /** Of the event triggers, these fire in a session that is no user's too, and their functions may be a user's. */
    private static final String NO_EVENT_TRIGGERS = """
            SELECT pg_catalog.set_config('floci.event_triggers',
                COALESCE(pg_catalog.string_agg(oid || evtenabled::pg_catalog.text, ','), ''), true)
                FROM pg_catalog.pg_event_trigger WHERE evtenabled IN ('A', 'R');
            UPDATE pg_catalog.pg_event_trigger SET evtenabled = 'D' WHERE evtenabled IN ('A', 'R');
            """;
    private static final String EVENT_TRIGGERS = """
            UPDATE pg_catalog.pg_event_trigger SET evtenabled = pg_catalog.right(former, 1)::pg_catalog."char"
                FROM pg_catalog.unnest(pg_catalog.string_to_array(
                    pg_catalog.current_setting('floci.event_triggers'), ',')) AS former
                WHERE oid::pg_catalog.text = pg_catalog.left(former, -1);
            """;
    private static final String BEFORE_ROWS = """
            DO $floci$
            DECLARE
                restored oid := pg_catalog.current_setting('floci.restored')::pg_catalog.regclass;
            BEGIN
                IF EXISTS (SELECT FROM pg_catalog.pg_attribute WHERE attrelid = restored AND attgenerated <> '') THEN
                    RAISE EXCEPTION 'a restore does not compute the columns of a table';
                END IF;
                UPDATE pg_catalog.pg_constraint SET contype = '~'
                    WHERE contype = 'c' AND (conrelid = restored OR contypid <> 0);
                UPDATE pg_catalog.pg_class SET relchecks = 0 WHERE oid = restored;
            END
            $floci$;
            """;
    private static final String AFTER_ROWS = """
            DO $floci$
            DECLARE
                restored oid := pg_catalog.current_setting('floci.restored')::pg_catalog.regclass;
                former name := pg_catalog.current_setting('floci.owner');
            BEGIN
                UPDATE pg_catalog.pg_constraint SET contype = 'c' WHERE contype = '~';
                UPDATE pg_catalog.pg_class SET relchecks = (SELECT pg_catalog.count(*) FROM pg_catalog.pg_constraint
                    WHERE conrelid = restored AND contype = 'c') WHERE oid = restored;
                IF EXISTS (SELECT FROM pg_catalog.pg_class c JOIN pg_catalog.pg_roles r ON r.rolname = former
                        WHERE c.oid = restored
                            AND pg_catalog.has_schema_privilege(r.oid, c.relnamespace, 'CREATE')) THEN
                    EXECUTE pg_catalog.format('ALTER TABLE %s OWNER TO %I', restored::pg_catalog.regclass, former);
                END IF;
            END
            $floci$;
            """;

    private RedshiftSnapshotTableExtractor() {
    }

    /** The table is of a kind a restore cannot carry over whole, such as a partitioned one whose rows live elsewhere. */
    public static final class UnsupportedTableException extends RuntimeException {
        public UnsupportedTableException(String message) {
            super(message);
        }
    }

    /**
     * The script that creates {@code targetSchema.targetTable} from {@code sourceSchema.sourceTable} of the
     * dump, one character for each byte, or empty when the dump has no such table. Names match ignoring case unless
     * {@code caseSensitive}.
     */
    public static Optional<String> restoreScript(Path dump, String sourceSchema, String sourceTable,
                                                 String targetSchema, String targetTable,
                                                 boolean caseSensitive) throws IOException {
        DumpedRoles dumped = DumpedRoles.of(Files.readString(dump, StandardCharsets.ISO_8859_1), null);
        String target = quote(targetSchema) + "." + quote(targetTable);
        StringBuilder settings = new StringBuilder();
        StringBuilder script = new StringBuilder();
        StringBuilder rowSecurity = new StringBuilder();
        String source = null;
        String owner = "";
        for (PostgresDumpReader.Statement statement
                : PostgresDumpReader.read(dumped.dump()).getFirst().statements()) {
            String sql = statement.sql();
            if (source == null) {
                Matcher create = CREATE.matcher(sql);
                if (LEXICAL_SETTING.matcher(sql).matches()) {
                    settings.append(sql).append('\n');
                } else if (create.matches() && is(create.group(2), sourceSchema, caseSensitive)
                        && is(create.group(3), sourceTable, caseSensitive)) {
                    refuseUnsupported(sql, sourceSchema + "." + sourceTable);
                    source = create.group(2) + "." + create.group(3);
                    script.append(create.group(1)).append(target).append(create.group(4)).append('\n')
                            .append(BEFORE_ROWS);
                }
                continue;
            }
            Matcher copy = COPY.matcher(sql);
            Matcher owned = OWNER.matcher(sql);
            Matcher secured = ROW_SECURITY.matcher(sql);
            if (statement.hasRows() && isOf(copy, source)) {
                script.append("COPY ").append(target).append(copy.group(3)).append('\n')
                        .append(dumped.dump(), statement.rowsFrom(), statement.rowsTo()).append("\\.\n");
            } else if (isOf(owned, source)) {
                owner = PostgresDumpReader.unquote(owned.group(3));
            } else if (isOf(secured, source)) {
                rowSecurity.append("ALTER TABLE ").append(target).append(secured.group(3)).append('\n');
            }
        }
        if (source == null) {
            return Optional.empty();
        }
        // The superuser of the snapshot's backend is the master user of this one, who runs the script.
        String former = owner.equals(dumped.superuser()) ? "" : owner;
        return Optional.of(settings + "\\o /dev/null\nBEGIN;\n"
                + "SELECT pg_catalog.set_config('floci.restored', " + PostgresWire.quoteLiteral(target)
                + ", true), pg_catalog.set_config('floci.owner', " + PostgresWire.quoteLiteral(former) + ", true);\n"
                + NO_EVENT_TRIGGERS + script + AFTER_ROWS + rowSecurity + EVENT_TRIGGERS + "COMMIT;\n");
    }

    private static void refuseUnsupported(String create, String table) {
        String outsideQuotes = QUOTED.matcher(create).replaceAll("x");
        if (PARTITIONED.matcher(outsideQuotes).find()) {
            throw new UnsupportedTableException("The table " + table
                    + " is partitioned, and its rows are stored in its partitions, which cannot be restored with it.");
        }
        if (INHERITS.matcher(outsideQuotes).find()) {
            throw new UnsupportedTableException("The table " + table
                    + " inherits from another one, which Amazon Redshift does not have.");
        }
        if (COMPUTED.matcher(outsideQuotes).find()) {
            throw new UnsupportedTableException("The table " + table
                    + " has a column that is computed from others, which Amazon Redshift does not have.");
        }
    }

    private static boolean isOf(Matcher statement, String table) {
        return statement.matches() && table.equals(statement.group(1) + "." + statement.group(2));
    }

    private static boolean is(String identifier, String name, boolean caseSensitive) {
        String actual = new String(PostgresDumpReader.unquote(identifier).getBytes(StandardCharsets.ISO_8859_1),
                StandardCharsets.UTF_8);
        return caseSensitive ? actual.equals(name) : actual.equalsIgnoreCase(name);
    }

    /** The identifier as a quoted one, so a name with spaces, quotes or capitals reaches Postgres unchanged. */
    static String quote(String identifier) {
        return PostgresWire.quoteIdentifier(
                new String(identifier.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1));
    }
}
