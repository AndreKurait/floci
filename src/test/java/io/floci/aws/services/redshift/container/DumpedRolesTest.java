package io.floci.aws.services.redshift.container;

import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.TempGroupGrantTracker;
import io.floci.aws.services.redshift.TempRolePasswordTracker;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DumpedRolesTest {

    /** The dump of a database, which pg_dump begins with a comment of its own. */
    private static final String DUMP = "--\n-- PostgreSQL database dump\n--\n\nSELECT 1;\n";

    @Test
    void theFirstLineBringsTheUsersByteForByte() {
        String superuser = "a \"b\"\nc\u00C3\u00A9";
        String roles = "CREATE ROLE \"d\ne\";\nALTER ROLE \"d\ne\" WITH LOGIN PASSWORD 'SCRAM-SHA-256$4096:x==$y=';"
                + "\u0081\n";
        String line = DumpedRoles.line(superuser, roles);

        assertEquals(new DumpedRoles(superuser, roles, DUMP), DumpedRoles.of(line + DUMP, "another"));
        assertEquals(line.length() - 1, line.indexOf('\n'), "a second line would be a statement");
    }

    @Test
    void theDumpOfAnEarlierVersionHasNoUsers() {
        assertEquals(new DumpedRoles("admin", "", DUMP), DumpedRoles.of(DUMP, "admin"));
        assertNull(DumpedRoles.of(DUMP, null).superuser());
    }

    /** Else a group that a session had for its own time would be its user's for ever in what is restored. */
    @Test
    void whatASessionHasForItsOwnTimeIsNotDumped() throws SQLException {
        TempGroupGrantTracker groups = new TempGroupGrantTracker();
        TempRolePasswordTracker passwords = new TempRolePasswordTracker();
        groups.acquire("1:w", "caf\u00e9", List.of("st\"aff"), group -> { });
        groups.acquire("1:other", "alice", List.of("etl"), group -> { });
        passwords.acquire("1:w", "caf\u00e9", () -> "own$1:hash", password -> { });
        passwords.acquire("1:w", "bob", () -> null, password -> { });
        String dumped = """
                --
                -- Roles
                --

                CREATE ROLE "caf\u00c3\u00a9";
                ALTER ROLE "caf\u00c3\u00a9" WITH NOSUPERUSER LOGIN CONNECTION LIMIT 3 PASSWORD 'temporary' \
                VALID UNTIL 'infinity';
                ALTER ROLE bob WITH NOSUPERUSER LOGIN PASSWORD 'temporary';
                ALTER ROLE alice WITH NOSUPERUSER LOGIN PASSWORD 'alice''s own';
                GRANT etl TO "caf\u00c3\u00a9" GRANTED BY admin;
                GRANT "st""aff" TO "caf\u00c3\u00a9" GRANTED BY admin;
                GRANT "st""aff" TO alice WITH ADMIN OPTION GRANTED BY admin;
                GRANT etl TO alice;
                """;

        try (RedshiftDbIdentityProvisioner.TemporaryAccess temporary =
                     new RedshiftDbIdentityProvisioner(groups, passwords).temporaryAccess("1:w")) {
            assertEquals("""
                    CREATE ROLE "caf\u00c3\u00a9";
                    ALTER ROLE "caf\u00c3\u00a9" WITH NOSUPERUSER LOGIN CONNECTION LIMIT 3 PASSWORD 'own$1:hash' \
                    VALID UNTIL 'infinity';
                    ALTER ROLE bob WITH NOSUPERUSER LOGIN;
                    ALTER ROLE alice WITH NOSUPERUSER LOGIN PASSWORD 'alice''s own';
                    GRANT etl TO "caf\u00c3\u00a9" GRANTED BY admin;
                    GRANT "st""aff" TO alice WITH ADMIN OPTION GRANTED BY admin;
                    GRANT etl TO alice;
                    """, DumpedRoles.lasting(dumped, temporary));
        }
    }

    /** A user can write such a line into a comment or a row of the database, but not in front of the dump. */
    @Test
    void aLineOfThatFormInsideTheDumpBringsNobody() {
        String planted = DUMP + DumpedRoles.line("mallory", "ALTER ROLE mallory WITH SUPERUSER;\n") + "SELECT 2;\n";

        assertEquals(new DumpedRoles("admin", "", planted), DumpedRoles.of(planted, "admin"));
        String line = DumpedRoles.line("admin", "CREATE ROLE alice;\n");
        assertEquals(new DumpedRoles("admin", "CREATE ROLE alice;\n", planted), DumpedRoles.of(line + planted, "x"));
    }
}
