package io.floci.aws.services.redshift;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Whom a temporary Redshift credential lets in: only a database role that exists, or that AutoCreate
 * lets it create, that may log in, and with groups that exist. A stand-in holds the database's roles
 * and records the statements run on it, so a refusal is seen to leave the database as it was.
 */
class RedshiftDbIdentityProvisionerTest {

    private static final String BACKEND = "000000000000:warehouse";
    /** What each sign-in begins with: the search path first, so no later name means an object of a user. */
    private static final String SEARCH_PATH = "SET search_path = pg_catalog, pg_temp";
    private static final String SCHEMA_GRANT = "GRANT USAGE, CREATE ON SCHEMA public TO PUBLIC";

    private final RedshiftDbIdentityProvisioner provisioner =
            new RedshiftDbIdentityProvisioner(new TempGroupGrantTracker(), new TempRolePasswordTracker());
    /** The database's roles, and whether each may log in. */
    private final Map<String, Boolean> roles = new HashMap<>(Map.of("admin", true));
    private final List<String> executed = new ArrayList<>();
    private boolean nameTaken;

    @Test
    void aRoleThatDoesNotExistIsRefusedWithoutAutoCreate() throws SQLException {
        SQLException refused = refused("restricted", false, List.of());

        assertEquals("role \"restricted\" does not exist", refused.getMessage());
        assertEquals("28000", refused.getSQLState());
        assertEquals(List.of(SEARCH_PATH, SCHEMA_GRANT), executed, "it is neither created nor given a password");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRoleThatMayNotLogInIsRefused(boolean autoCreate) throws SQLException {
        roles.put("etl_readers", false);

        SQLException refused = refused("etl_readers", autoCreate, List.of());

        assertEquals("role \"etl_readers\" is not permitted to log in", refused.getMessage());
        assertEquals("28000", refused.getSQLState());
        assertEquals(List.of(SEARCH_PATH, SCHEMA_GRANT), executed);
    }

    /** PostgreSQL keeps the names that begin with pg_ for roles of its own. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRoleOfPostgresqlsOwnIsRefused(boolean exists) throws SQLException {
        if (exists) {
            roles.put("pg_read_all_data", true);
        }

        SQLException refused = refused("pg_read_all_data", true, List.of());

        assertEquals("role \"pg_read_all_data\" is not permitted for IAM session handover", refused.getMessage());
        assertEquals("28000", refused.getSQLState());
        assertEquals(List.of(SEARCH_PATH, SCHEMA_GRANT), executed);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void aCredentialWithoutARoleIsRefused(String role) throws SQLException {
        assertEquals("28000", refused(role, true, List.of()).getSQLState());
        assertEquals(List.of(), executed);
    }

    /** Another login that creates the role first may see it dropped again. */
    @Test
    void aRoleStillMissingAfterItsCreationIsRefused() throws SQLException {
        nameTaken = true;

        SQLException refused = refused("analyst", true, List.of());

        assertEquals("role \"analyst\" could not be created", refused.getMessage());
        assertEquals("28000", refused.getSQLState());
    }

    @Test
    void aGroupThatDoesNotExistIsRefusedBeforeAnyIsGranted() throws SQLException {
        roles.put("restricted", true);
        roles.put("etl_readers", false);

        SQLException refused = refused("restricted", false, List.of("etl_readers", "etl_writers"));

        assertEquals("role \"etl_writers\" does not exist", refused.getMessage());
        assertEquals("42704", refused.getSQLState());
        assertEquals(List.of(SEARCH_PATH, SCHEMA_GRANT), executed);
    }

    @Test
    void anExistingRoleIsLetInWithItsGroupsForTheSessionOnly() throws SQLException {
        roles.put("restricted", true);
        roles.put("etl_readers", false);

        RedshiftDbIdentityProvisioner.PreparedIdentity prepared = prepare("restricted", false, List.of("etl_readers"));

        assertEquals("restricted", prepared.databaseRole());
        assertNotNull(prepared.backendPassword(), "it logs in as itself, not as the master");
        assertEquals(List.of(SEARCH_PATH, SCHEMA_GRANT, "GRANT \"etl_readers\" TO \"restricted\"",
                "ALTER ROLE \"restricted\" PASSWORD '" + prepared.backendPassword() + "'"), executed);

        executed.clear();
        prepared.releaseLease().run();
        assertEquals(List.of("REVOKE \"etl_readers\" FROM \"restricted\"", "ALTER ROLE \"restricted\" PASSWORD NULL"),
                executed);
    }

    @Test
    void autoCreateMakesARoleThatMayOnlyLogIn() throws SQLException {
        RedshiftDbIdentityProvisioner.PreparedIdentity prepared = prepare("analyst", true, List.of());

        assertEquals("analyst", prepared.databaseRole());
        assertTrue(executed.contains("CREATE ROLE \"analyst\" WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE"),
                executed.toString());
    }

    private SQLException refused(String role, boolean autoCreate, List<String> dbGroups) throws SQLException {
        Connection admin = database();
        return assertThrows(SQLException.class,
                () -> provisioner.prepare(admin, BACKEND, role, autoCreate, dbGroups, this::database));
    }

    private RedshiftDbIdentityProvisioner.PreparedIdentity prepare(String role, boolean autoCreate,
                                                                   List<String> dbGroups) throws SQLException {
        return provisioner.prepare(database(), BACKEND, role, autoCreate, dbGroups, this::database);
    }

    /** A connection to the database as its master user. */
    private Connection database() throws SQLException {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(statement.execute(anyString())).thenAnswer(run -> {
            String sql = run.getArgument(0);
            executed.add(sql);
            if (sql.startsWith("CREATE ROLE ")) {
                if (nameTaken) {
                    throw new SQLException("role already exists", "42710");
                }
                roles.put(sql.split("\"")[1], true);
            }
            return false;
        });
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenAnswer(prepare -> query(prepare.getArgument(0)));
        return connection;
    }

    /** A query of the catalog: of a role by its name, or of a membership, of which the database has none. */
    private PreparedStatement query(String sql) throws SQLException {
        Map<Integer, String> asked = new HashMap<>();
        PreparedStatement query = mock(PreparedStatement.class);
        doAnswer(set -> asked.put(set.getArgument(0), set.getArgument(1))).when(query).setString(anyInt(), anyString());
        ResultSet row = mock(ResultSet.class);
        when(row.next()).thenAnswer(next -> !sql.contains("pg_auth_members") && roles.containsKey(asked.get(1)));
        if (sql.startsWith("SELECT rolcanlogin,")) {
            when(row.getBoolean(1)).thenAnswer(login -> roles.get(asked.get(1)));
            when(row.getBoolean(2)).thenAnswer(current -> "admin".equals(asked.get(1)));
        }
        when(query.executeQuery()).thenReturn(row);
        return query;
    }
}
