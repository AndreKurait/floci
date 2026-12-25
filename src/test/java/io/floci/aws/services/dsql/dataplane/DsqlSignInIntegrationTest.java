package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.dsql.DsqlClusterFixture;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;
import org.postgresql.ssl.NonValidatingFactory;
import org.postgresql.util.PSQLException;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Whom the DSQL endpoint refuses, with IAM enforcement on and no database behind the cluster: every
 * check but the mapped IAM role is made before the database is asked. A client asks for the database
 * {@code other}, which DSQL refuses only once it has let the caller in, so that answer tells a
 * sign-in from a refusal.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DsqlSignInIntegrationTest {

    private static final String ACCOUNT = DsqlClusterFixture.ACCOUNT;
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String ACCESS_DENIED = "unable to accept connection, access denied";
    private static final String CONNECT_ANYWHERE = EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow",
            List.of("dsql:DbConnect", "dsql:DbConnectAdmin"), "*"));
    private static final DsqlDatabases.Backend NO_DATABASE = new DsqlDatabases.Backend("127.0.0.1", 1, "postgres",
            "dbowner", null, RoleNames.IDENTITY, BackendCredentials.TRUST);

    @Inject
    DsqlEndpoint endpoint;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final DsqlCluster served = new DsqlCluster();
    private DsqlClusterFixture cluster;

    @BeforeAll
    void serveACluster() throws IOException {
        cluster = new DsqlClusterFixture(httpPort, endpoint);
        cluster.createWithoutDatabase();
        served.setIdentifier(cluster.identifier());
        served.setArn(cluster.arn());
        served.setAccountId(ACCOUNT);
        served.setRegion(DsqlClusterFixture.REGION);
        served.setEndpoint(cluster.host());
        endpoint.register(served, NO_DATABASE);
    }

    @AfterAll
    void stopServing() {
        endpoint.unregister(served);
        cluster.delete();
    }

    @AfterEach
    void removePolicy() {
        cluster.removePolicy();
    }

    @Test
    void aConnectionWithoutTlsOrAServerNameIsRefusedWhateverItsToken() throws Exception {
        PSQLException plain = answer(cluster.adminToken(), "sslmode", "disable");
        assertEquals("unable to accept connection, SSL is mandatory. AWS Authentication is required.",
                plain.getServerErrorMessage().getMessage());
        assertEquals("08P01", plain.getSQLState());

        PSQLException unnamed = answer(cluster.adminToken(), "sslfactory", NonValidatingFactory.class.getName());
        assertEquals("unable to accept connection, sni was not received", unnamed.getServerErrorMessage().getMessage());
        assertEquals("08P01", unnamed.getSQLState());
    }

    @Test
    void aTokenThatDoesNotSignTheConnectionItComesWithIsRefused() throws Exception {
        assertSignsIn("admin", cluster.adminToken());

        assertEquals("Wrong user to action mapping. user: admin, action: DbConnect",
                refusalHint("admin", cluster.token("DbConnect", "test", "test", Instant.now(), 900, null)));
        assertEquals("Wrong user to action mapping. user: app_role, action: DbConnectAdmin",
                refusalHint("app_role", cluster.adminToken()));

        String expired = refusalHint("admin",
                cluster.token("DbConnectAdmin", "test", "test", Instant.now().minusSeconds(120), 60, null));
        assertTrue(expired.startsWith("Signature expired: "), expired);

        assertNull(refusalHint("admin", "not-a-token"));
        String otherCluster = "abcdefghijklmnopqrstuvwxyz" + cluster.host().substring(cluster.host().indexOf('.'));
        assertNull(refusalHint("admin", SigV4TokenTestHelper.createDsqlToken(otherCluster, DsqlClusterFixture.REGION,
                "DbConnectAdmin", "test", "test", Instant.now(), 900, null)));

        EnforcementFixtures.UserCredentials user = userAllowed(ACCOUNT, CONNECT_ANYWHERE);
        assertSignsIn("admin", adminToken(user));
        assertNull(refusalHint("admin", cluster.token("DbConnectAdmin", user.accessKeyId(), "another secret",
                Instant.now(), 900, null)));
    }

    /** DSQL takes no cross-account access, whatever the other account allows its own users and roles. */
    @Test
    void theCredentialsOfAnotherAccountAreRefused() throws Exception {
        assertSignsIn("admin", adminToken(userAllowed(ACCOUNT, CONNECT_ANYWHERE)));
        assertNull(refusalHint("admin", adminToken(userAllowed(OTHER_ACCOUNT, CONNECT_ANYWHERE))));

        assertSignsIn("admin", token("DbConnectAdmin", sessionOf(roleAllowed(ACCOUNT, CONNECT_ANYWHERE))));
        assertNull(refusalHint("admin",
                token("DbConnectAdmin", sessionOf(roleAllowed(OTHER_ACCOUNT, CONNECT_ANYWHERE)))));
    }

    @Test
    void aCallerWhosePoliciesDoNotAllowItsConnectionIsRefused() throws Exception {
        String elsewhere = "arn:aws:dsql:" + DsqlClusterFixture.REGION + ":" + ACCOUNT
                + ":cluster/abcdefghijklmnopqrstuvwxyz";
        String[] tooLittle = {
            EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "dsql:DbConnect", "*")),
            EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "dsql:DbConnectAdmin", elsewhere)),
            EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "dsql:*", "*") + ","
                    + EnforcementFixtures.statement("Deny", "dsql:DbConnectAdmin", cluster.arn())),
        };
        for (String policy : tooLittle) {
            assertNull(refusalHint("admin", adminToken(userAllowed(ACCOUNT, policy))), policy);
        }
        assertSignsIn("admin", adminToken(userAllowed(ACCOUNT, EnforcementFixtures.policyOf(
                EnforcementFixtures.statement("Allow", "dsql:DbConnectAdmin", cluster.arn())))));
    }

    @Test
    void anExplicitDenyInTheClustersPolicyRefusesOnlyTheCallersItAppliesTo() throws Exception {
        String userName = EnforcementFixtures.uniqueName("dsql");
        String token = adminToken(userAllowed(ACCOUNT, userName, CONNECT_ANYWHERE));
        String userArn = "arn:aws:iam::" + ACCOUNT + ":user/" + userName;

        String[] denials = {
            clusterDeny("{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"}", "dsql:DbConnectAdmin", null),
            clusterDeny("\"*\"", "dsql:DbConnectAdmin", "{\"ArnEquals\":{\"aws:PrincipalArn\":\"" + userArn + "\"}}"),
            clusterDeny("\"*\"", "dsql:DbConnectAdmin", "{\"IpAddress\":{\"aws:SourceIp\":\"127.0.0.1/32\"}}"),
        };
        for (String denial : denials) {
            cluster.putPolicy(denial);
            assertEquals("User: " + userArn + " is not authorized to perform: dsql:DbConnectAdmin on resource: "
                    + cluster.arn() + " with an explicit deny in a resource-based policy",
                    refusalHint("admin", token), denial);
        }

        String[] others = {
            clusterDeny("\"*\"", "dsql:DbConnect", null),
            clusterDeny("\"*\"", "dsql:DbConnectAdmin", "{\"IpAddress\":{\"aws:SourceIp\":\"192.0.2.0/24\"}}"),
        };
        for (String other : others) {
            cluster.putPolicy(other);
            assertSignsIn("admin", token);
        }
    }

    /**
     * A role other than {@code admin} is let in only for the IAM role {@code AWS IAM GRANT} mapped to
     * it, whatever that IAM role's policies allow. The database's answer is a stand-in's; the rest of
     * the sign-in is the endpoint's own.
     */
    @Test
    void aRoleIsRefusedToEveryIamRoleButTheOneMappedToIt() throws Exception {
        String mapped = roleAllowed(ACCOUNT, CONNECT_ANYWHERE);
        String another = roleAllowed(ACCOUNT, CONNECT_ANYWHERE);
        String token = token("DbConnect", sessionOf(mapped));

        assertRoleRefused(admitted("app_role", token, Map.of()));
        assertRoleRefused(admitted("app_role", token, Map.of("app_role", another)));
        assertRoleRefused(admitted("app_role", token, Map.of("another_role", mapped)));
        assertRoleRefused(admitted("app_role", token("DbConnect", sessionOf(another)), Map.of("app_role", mapped)));

        DsqlEndpoint.Admission admission = admitted("app_role", token, Map.of("app_role", mapped));
        assertTrue(admission.allowed());
        assertEquals(mapped, admission.principalArn());
    }

    /** A database that cannot be asked for its mappings lets no role in. */
    @Test
    void aRoleIsRefusedWhileItsMappingCannotBeRead() throws Exception {
        String token = token("DbConnect", sessionOf(roleAllowed(ACCOUNT, CONNECT_ANYWHERE)));

        assertNull(refusalHint("app_role", token));
    }

    /**
     * What the endpoint decides about {@code token} when {@code AWS IAM GRANT} mapped the IAM role
     * {@code mappings} gives for each role of the database.
     */
    private DsqlEndpoint.Admission admitted(String user, String token, Map<String, String> mappings)
            throws SQLException {
        Map<Integer, String> asked = new HashMap<>();
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenAnswer(next -> asked.get(1).equals(mappings.get(asked.get(2)))
                && asked.get(2).equals(asked.get(3)));
        PreparedStatement query = mock(PreparedStatement.class);
        doAnswer(set -> asked.put(set.getArgument(0), set.getArgument(1))).when(query).setString(anyInt(), anyString());
        when(query.executeQuery()).thenReturn(rows);
        Connection database = mock(Connection.class);
        when(database.prepareStatement(contains("sys.iam_pg_role_mappings"))).thenReturn(query);
        try (MockedStatic<DsqlDatabases> databases = mockStatic(DsqlDatabases.class,
                withSettings().mockMaker(MockMakers.INLINE))) {
            databases.when(() -> DsqlDatabases.superuser(NO_DATABASE)).thenReturn(database);
            return endpoint.admit(token, user, cluster.host(), "127.0.0.1");
        }
    }

    private static void assertRoleRefused(DsqlEndpoint.Admission admission) {
        assertFalse(admission.allowed());
        assertEquals("28000", admission.state());
        assertNull(admission.hint());
    }

    private void assertSignsIn(String user, String token) {
        PSQLException answer = answer(token, "user", user);
        assertEquals("database \"other\" is not currently accepting connections",
                answer.getServerErrorMessage().getMessage());
        assertEquals("55000", answer.getSQLState());
    }

    /** Checks the endpoint refuses {@code token} as DSQL refuses a caller, and returns the hint it gives, or null. */
    private String refusalHint(String user, String token) {
        PSQLException refused = answer(token, "user", user);
        assertEquals(ACCESS_DENIED, refused.getServerErrorMessage().getMessage());
        assertEquals("08006", refused.getSQLState());
        return refused.getServerErrorMessage().getHint();
    }

    /** The endpoint's answer to a client that signs in as {@code admin}, with one of its properties changed. */
    private PSQLException answer(String token, String property, String value) {
        Properties properties = cluster.properties("admin", token);
        properties.setProperty(property, value);
        return assertThrows(PSQLException.class, () ->
                JdbcConnections.open("jdbc:postgresql://127.0.0.1:" + endpoint.port() + "/other", properties).close());
    }

    private String adminToken(EnforcementFixtures.UserCredentials user) throws Exception {
        return cluster.token("DbConnectAdmin", user.accessKeyId(), user.secretAccessKey(), Instant.now(), 900, null);
    }

    private String token(String action, EnforcementFixtures.SignedSession session) throws Exception {
        return cluster.token(action, session.accessKeyId(), session.secretAccessKey(), Instant.now(), 900,
                session.sessionToken());
    }

    private EnforcementFixtures.UserCredentials userAllowed(String account, String policy) {
        return userAllowed(account, EnforcementFixtures.uniqueName("dsql"), policy);
    }

    private EnforcementFixtures.UserCredentials userAllowed(String account, String userName, String policy) {
        String authorization = EnforcementFixtures.auth(account, "iam");
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, httpPort, authorization,
                userName);
        EnforcementFixtures.putUserPolicy(httpPort, authorization, userName, "connect", policy);
        return user;
    }

    private String roleAllowed(String account, String policy) {
        return EnforcementFixtures.createRole(cleanup, httpPort, account, "/service/",
                EnforcementFixtures.uniqueName("dsql"), policy);
    }

    private EnforcementFixtures.SignedSession sessionOf(String roleArn) {
        return EnforcementFixtures.assumeRoleForSigning(httpPort, roleArn, "app");
    }

    private static String clusterDeny(String principal, String action, String condition) {
        return EnforcementFixtures.policyOf("{\"Effect\":\"Deny\",\"Principal\":" + principal
                + ",\"Action\":\"" + action + "\",\"Resource\":\"*\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}");
    }
}
