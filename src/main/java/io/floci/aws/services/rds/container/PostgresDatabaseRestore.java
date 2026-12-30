package io.floci.aws.services.rds.container;

import io.floci.aws.core.common.PostgresSuperuserSession;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The psql script that replays a {@code pg_dump} into the one database of a backend whose master user is the superuser
 * and whose other roles stay as they are, as Amazon Redshift's do. The rows of each owner go in as in
 * {@link PostgresRestorePlan}, and only a superuser may connect to the database until the end.
 *
 * <p>A role that the dump names and the backend has not is made: as the source had it where its roles are known, and
 * else as a user without a password. So an owner stays the owner, and nothing of a user falls to a superuser: one who
 * has the name of a superuser here, and was none, gets another name.
 *
 * <p>The script prints the OIDs of the roles it has made, each on a line of its own.
 */
public final class PostgresDatabaseRestore extends PostgresRestorePlan {

    /**
     * @param dump      what {@code pg_dump} wrote, one character for each byte
     * @param roles     what {@code pg_dumpall --roles-only} wrote, in the same way, empty where nobody asked it
     * @param superuser the superuser of the backend the dump is from, null where nobody knows
     */
    public record Source(String dump, String roles, String superuser) {}

    /**
     * @param superuser   its bootstrap superuser
     * @param others      its other roles, and whether each is a superuser
     * @param isNew       whether nobody has used it yet, so the superuser gets the settings he had in the source
     * @param ownSchema   a schema of Floci's own that is there already, so the dump gives it rows alone, and only
     *                    where the backend is new
     * @param afterGrants what runs once the dump has made what holds rows, and its grants
     */
    public record Target(String database, String superuser, Map<String, Boolean> others, boolean isNew,
                         String ownSchema, String afterGrants) {}

    private static final String ANYTHING = "(?:[^\"]|\"(?:[^\"]|\"\")*+\")*?";
    private static final Pattern PG_CATALOG_GRANT = Pattern.compile("(?:GRANT|REVOKE) " + ANYTHING
            + " ON (?:[A-Z]+ )*pg_catalog\\..*", Pattern.DOTALL);
    private static final Pattern EVENT_TRIGGER_OWNER = Pattern.compile("ALTER EVENT TRIGGER "
            + PostgresDumpReader.IDENTIFIER + " OWNER TO .*", Pattern.DOTALL);
    private static final Pattern ROLE_SETTING = Pattern.compile("ALTER ROLE " + PostgresDumpReader.IDENTIFIER
            + " SET .*", Pattern.DOTALL);
    private static final Pattern SUPERUSER = Pattern.compile("ALTER ROLE (" + PostgresDumpReader.IDENTIFIER
            + ") WITH SUPERUSER .*", Pattern.DOTALL);
    private static final Pattern PARAMETER_GRANT = Pattern.compile("GRANT .* ON PARAMETER .*", Pattern.DOTALL);
    /** How many bytes of a name PostgreSQL keeps. */
    private static final int NAME_BYTES = 63;

    private final Source source;
    private final Target target;
    private final Pattern ownRows;
    private final Pattern own;
    private final List<Planned> catalog = new ArrayList<>();
    private final Set<String> superusers = new HashSet<>();
    private final Set<String> taken = new HashSet<>();
    private final Map<String, String> renamed = new HashMap<>();
    private final Set<String> names = new LinkedHashSet<>();

    private PostgresDatabaseRestore(Source source, Target target, String prefix) {
        super(source.dump(), target.superuser(), prefix, new Additions("",
                PostgresSuperuserSession.CATALOG_ONLY_SQL + ";", target.afterGrants(), "", true));
        this.source = source;
        this.target = target;
        this.ownRows = Pattern.compile("(?:COPY |SELECT pg_catalog\\.setval\\(')" + target.ownSchema() + "\\..*",
                Pattern.DOTALL);
        this.own = Pattern.compile("(?:(?:[A-Z]+ )+|(?:GRANT|REVOKE) " + ANYTHING + " ON (?:[A-Z]+ )*)"
                + target.ownSchema() + "[.; ].*", Pattern.DOTALL);
    }

    /** The script for a psql that signs in to the database as its superuser and stops at the first error. */
    public static byte[] script(Source source, Target target) {
        byte[] random = new byte[8];
        new SecureRandom().nextBytes(random);
        return script(source, target, "floci_" + HexFormat.of().formatHex(random));
    }

    static byte[] script(Source source, Target target, String prefix) {
        return new PostgresDatabaseRestore(source, target, prefix).write();
    }

    /**
     * What takes away the {@code roles} with these OIDs, and all that a restore has left that did not come to its end:
     * its connections and roles, the users it made, and the lock on the database. The caller has dropped all other
     * schemas before, in the same transaction.
     */
    public static String cleanUpSql(List<Long> roles) {
        return PostgresRestoreSql.CLEAN_UP_SQL.replace("@ROLES@",
                String.join(",", roles.stream().map(String::valueOf).toList()));
    }

    private byte[] write() {
        List<Planned> rolesOfSource = read(source.roles());
        List<Planned> dump = read(source.dump());
        taken.addAll(target.others().keySet());
        for (Planned planned : rolesOfSource) {
            Matcher superuser = SUPERUSER.matcher(planned.statement().sql());
            if (superuser.matches()) {
                superusers.add(PostgresDumpReader.unquote(superuser.group(1)));
            }
            taken.addAll(PostgresDumpRoles.of(planned.statement().sql()));
        }
        dump.forEach(planned -> taken.addAll(PostgresDumpRoles.of(planned.statement().sql())));
        List<Planned> roles = rolesOfSource.stream().map(this::named).toList();
        List<Planned> statements = new ArrayList<>();
        for (Planned planned : dump) {
            String sql = planned.statement().sql();
            if (ownRows.matcher(sql).matches()) {
                // A backend in use has rows of its own there, and a sequence that is right for them.
                if (target.isNew()) {
                    catalog.add(named(planned));
                }
            } else if (PG_CATALOG_GRANT.matcher(sql).matches()) {
                catalog.add(named(planned));
            } else if (!own.matcher(sql).matches()) {
                statements.add(named(planned));
            }
        }
        // Users may connect until the first COMMIT, and what they have made must not be taken for PostgreSQL's own.
        sql(PostgresSuperuserSession.CATALOG_ONLY_SQL + ";");
        // A statement that fails may have the hash of a password.
        sql("SET log_min_error_statement = panic;");
        sql("\\pset format unaligned");
        sql("\\pset tuples_only on");
        sql("\\o /dev/null");
        sql("BEGIN;");
        sql(own(PostgresRestoreSql.KEEP_OUT_SQL).replace("@NAMES@", array(names)));
        List<Planned> ofSuperuser = roles(roles);
        sql(own(PostgresRestoreSql.NAMED_ROLES_SQL));
        sql("COMMIT;");
        sql("\\o");
        sql(own("SELECT r.oid FROM @FLOCI@_roles.created c JOIN pg_catalog.pg_roles r ON r.rolname = c.name;"));
        sql("\\o /dev/null");
        sql(PostgresRestoreSql.NO_SESSIONS_SQL);
        database(target.database(), statements);
        ofSuperuser.forEach(this::statement);
        sql("BEGIN;");
        sql(own(PostgresRestoreSql.LET_IN_SQL));
        forEach(statements, Step.EVENT_TRIGGERS, this::eventTrigger);
        sql("COMMIT;");
        return script();
    }

    private List<Planned> read(String dump) {
        List<PostgresDumpReader.Section> sections = PostgresDumpReader.read(dump);
        if (sections.size() > 1) {
            throw new IllegalArgumentException("the dump holds more than one database");
        }
        return planned(sections.getFirst().statements());
    }

    /** The statement with the names that its roles have in this backend. */
    private Planned named(Planned planned) {
        String sql = planned.statement().sql();
        String renamed = PostgresDumpRoles.rename(sql, this::nameHere);
        names.addAll(PostgresDumpRoles.of(renamed));
        return renamed.equals(sql) ? planned : instead(planned, renamed);
    }

    /** The superuser is one and the same, and a user of the source who has the name of a superuser here is another. */
    private String nameHere(String role) {
        if (role.equals(source.superuser())) {
            return target.superuser();
        }
        boolean ofSuperuser = role.equals(target.superuser())
                || target.others().getOrDefault(role, false) && !superusers.contains(role);
        return ofSuperuser ? renamed.computeIfAbsent(role, this::freeName) : role;
    }

    private String freeName(String role) {
        for (int number = 1; ; number++) {
            String suffix = number == 1 ? "_of_dump" : "_of_dump_" + number;
            int end = Math.min(role.length(), NAME_BYTES - suffix.length());
            // Not in the middle of a character, whose bytes from the second one on begin with 10 in UTF-8.
            while (end < role.length() && (role.charAt(end) & 0xC0) == 0x80) {
                end--;
            }
            String name = role.substring(0, end) + suffix;
            if (!name.equals(target.superuser()) && taken.add(name)) {
                return name;
            }
        }
    }

    /** Makes the roles that are not there, and returns what sets the superuser's own defaults. */
    private List<Planned> roles(List<Planned> statements) {
        List<Planned> ofSuperuser = new ArrayList<>();
        for (Planned planned : statements) {
            String sql = planned.statement().sql();
            List<String> roles = PostgresDumpRoles.of(sql);
            if (roles.isEmpty() && PARAMETER_GRANT.matcher(sql).matches()) {
                if (target.isNew()) {
                    ofSuperuser.add(planned);
                }
                continue;
            }
            if (roles.isEmpty()) {
                throw new IllegalArgumentException("the roles of the dump hold something else: "
                        + sql.substring(0, Math.min(sql.length(), 60)));
            }
            if (!roles.equals(List.of(target.superuser()))) {
                whereNew(roles, planned);
            } else if (target.isNew() && ROLE_SETTING.matcher(sql).matches()) {
                ofSuperuser.add(planned);
            }
        }
        return ofSuperuser;
    }

    /** What is there keeps its attributes and its groups, so a statement counts where it is about a new role. */
    private void whereNew(List<String> roles, Planned planned) {
        sql(own("SELECT EXISTS (SELECT FROM @FLOCI@_roles.created WHERE name = ANY (")
                + array(roles) + own("::pg_catalog.name[])) AS new \\gset @FLOCI@_"));
        settings(planned);
        sql(own("\\if :@FLOCI@_new"));
        statement(planned);
        sql("\\endif");
    }

    private static String array(Iterable<String> names) {
        List<String> literals = new ArrayList<>();
        names.forEach(name -> literals.add(literal(name)));
        return "ARRAY[" + String.join(",", literals) + "]";
    }

    /** What is Floci's own may have changed since the dump, so a statement about it may fail. */
    @Override
    void afterGrants() {
        catalog.forEach(this::whereItCan);
        super.afterGrants();
    }

    private void whereItCan(Planned planned) {
        sql("\\set ON_ERROR_STOP off");
        statement(planned);
        sql("\\set ON_ERROR_STOP on");
    }

    /** One stays the superuser's where its owner is none here. */
    private void eventTrigger(Planned planned) {
        String sql = planned.statement().sql();
        statement(!EVENT_TRIGGER_OWNER.matcher(sql).matches() ? planned : instead(planned, block(sql
                + " EXCEPTION WHEN insufficient_privilege THEN RAISE WARNING '%', SQLERRM;")));
    }

    @Override
    void ofSuperuserAlone(Planned planned) {
        whereItCan(planned);
    }
}
