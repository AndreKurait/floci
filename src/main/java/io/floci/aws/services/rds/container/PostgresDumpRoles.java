package io.floci.aws.services.rds.container;

import io.floci.aws.core.common.PostgresWire;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The places where a statement of {@code pg_dump} or {@code pg_dumpall} has the name of a role. */
final class PostgresDumpRoles {

    private static final String ROLE = "(" + PostgresDumpReader.IDENTIFIER + ")";
    private static final String GRANTEE = " (?:TO|FROM) " + ROLE + "(?: WITH GRANT OPTION)?;";
    /** Each group is a role, or a list of them. The first one that fits a statement counts. */
    private static final List<Pattern> FORMS = List.of(
            form("ALTER DEFAULT PRIVILEGES FOR ROLE " + ROLE + " .*" + GRANTEE),
            form("(?:CREATE|ALTER|COMMENT ON|SECURITY LABEL(?: FOR " + PostgresDumpReader.IDENTIFIER
                    + ")? ON) ROLE " + ROLE + "(?:;| .*)"),
            form("ALTER .* OWNER TO " + ROLE + ";"),
            form("GRANT " + ROLE + " TO " + ROLE + "(?: WITH [A-Z, ]+)?;"),
            form("(?:GRANT|REVOKE) .*" + GRANTEE),
            form("SET SESSION AUTHORIZATION " + ROLE + ";"),
            form("CREATE USER MAPPING FOR " + ROLE + " SERVER .*"),
            form("CREATE POLICY " + PostgresDumpReader.IDENTIFIER + " ON " + PostgresDumpReader.IDENTIFIER + "(?:\\."
                    + PostgresDumpReader.IDENTIFIER + ")?(?: AS RESTRICTIVE)?(?: FOR [A-Z]+)? TO ("
                    + PostgresDumpReader.IDENTIFIER + "(?:, " + PostgresDumpReader.IDENTIFIER
                    + ")*+)(?:;| USING .*| WITH CHECK .*)"));
    private static final Pattern NAME = Pattern.compile(PostgresDumpReader.IDENTIFIER);
    /** Who granted a membership, which only the grant itself needs. */
    private static final Pattern GRANTED_BY = Pattern.compile("(GRANT " + PostgresDumpReader.IDENTIFIER + " TO "
            + PostgresDumpReader.IDENTIFIER + "(?: WITH [A-Z, ]+)?) GRANTED BY " + PostgresDumpReader.IDENTIFIER + ";");

    private PostgresDumpRoles() {
    }

    private static Pattern form(String regex) {
        return Pattern.compile(regex, Pattern.DOTALL);
    }

    /** {@code sql} with each role's name put through {@code naming}, and as it is where that changes none. */
    static String rename(String sql, UnaryOperator<String> naming) {
        String statement = GRANTED_BY.matcher(sql).replaceFirst("$1;");
        for (Pattern form : FORMS) {
            Matcher matcher = form.matcher(statement);
            if (matcher.matches()) {
                return rename(statement, matcher.toMatchResult(), naming);
            }
        }
        return statement;
    }

    private static String rename(String statement, MatchResult roles, UnaryOperator<String> naming) {
        StringBuilder renamed = new StringBuilder();
        int from = 0;
        for (int group = 1; group <= roles.groupCount(); group++) {
            renamed.append(statement, from, roles.start(group));
            renamed.append(NAME.matcher(roles.group(group)).replaceAll(role ->
                    Matcher.quoteReplacement(renamed(role.group(), naming))));
            from = roles.end(group);
        }
        return renamed.append(statement, from, statement.length()).toString();
    }

    private static String renamed(String written, UnaryOperator<String> naming) {
        // Without quotes and in capitals it is no role but everybody.
        if (written.equals("PUBLIC")) {
            return written;
        }
        String name = PostgresDumpReader.unquote(written);
        String other = naming.apply(name);
        return other.equals(name) ? written : PostgresWire.quoteIdentifier(other);
    }

    /** The roles that {@code sql} names, in their order. */
    static List<String> of(String sql) {
        List<String> names = new ArrayList<>();
        rename(sql, name -> {
            names.add(name);
            return name;
        });
        return names;
    }
}
