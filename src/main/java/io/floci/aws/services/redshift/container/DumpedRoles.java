package io.floci.aws.services.redshift.container;

import io.floci.aws.services.rds.container.PostgresDumpReader;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner.TemporaryAccess;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A snapshot's dump with the users of its backend, which {@code pg_dump} leaves out. They stand in a comment on the
 * first line, so what does not know them passes over it. A user writes no part of that line: {@code pg_dump} begins
 * with a comment of its own, and one of this kind further down is a text like any other.
 *
 * @param superuser the superuser of the backend, null where nobody knows him
 * @param roles     what {@code pg_dumpall --roles-only} wrote, one character for each byte, empty for the dump of an
 *                  earlier version
 * @param dump      what {@code pg_dump} wrote, in the same way
 */
public record DumpedRoles(String superuser, String roles, String dump) {

    private static final String BEGIN = "-- Floci: superuser and roles: ";
    private static final Pattern MEMBERSHIP = Pattern.compile("GRANT (" + PostgresDumpReader.IDENTIFIER + ") TO ("
            + PostgresDumpReader.IDENTIFIER + ")(?: .*)?;", Pattern.DOTALL);
    private static final Pattern PASSWORD = Pattern.compile("(ALTER ROLE (" + PostgresDumpReader.IDENTIFIER
            + ") WITH [^']*) PASSWORD '(?:[^']|'')*+'(.*)", Pattern.DOTALL);

    /** The first line of the dump. */
    static String line(String superuser, String roles) {
        return BEGIN + encoded(superuser) + " " + encoded(roles) + "\n";
    }

    /**
     * What {@code pg_dumpall} wrote without what a session has for its own time alone: its groups are left out, and
     * its user keeps the password that was his before.
     */
    static String lasting(String roles, TemporaryAccess temporary) {
        return PostgresDumpReader.read(roles).stream().flatMap(section -> section.statements().stream())
                .map(PostgresDumpReader.Statement::sql)
                .filter(sql -> {
                    Matcher membership = MEMBERSHIP.matcher(sql);
                    return !membership.matches() || !temporary.hasGroup(name(membership.group(2)),
                            name(membership.group(1)));
                })
                .map(sql -> ownPassword(sql, temporary)).collect(Collectors.joining("\n", "", "\n"));
    }

    private static String ownPassword(String sql, TemporaryAccess temporary) {
        Matcher password = PASSWORD.matcher(sql);
        if (!password.matches() || !temporary.hasPassword(name(password.group(2)))) {
            return sql;
        }
        return password.group(1) + temporary.ownPasswordHash(name(password.group(2)))
                .map(hash -> " PASSWORD '" + hash.replace("'", "''") + "'").orElse("") + password.group(3);
    }

    /** The name as Floci has it, from one character for each byte. */
    private static String name(String identifier) {
        return new String(PostgresDumpReader.unquote(identifier).getBytes(StandardCharsets.ISO_8859_1),
                StandardCharsets.UTF_8);
    }

    /** {@code dump} with its users, or with {@code superuser} alone where an earlier version took it. */
    public static DumpedRoles of(String dump, String superuser) {
        if (!dump.startsWith(BEGIN)) {
            return new DumpedRoles(superuser, "", dump);
        }
        int end = dump.indexOf('\n');
        String[] encoded = dump.substring(BEGIN.length(), end).split(" ");
        return new DumpedRoles(decoded(encoded[0]), decoded(encoded[1]), dump.substring(end + 1));
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String decoded(String text) {
        return new String(Base64.getDecoder().decode(text), StandardCharsets.ISO_8859_1);
    }
}
