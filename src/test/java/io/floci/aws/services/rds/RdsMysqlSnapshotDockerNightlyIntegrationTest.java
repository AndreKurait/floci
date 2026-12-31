package io.floci.aws.services.rds;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testing.RdsRequests;
import io.floci.aws.testing.RdsRequests.SqlWork;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static io.floci.aws.testing.RdsRequests.createMysqlInstance;
import static io.floci.aws.testing.RdsRequests.deleteInstance;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A MySQL or MariaDB instance's snapshot carries its schemas, its roles and its accounts: an
 * instance restored from it holds the same rows, including a schema whose name has a space, and an
 * account created on the source logs in to the restored instance with its own password and reads
 * through the role it was granted. A snapshot requested straight after CreateDBInstance waits for
 * the image to finish initializing the instance. An Aurora MySQL cluster's snapshot carries its rows
 * into a restored cluster the same way, and a MySQL 5.6 or 5.7 instance's into one of MariaDB. Skipped without Docker.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class RdsMysqlSnapshotDockerNightlyIntegrationTest {

    private static final String MASTER_USER = "admin";
    private static final String MASTER_PASSWORD = "Passw0rd12345";
    /** What {@code mysql_native_password} keeps for {@code M4rkedPass}. */
    private static final String HASH = "*836D899CA904407AB24347467CEFB9A5BBF152B0";

    @BeforeEach
    void checkDocker() throws InterruptedException {
        assumeDocker();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "mysql | 8.0 | SET DEFAULT ROLE 'readers' TO 'reader'@'%'",
            "mariadb | 10.11 | SET DEFAULT ROLE 'readers' FOR 'reader'@'%'"})
    void restoredInstanceHoldsTheSourcesRowsRolesAndAccounts(String engine, String version, String defaultRole) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String sourceId = engine + "-snap-src-" + suffix;
        String restoredId = engine + "-snap-dst-" + suffix;
        String snapshotId = engine + "-snap-" + suffix;
        String earlySnapshotId = engine + "-snap-early-" + suffix;
        try {
            int sourcePort = createMysqlInstance(sourceId, engine, version, MASTER_USER, MASTER_PASSWORD);
            rds("CreateDBSnapshot")
                    .formParam("DBInstanceIdentifier", sourceId)
                    .formParam("DBSnapshotIdentifier", earlySnapshotId)
            .when().post("/").then().statusCode(200);
            execute(sourcePort, MASTER_USER, MASTER_PASSWORD,
                    "CREATE TABLE appdb.notes (id INT PRIMARY KEY, body VARCHAR(32))",
                    "INSERT INTO appdb.notes VALUES (1, 'kept')",
                    "CREATE DATABASE `sales data`",
                    "CREATE TABLE `sales data`.totals (amount INT)",
                    "INSERT INTO `sales data`.totals VALUES (7)",
                    "CREATE ROLE 'readers'",
                    "GRANT SELECT ON appdb.* TO 'readers'",
                    "CREATE USER 'reader'@'%' IDENTIFIED BY 'R3aderPass'",
                    "GRANT 'readers' TO 'reader'@'%'",
                    defaultRole,
                    "CREATE USER 'back\\\\nslash'@'%' IDENTIFIED BY 'R3aderPass'",
                    "GRANT SELECT ON appdb.* TO 'back\\\\nslash'@'%'");

            rds("CreateDBSnapshot")
                    .formParam("DBInstanceIdentifier", sourceId)
                    .formParam("DBSnapshotIdentifier", snapshotId)
            .when().post("/").then().statusCode(200);
            int restoredPort = restore(restoredId, snapshotId, engine);

            assertEquals("kept", query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT body FROM appdb.notes WHERE id = 1"));
            assertEquals("7", query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT amount FROM `sales data`.totals"));
            assertEquals("1", query(restoredPort, "reader", "R3aderPass", "SELECT COUNT(*) FROM appdb.notes"));
            assertEquals("1", query(restoredPort, "back\\nslash", "R3aderPass", "SELECT COUNT(*) FROM appdb.notes"));
            assertEquals("1", query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT COUNT(*) FROM mysql.user WHERE User LIKE 'back%'"),
                    "no second account, with a newline in its name");
        } finally {
            deleteInstance(restoredId);
            deleteInstance(sourceId);
            for (String id : new String[] {snapshotId, earlySnapshotId}) {
                rds("DeleteDBSnapshot")
                        .formParam("DBSnapshotIdentifier", id)
                .when().post("/");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"5.7, mysql", "5.7, mariadb", "5.6, mariadb"})
    void aSnapshotOfAnOlderMysqlHoldsTheSourcesRowsAndAccounts(String version, String restoredEngine) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String sourceId = "old-snap-src-" + suffix;
        String restoredId = "old-snap-dst-" + suffix;
        String snapshotId = "old-snap-" + suffix;
        try {
            int sourcePort = createMysqlInstance(sourceId, "mysql", version, MASTER_USER, MASTER_PASSWORD);
            execute(sourcePort, MASTER_USER, MASTER_PASSWORD,
                    "CREATE TABLE appdb.notes (id INT PRIMARY KEY, body VARCHAR(32))",
                    "INSERT INTO appdb.notes VALUES (1, 'kept')",
                    "CREATE USER 'reader'@'%' IDENTIFIED BY 'R3aderPass'",
                    "GRANT SELECT ON appdb.* TO 'reader'@'%'",
                    "CREATE USER 'guest'@'%'",
                    "GRANT SELECT ON appdb.* TO 'guest'@'%'",
                    "CREATE USER 'hashed'@'%' IDENTIFIED WITH mysql_native_password AS '" + HASH + "'",
                    "GRANT SELECT ON appdb.* TO 'hashed'@'%'",
                    "CREATE USER 'stale'@'%' IDENTIFIED BY 'St4lePass'",
                    "ALTER USER 'stale'@'%' PASSWORD EXPIRE",
                    "CREATE USER 'healthcheck'@'%' IDENTIFIED BY 'St4lePass'",
                    "ALTER USER 'healthcheck'@'%' PASSWORD EXPIRE");
            rds("CreateDBSnapshot").formParam("DBInstanceIdentifier", sourceId)
                    .formParam("DBSnapshotIdentifier", snapshotId).post("/").then().statusCode(200);

            int restoredPort = restore(restoredId, snapshotId, restoredEngine);

            assertEquals("mariadb".equals(restoredEngine), query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT VERSION()").contains("MariaDB"));
            assertEquals("kept", query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT body FROM appdb.notes WHERE id = 1"));
            assertEquals("1", query(restoredPort, "reader", "R3aderPass", "SELECT COUNT(*) FROM appdb.notes"));
            assertEquals("1", query(restoredPort, "guest", "", "SELECT COUNT(*) FROM appdb.notes"),
                    "an account made without a password is one on the restored instance too");
            assertEquals("1", query(restoredPort, "hashed", "M4rkedPass", "SELECT COUNT(*) FROM appdb.notes"),
                    "the hash MySQL 5.6 keeps apart from its passwords is the account's password");
            assertEquals("Y", query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT password_expired FROM mysql.user WHERE User = 'stale'"));
        } finally {
            deleteInstance(restoredId);
            deleteInstance(sourceId);
            rds("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshotId).post("/");
        }
    }

    /** An account the server does not print as it is would be another one on the restored instance, or stop it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "mysql | 5.6 | CREATE USER 'o''brien'@'%'",
            "mysql | 5.6 | CREATE USER 'local'@'%';UPDATE mysql.user SET plugin = 'auth_socket' WHERE user = 'local'",
            "mysql | 5.6 | CREATE USER 'sha'@'%' IDENTIFIED WITH sha256_password",
            "mysql | 5.7 | CREATE TABLE appdb.t (`a b` INT);CREATE USER 'ann'@'%';"
                    + "GRANT SELECT (`a b`) ON appdb.t TO 'ann'@'%'",
            "mysql | 5.7 | CREATE USER 'ann'@'%' REQUIRE SUBJECT '/CN=o''brien'",
            "mysql | 8.0 | CREATE USER 'ann'@'%' REQUIRE ISSUER '/CN=o''brien'",
            "mysql | 8.0 | CREATE USER 'ann'@'%' COMMENT 'o''brien'",
            "mariadb | 10.11 | CREATE USER 'ann'@'%' REQUIRE SUBJECT '/CN=o''brien'",
            "mariadb | 10.11 | CREATE USER 'ann'@'%' IDENTIFIED VIA mysql_native_password USING '" + HASH
                    + "' OR unix_socket AS 'o''brien'"})
    void anAccountTheServerDoesNotPrintAsItIsIsNotCopied(String engine, String version, String statements) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String sourceId = "raw-snap-src-" + suffix;
        try {
            int sourcePort = createMysqlInstance(sourceId, engine, version, MASTER_USER, MASTER_PASSWORD);
            execute(sourcePort, MASTER_USER, MASTER_PASSWORD, statements.split(";"));

            rds("CreateDBSnapshot").formParam("DBInstanceIdentifier", sourceId)
                    .formParam("DBSnapshotIdentifier", "raw-snap-" + suffix).post("/").then().statusCode(400)
                    .body(containsString("<Code>InvalidDBInstanceState</Code>"))
                    .body(containsString("Cannot copy accounts with a name, text or plugin the server cannot print "
                            + "as SQL: "));
        } finally {
            deleteInstance(sourceId);
        }
    }

    /** Restores the snapshot to a new instance of {@code engine} and gives its port. */
    private static int restore(String instanceId, String snapshotId, String engine) {
        return rds("RestoreDBInstanceFromDBSnapshot")
                .formParam("DBInstanceIdentifier", instanceId)
                .formParam("DBSnapshotIdentifier", snapshotId)
                .formParam("Engine", engine)
        .when().post("/").then().statusCode(200).extract().xmlPath()
                .getInt("RestoreDBInstanceFromDBSnapshotResponse.RestoreDBInstanceFromDBSnapshotResult"
                        + ".DBInstance.Endpoint.Port");
    }

    @Test
    void restoredClusterHoldsTheSourceClustersRows() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String sourceId = "mysql-csnap-src-" + suffix;
        String restoredId = "mysql-csnap-dst-" + suffix;
        String snapshotId = "mysql-csnap-" + suffix;
        try {
            int sourcePort = rds("CreateDBCluster")
                    .formParam("DBClusterIdentifier", sourceId)
                    .formParam("Engine", "aurora-mysql")
                    .formParam("MasterUsername", MASTER_USER)
                    .formParam("MasterUserPassword", MASTER_PASSWORD)
                    .formParam("DatabaseName", "appdb")
            .when().post("/").then().statusCode(200).extract().xmlPath()
                    .getInt("CreateDBClusterResponse.CreateDBClusterResult.DBCluster.Port");
            execute(sourcePort, MASTER_USER, MASTER_PASSWORD,
                    "CREATE TABLE appdb.notes (id INT PRIMARY KEY, body VARCHAR(32))",
                    "INSERT INTO appdb.notes VALUES (1, 'kept')");

            rds("CreateDBClusterSnapshot")
                    .formParam("DBClusterIdentifier", sourceId)
                    .formParam("DBClusterSnapshotIdentifier", snapshotId)
            .when().post("/").then().statusCode(200);
            int restoredPort = rds("RestoreDBClusterFromSnapshot")
                    .formParam("DBClusterIdentifier", restoredId)
                    .formParam("SnapshotIdentifier", snapshotId)
                    .formParam("Engine", "aurora-mysql")
            .when().post("/").then().statusCode(200).extract().xmlPath()
                    .getInt("RestoreDBClusterFromSnapshotResponse.RestoreDBClusterFromSnapshotResult"
                            + ".DBCluster.Port");

            assertEquals("kept", query(restoredPort, MASTER_USER, MASTER_PASSWORD,
                    "SELECT body FROM appdb.notes WHERE id = 1"));
        } finally {
            for (String id : new String[] {restoredId, sourceId}) {
                rds("DeleteDBCluster")
                        .formParam("DBClusterIdentifier", id)
                        .formParam("SkipFinalSnapshot", "true")
                .when().post("/");
            }
            rds("DeleteDBClusterSnapshot")
                    .formParam("DBClusterSnapshotIdentifier", snapshotId)
            .when().post("/");
        }
    }

    /** Runs the statements in one connection, once the server accepts it (see {@link #whenConnected}). */
    private static void execute(int port, String user, String password, String... statements) {
        whenConnected(port, user, password, connection -> {
            try (Statement statement = connection.createStatement()) {
                for (String sql : statements) {
                    statement.execute(sql);
                }
            }
            return null;
        });
    }

    /** The first column of a query's first row, once the server accepts the connection. */
    private static String query(int port, String user, String password, String sql) {
        return whenConnected(port, user, password, connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(sql)) {
                rows.next();
                return rows.getString(1);
            }
        });
    }

    /** Runs {@code work} once, in a new connection, as {@link RdsRequests#whenConnected} does. */
    private static <T> T whenConnected(int port, String user, String password, SqlWork<T> work) {
        return RdsRequests.whenConnected(() -> connect(port, user, password), work);
    }

    private static Connection connect(int port, String user, String password) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("useSSL", "false");
        properties.setProperty("allowPublicKeyRetrieval", "true");
        properties.setProperty("connectTimeout", "10000");
        properties.setProperty("socketTimeout", "10000");
        return JdbcConnections.open("jdbc:mysql://127.0.0.1:" + port + "/", properties);
    }
}
