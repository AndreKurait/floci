package io.floci.aws.services.rds.container;

import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.PostgresWire;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The psql script that replays a {@code pg_dumpall} without a user's code in a session of the superuser.
 *
 * <p>Functions of users run while tables get their rows, for a generated column, while indexes are built, and wherever
 * PostgreSQL folds a call with constant arguments, as in a partition key. So rows, indexes, foreign keys and
 * materialized views go over the connection of a role made for it, which is no superuser and a member of the owner of
 * the table alone. What the superuser does stands between {@code quiet()} and {@code loud()}: meanwhile no function of
 * a user has a body, and no such role is connected. A {@code CHECK} is not asked at all. No role of the dump can sign
 * in until the end.
 *
 * <p>What fails leaves an instance nobody can use, which the caller removes.
 */
class PostgresRestorePlan {

    /**
     * What a backend adds to every dump.
     *
     * @param roles             after the roles of the dump, in their transaction
     * @param database          in each database, before anything of the dump
     * @param schema            in each database, once the dump has made what holds rows
     * @param end               after the last database, before any role can sign in
     * @param masterIsSuperuser whether the master user is the superuser itself, whose own code may run as it then
     */
    record Additions(String roles, String database, String schema, String end, boolean masterIsSuperuser) {}

    private static final String NAME = PostgresDumpReader.IDENTIFIER + "(?:\\." + PostgresDumpReader.IDENTIFIER + ")?";
    private static final Pattern SETTING = Pattern.compile("SET ([a-z_.]+) = .*;", Pattern.DOTALL);
    private static final String SEARCH_PATH_SETTING = "SELECT pg_catalog.set_config('search_path'";
    private static final Pattern GRANT = Pattern.compile(
            "(?:GRANT|REVOKE|SET SESSION AUTHORIZATION|RESET SESSION AUTHORIZATION)\\b.*", Pattern.DOTALL);
    private static final Pattern DATA = Pattern.compile("(?:SELECT pg_catalog\\.setval|BEGIN;).*", Pattern.DOTALL);
    /** Stands behind the first rows in version 17, and a grant may name it. */
    private static final Pattern LARGE_OBJECT = Pattern.compile(
            "(?:SELECT pg_catalog\\.lo_create\\(|ALTER LARGE OBJECT ).*", Pattern.DOTALL);
    private static final Pattern FOREIGN_KEY = Pattern.compile("ALTER (?:FOREIGN )?TABLE (?:ONLY )?(" + NAME
            + ")\\s+ADD CONSTRAINT " + PostgresDumpReader.IDENTIFIER + " FOREIGN KEY \\([^\"()]*+(?:"
            + PostgresDumpReader.IDENTIFIER + "[^\"()]*+)*+\\) REFERENCES (" + NAME + ").*", Pattern.DOTALL);
    private static final Pattern REFRESH = Pattern.compile("REFRESH MATERIALIZED VIEW (" + NAME + ");");
    /** One that groups by a primary key stands behind the rows, and so do its indexes. */
    private static final Pattern MATERIALIZED_VIEW = Pattern.compile("CREATE MATERIALIZED VIEW (" + NAME + ") .*",
            Pattern.DOTALL);
    private static final Pattern CONSTRAINT_COMMENT = Pattern.compile("COMMENT ON CONSTRAINT "
            + PostgresDumpReader.IDENTIFIER + " ON (?!DOMAIN )" + NAME + " IS .*", Pattern.DOTALL);
    /** One that the dump makes after the rows, all of which met it. */
    private static final Pattern LATE_CHECK = Pattern.compile("(ALTER (?:(?:FOREIGN )?TABLE (?:ONLY )?|DOMAIN )" + NAME
            + "\\s+ADD CONSTRAINT " + PostgresDumpReader.IDENTIFIER + " CHECK .*(?<! NOT VALID)(?<! NOT ENFORCED));",
            Pattern.DOTALL);
    private static final Pattern EVENT_TRIGGER = Pattern.compile(
            "(?:CREATE|ALTER|COMMENT ON) EVENT TRIGGER (" + PostgresDumpReader.IDENTIFIER + ")(.*)", Pattern.DOTALL);
    private static final Pattern SUPERUSER_OWNER = Pattern.compile("ALTER (?:FOREIGN DATA WRAPPER|SUBSCRIPTION) "
            + PostgresDumpReader.IDENTIFIER + " OWNER TO (" + PostgresDumpReader.IDENTIFIER + ");");
    private static final Pattern CREATE_ROLE = Pattern.compile("CREATE ROLE (" + PostgresDumpReader.IDENTIFIER + ");");
    private static final Pattern NO_SUPERUSER = Pattern.compile("ALTER ROLE (" + PostgresDumpReader.IDENTIFIER
            + ") WITH NOSUPERUSER .*", Pattern.DOTALL);
    /** These cannot run in a transaction, and pg_dumpall writes them after the last role. */
    private static final Pattern TABLESPACE = Pattern.compile("(?:(?:CREATE|ALTER|COMMENT ON|SECURITY LABEL(?: FOR "
            + PostgresDumpReader.IDENTIFIER + ")? ON) TABLESPACE|(?:GRANT|REVOKE)(?: GRANT OPTION FOR)? (?:ALL|CREATE)"
            + "(?: PRIVILEGES)? ON TABLESPACE) .*", Pattern.DOTALL);
    private static final Pattern ROLE = Pattern.compile("(?:CREATE|ALTER) ROLE " + PostgresDumpReader.IDENTIFIER
            + "(?:;| WITH .*)", Pattern.DOTALL);
    /** It would count for the connections of the restore. */
    private static final Pattern CONNECTION_LIMIT = Pattern.compile(
            "ALTER DATABASE " + PostgresDumpReader.IDENTIFIER + " CONNECTION LIMIT = -?[0-9]+;");
    private static final Pattern TABLE_OWNER = Pattern.compile("ALTER (?:FOREIGN |MATERIALIZED )?(?:TABLE|VIEW) ("
            + NAME + ") OWNER TO (" + PostgresDumpReader.IDENTIFIER + ");");
    private static final Pattern ROWS = Pattern.compile("COPY (" + NAME + ") .*", Pattern.DOTALL);
    /** An index, or a constraint that is one, with the name of the table. */
    private static final List<Pattern> INDEXES = List.of(
            Pattern.compile("CREATE (?:UNIQUE )?INDEX " + PostgresDumpReader.IDENTIFIER + " ON (?:ONLY )?(" + NAME
                    + ") .*", Pattern.DOTALL),
            Pattern.compile("ALTER TABLE (?:ONLY )?(" + NAME + ")\\s+ADD CONSTRAINT " + PostgresDumpReader.IDENTIFIER
                    + " (?:PRIMARY KEY|UNIQUE|EXCLUDE) .*", Pattern.DOTALL));
    /** What the dump says of an index, or of a constraint, that is there by then. */
    private static final Pattern OF_INDEX = Pattern.compile("(?:COMMENT ON INDEX |ALTER INDEX |COMMENT ON CONSTRAINT "
            + "|ALTER (?:TABLE|MATERIALIZED VIEW) (?:ONLY )?" + NAME + " CLUSTER ON ).*", Pattern.DOTALL);

    /** The owners do ROWS, INDEXES, REFERENCES and VIEWS, the superuser all the rest. */
    enum Step { SCHEMA, GRANTS, ROWS, INDEXES, REST, REFERENCES, VIEWS, COMMENTS, EVENT_TRIGGERS }

    /** {@code table} is the one whose owner runs the statement, {@code referenced} the other one of a foreign key. */
    record Planned(PostgresDumpReader.Statement statement, Step step, Map<String, String> settings,
                   String table, String referenced) {}

    private final String dump;
    private final String superuser;
    private final String prefix;
    private final Additions additions;
    private final List<String> connectionLimits = new ArrayList<>();
    private final ByteArrayOutputStream script = new ByteArrayOutputStream();
    /** What the dump has set in the session that is open at this place of the script. */
    private final Map<String, String> settings = new HashMap<>();

    PostgresRestorePlan(String dump, String superuser, String prefix, Additions additions) {
        this.dump = dump;
        this.superuser = superuser;
        this.prefix = prefix;
        this.additions = additions;
    }

    /**
     * The script for a psql that signs in as the superuser, stops at the first error, and prints nothing.
     *
     * @param dump      one character for each byte, see {@link PostgresDumpReader}
     * @param superuser the bootstrap superuser of the backend, which is there already
     * @param prefix    what the names of all that the restore makes for itself begin with, new for each restore
     */
    static byte[] script(String dump, String superuser, String prefix, Additions additions) {
        if (!prefix.matches("[a-z][a-z0-9_]{0,40}") || dump.contains(prefix)) {
            throw new IllegalArgumentException("not a name of Floci's own for this restore: " + prefix);
        }
        return new PostgresRestorePlan(dump, superuser, prefix, additions).write();
    }

    private byte[] write() {
        List<PostgresDumpReader.Section> sections = PostgresDumpReader.read(dump);
        roles(planned(sections.getFirst().statements()));
        for (PostgresDumpReader.Section section : sections.subList(1, sections.size())) {
            List<Planned> statements = planned(section.statements());
            database(section.database(), statements);
            forEach(statements, Step.EVENT_TRIGGERS, this::eventTrigger);
        }
        // The event triggers of this database are there by now.
        connect("postgres", " options='" + connectionValue(PostgresSuperuserSession.OPTIONS_WITHOUT_TRIGGERS) + "'");
        sql(additions.end());
        connectionLimits.forEach(this::sql);
        sql(own(PostgresRestoreSql.ROLES_BACK_SQL));
        return script();
    }

    byte[] script() {
        return script.toByteArray();
    }

    List<Planned> planned(List<PostgresDumpReader.Statement> statements) {
        List<Planned> planned = new ArrayList<>();
        Map<String, String> inForce = Map.of();
        boolean schemaEnded = false;
        Set<String> lateViews = new HashSet<>();
        for (PostgresDumpReader.Statement statement : statements) {
            String sql = statement.sql();
            Matcher setting = SETTING.matcher(sql);
            String variable = setting.matches() ? setting.group(1)
                    : sql.startsWith(SEARCH_PATH_SETTING) ? "search_path" : null;
            if (variable != null) {
                inForce = new LinkedHashMap<>(inForce);
                inForce.put(variable, sql);
            } else if (CONNECTION_LIMIT.matcher(sql).matches()) {
                connectionLimits.add(sql);
            } else {
                Matcher view = MATERIALIZED_VIEW.matcher(sql);
                if (schemaEnded && view.matches()) {
                    lateViews.add(view.group(1));
                }
                Planned next = planned(statement, schemaEnded, inForce);
                if (next.step() == Step.INDEXES && lateViews.contains(next.table())) {
                    next = new Planned(statement, Step.VIEWS, inForce, next.table(), null);
                }
                schemaEnded |= next.table() != null || next.step() == Step.REST;
                planned.add(next);
            }
        }
        return planned;
    }

    private static Planned planned(PostgresDumpReader.Statement statement, boolean schemaEnded,
                                   Map<String, String> settings) {
        String sql = statement.sql();
        Matcher reference = FOREIGN_KEY.matcher(sql);
        if (reference.matches()) {
            return new Planned(statement, Step.REFERENCES, settings, reference.group(1), reference.group(2));
        }
        Matcher refresh = REFRESH.matcher(sql);
        if (refresh.matches()) {
            return new Planned(statement, Step.VIEWS, settings, refresh.group(1), null);
        }
        Matcher rows = ROWS.matcher(sql);
        if (rows.matches()) {
            return new Planned(statement, Step.ROWS, settings, rows.group(1), null);
        }
        for (Pattern pattern : INDEXES) {
            Matcher index = pattern.matcher(sql);
            if (index.matches()) {
                return new Planned(statement, Step.INDEXES, settings, index.group(1), null);
            }
        }
        Step step = EVENT_TRIGGER.matcher(sql).matches() ? Step.EVENT_TRIGGERS
                : CONSTRAINT_COMMENT.matcher(sql).matches() ? Step.COMMENTS
                : GRANT.matcher(sql).matches() ? Step.GRANTS
                : LARGE_OBJECT.matcher(sql).matches() ? Step.SCHEMA
                : schemaEnded || DATA.matcher(sql).matches() ? Step.REST : Step.SCHEMA;
        return new Planned(statement, step, settings, null, null);
    }

    /**
     * The roles, in one transaction with the loss of their LOGIN and of what else would let them reach another role:
     * they get it back at the end. Then tablespaces and what else stands before the first database.
     */
    private void roles(List<Planned> roles) {
        sql("\\o /dev/null");
        sql("BEGIN;");
        List<Planned> later = new ArrayList<>();
        for (Planned planned : roles) {
            String sql = planned.statement().sql();
            Matcher role = CREATE_ROLE.matcher(sql);
            Matcher noSuperuser = NO_SUPERUSER.matcher(sql);
            if (!later.isEmpty() || TABLESPACE.matcher(sql).matches()) {
                if (ROLE.matcher(sql).matches()) {
                    throw new IllegalArgumentException("the dump makes a role after its tablespaces");
                }
                later.add(planned);
            } else if (noSuperuser.matches() && PostgresDumpReader.unquote(noSuperuser.group(1)).equals(superuser)) {
                throw new IllegalArgumentException("the dump has a role of a user named " + superuser
                        + ", which is the superuser of this backend");
            } else if (!role.matches() || !PostgresDumpReader.unquote(role.group(1)).equals(superuser)) {
                statement(planned);
            }
        }
        sql(own(PostgresRestoreSql.FORMER_ROLES_SQL));
        sql(additions.roles());
        if (!additions.masterIsSuperuser()) {
            sql(own(PostgresRestoreSql.NO_OTHER_SUPERUSER_SQL));
        }
        sql(own(PostgresRestoreSql.NO_LOGIN_SQL));
        sql("COMMIT;");
        later.forEach(this::statement);
    }

    /** All but the event triggers, whose functions would run in the rest of this session. */
    void database(String name, List<Planned> statements) {
        connect(name);
        sql(additions.database());
        sql(own(PostgresRestoreSql.RESTORE_SQL)
                .replace("@MASTER_IS_SUPERUSER@", String.valueOf(additions.masterIsSuperuser())));
        call("quiet()");
        for (Planned planned : statements) {
            if (planned.step() == Step.SCHEMA) {
                if (SUPERUSER_OWNER.matcher(planned.statement().sql()).matches()) {
                    ofSuperuserAlone(planned);
                } else {
                    statement(planned);
                }
            }
        }
        forEach(statements, Step.GRANTS, this::statement);
        afterGrants();
        List<Planned> ofOwners = ofOwners(statements);
        tables(ofOwners);
        call("hide_checks()");
        asOwners(name, ofOwners, EnumSet.of(Step.ROWS));
        asOwners(name, ofOwners, EnumSet.of(Step.INDEXES));
        forEach(statements, Step.REST, this::rest);
        asOwners(name, ofOwners, EnumSet.of(Step.REFERENCES, Step.VIEWS));
        call("show_checks()");
        forEach(statements, Step.COMMENTS, this::ofIndex);
        call("drop_roles()");
        call("loud()");
        sql("DROP EVENT TRIGGER " + prefix + ";");
        sql("SET client_min_messages = warning;");
        sql("DROP SCHEMA " + prefix + " CASCADE;");
    }

    void afterGrants() {
        sql(additions.schema());
    }

    static void forEach(List<Planned> statements, Step step, Consumer<Planned> action) {
        statements.stream().filter(planned -> planned.step() == step).forEach(action);
    }

    /** PostgreSQL wants a superuser for the owner of some things, and the role was one when it got them. */
    void ofSuperuserAlone(Planned planned) {
        Matcher owner = SUPERUSER_OWNER.matcher(planned.statement().sql());
        owner.matches();
        sql("BEGIN;");
        sql("ALTER ROLE " + owner.group(1) + " SUPERUSER;");
        statement(planned);
        sql("ALTER ROLE " + owner.group(1) + " NOSUPERUSER;");
        sql("COMMIT;");
    }

    /**
     * What the owners run, one owner after the other in each step, since every change is a new connection. Who that is
     * the database tells, what the dump says decides about the order alone. One view may read another, so they keep the
     * order of the dump.
     */
    private static List<Planned> ofOwners(List<Planned> statements) {
        Map<String, String> owners = new HashMap<>();
        for (Planned planned : statements) {
            Matcher owner = TABLE_OWNER.matcher(planned.statement().sql());
            if (owner.matches()) {
                owners.put(owner.group(1), owner.group(2));
            }
        }
        return statements.stream().filter(planned -> planned.table() != null)
                .sorted(Comparator.comparing(Planned::step).thenComparing(planned -> planned.step() == Step.VIEWS ? ""
                        : owners.getOrDefault(planned.table(), ""))).toList();
    }

    /** Tells the database which table each statement of an owner is for; its number is its place among them. */
    private void tables(List<Planned> ofOwners) {
        StringBuilder rows = new StringBuilder();
        for (int number = 0; number < ofOwners.size(); number++) {
            Planned planned = ofOwners.get(number);
            rows.append(number == 0 ? "INSERT INTO " + prefix + ".tables VALUES " : ",").append('(').append(number)
                    .append(',').append(literal(planned.table())).append(',').append(literal(planned.referenced()))
                    .append(')');
        }
        if (!ofOwners.isEmpty()) {
            sql(rows.append(';').toString());
        }
    }

    /**
     * Runs the statements of {@code steps}, each over the connection of the role for the owner of its table, whom the
     * database tells just before. The superuser's own run in its quiet session, and it has that again at the end. A
     * function that one statement runs may leave other settings behind, by which psql reads the next one, so each
     * statement of an owner has the settings of the dump sent again.
     */
    private void asOwners(String database, List<Planned> ofOwners, Set<Step> steps) {
        if (ofOwners.stream().noneMatch(planned -> steps.contains(planned.step()))) {
            return;
        }
        call("prepare(" + !steps.contains(Step.ROWS) + ")");
        String superuserMayRun = additions.masterIsSuperuser() ? "SELECT " + prefix + ".loud_superuser();" : "";
        sql(superuserMayRun);
        for (int number = 0; number < ofOwners.size(); number++) {
            Planned planned = ofOwners.get(number);
            if (!steps.contains(planned.step())) {
                continue;
            }
            sql("SELECT * FROM " + prefix + ".turn(" + number + ") \\gset " + prefix + "_");
            sql("\\if :" + prefix + "_turns");
            sql("\\if :" + prefix + "_leaves");
            call("open()");
            sql("\\endif");
            sql("\\if :" + prefix + "_returns");
            sql(connection(database, ""));
            close();
            sql(superuserMayRun);
            sql("\\else");
            sql("\\connect - :" + prefix + "_role");
            sql("\\endif");
            sql("\\endif");
            sql("\\if :" + prefix + "_discards");
            sql("DISCARD ALL;");
            sql("\\endif");
            settings.clear();
            Matcher refresh = REFRESH.matcher(planned.statement().sql());
            statement(refresh.matches() ? refresh(planned, refresh.group(1))
                    : isIndex(planned) ? index(planned) : planned);
        }
        connect(database);
        close();
    }

    /** Two transactions: the end of LOGIN has to be there before the sessions are ended. */
    private void close() {
        call("close()");
        call("closed()");
    }

    /** Its rows can be made again, so a view that its owner cannot fill any more stays empty and is told of. */
    private Planned refresh(Planned planned, String view) {
        return instead(planned, block(planned.statement().sql()
                + " EXCEPTION WHEN OTHERS THEN RAISE WARNING 'materialized view % has no rows: %', "
                + literal(view) + ", SQLERRM;"));
    }

    private static boolean isIndex(Planned planned) {
        return INDEXES.stream().anyMatch(index -> index.matcher(planned.statement().sql()).matches());
    }

    /** The rows are there without an index that calls a function which its owner may not run. */
    private Planned index(Planned planned) {
        return instead(planned, block(planned.statement().sql()
                + " EXCEPTION WHEN insufficient_privilege THEN RAISE WARNING 'an index of % is left out: %', "
                + literal(planned.table()) + ", SQLERRM;"));
    }

    private void ofIndex(Planned planned) {
        statement(!OF_INDEX.matcher(planned.statement().sql()).matches() ? planned
                : instead(planned, block(planned.statement().sql()
                        + " EXCEPTION WHEN undefined_table OR undefined_object THEN RAISE WARNING '%', SQLERRM;")));
    }

    private void warning(String arguments) {
        sql(block("RAISE WARNING " + arguments + ";"));
    }

    /** Between quotes that nothing of the dump can hold. */
    String block(String statements) {
        String quote = "$" + prefix + "$";
        return "DO " + quote + " BEGIN " + statements + " END " + quote + ";";
    }

    static Planned instead(Planned planned, String sql) {
        return new Planned(new PostgresDumpReader.Statement(sql, -1, -1), planned.step(), planned.settings(),
                planned.table(), planned.referenced());
    }

    private void rest(Planned planned) {
        Matcher check = LATE_CHECK.matcher(planned.statement().sql());
        if (!check.matches()) {
            ofIndex(planned);
            return;
        }
        sql("BEGIN;");
        statement(instead(planned, check.group(1) + " NOT VALID;"));
        sql("UPDATE pg_catalog.pg_constraint SET convalidated = true WHERE NOT convalidated"
                + " AND xmin::pg_catalog.text::bigint = pg_catalog.txid_current() % 4294967296;");
        sql("COMMIT;");
    }

    /**
     * An event trigger belongs to the superuser, since PostgreSQL lets no other role have one, and fires in the
     * sessions of users alone. See {@link RdsContainerManager#postgresEventTriggerOwnerSql}.
     */
    private void eventTrigger(Planned planned) {
        Matcher named = EVENT_TRIGGER.matcher(planned.statement().sql());
        if (named.matches() && RdsContainerManager.POSTGRES_EVENT_TRIGGERS.contains(named.group(1))) {
            String other = named.group(1) + "_of_dump";
            if (planned.statement().sql().startsWith("CREATE ")) {
                warning("'event trigger % in database \"%\" is called % now', " + literal(named.group(1))
                        + ", pg_catalog.current_database(), " + literal(other));
            }
            eventTrigger(instead(planned, planned.statement().sql().replaceFirst(named.group(1), other)));
            return;
        }
        String sql = planned.statement().sql();
        Matcher matcher = EVENT_TRIGGER.matcher(sql);
        if (sql.startsWith("ALTER ") && matcher.matches()) {
            String change = matcher.group(2);
            if (change.startsWith(" OWNER TO ")) {
                warning("'event trigger % in database \"%\" belongs to % now', " + literal(matcher.group(1))
                        + ", pg_catalog.current_database(), current_user");
                return;
            }
            if (change.equals(" ENABLE ALWAYS;") || change.equals(" ENABLE REPLICA;")) {
                sql("ALTER EVENT TRIGGER " + matcher.group(1)
                        + (change.equals(" ENABLE ALWAYS;") ? " ENABLE;" : " DISABLE;"));
                return;
            }
        }
        statement(planned);
    }

    void sql(String sql) {
        if (!sql.isEmpty()) {
            script.writeBytes((sql + "\n").getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    private void call(String function) {
        sql("SELECT " + prefix + "." + function + ";");
    }

    void statement(Planned planned) {
        settings(planned);
        PostgresDumpReader.Statement statement = planned.statement();
        sql(statement.sql());
        if (statement.hasRows()) {
            script.writeBytes(dump.substring(statement.rowsFrom(), statement.rowsTo())
                    .getBytes(StandardCharsets.ISO_8859_1));
            sql("\\.");
        }
    }

    /** What the dump had set where the statement stands. */
    void settings(Planned planned) {
        planned.settings().forEach((variable, setting) -> {
            if (!Objects.equals(settings.put(variable, setting), setting)) {
                sql(setting);
            }
        });
    }

    /** A new session of the superuser. */
    private void connect(String database) {
        connect(database, "");
    }

    private void connect(String database, String options) {
        sql(connection(database, options));
        settings.clear();
    }

    private String connection(String database, String options) {
        return "\\connect -reuse-previous=on \"dbname='" + connectionValue(database) + "' user='"
                + connectionValue(superuser) + "'" + options + "\"";
    }

    /** {@code value} for libpq, inside of an argument that psql reads in double quotes. */
    private static String connectionValue(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'").replace("\"", "\"\"");
    }

    /** Read alike whatever the dump has set {@code standard_conforming_strings} to. */
    static String literal(String value) {
        return value == null ? "NULL" : PostgresWire.quoteLiteral(value);
    }

    String own(String sql) {
        return sql.replace("@FLOCI@", prefix);
    }
}
