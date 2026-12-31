package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;

/**
 * A restore makes an instance of its source's engine, or of MariaDB from MySQL 5.6 and 5.7; one asking for an
 * incompatible engine is refused.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsRestoreEngineIntegrationTest {

    private final String source = "restore-engine-" + UUID.randomUUID().toString().substring(0, 8);
    private final String target = source + "-target";
    private final String snapshot = source + "-snap";

    @AfterEach
    void remove() {
        for (String id : new String[]{target, source}) {
            rds("DeleteDBInstance").formParam("DBInstanceIdentifier", id).formParam("SkipFinalSnapshot", true).post("/");
        }
        rds("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).post("/");
    }

    /** AWS's recorded answer to a MySQL snapshot restored as PostgreSQL. */
    @ParameterizedTest
    @CsvSource({"mysql, 8.0, postgres", "postgres, 16, mysql", "mysql, 8.0, mariadb"})
    void aSnapshotIsNotRestoredToAnotherEngine(String engine, String version, String asked) {
        create(engine, version);
        restoreSnapshot().formParam("Engine", asked).post("/").then().statusCode(400)
                .body(containsString("<Code>InvalidParameterCombination</Code>"))
                .body(containsString("<Message>Requested DBSnapshot and Engine are incompatible.</Message>"));
        noTarget();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "MySQL", ""})
    void aSnapshotIsRestoredToItsOwnEngine(String asked) {
        create("mysql", "5.7");
        restoreSnapshot().formParam("Engine", asked).post("/").then().statusCode(200)
                .body(containsString("<Engine>mysql</Engine>"))
                .body(containsString("<EngineVersion>5.7</EngineVersion>"));
    }

    /** "Amazon RDS selects the DB engine version automatically", of MariaDB. */
    @ParameterizedTest
    @ValueSource(strings = {"5.6", "5.7"})
    void aSnapshotOfAnOlderMysqlIsRestoredAsMariadb(String version) {
        create("mysql", version);
        restoreSnapshot().formParam("Engine", "MariaDB").post("/").then().statusCode(200)
                .body(containsString("<Engine>mariadb</Engine>"))
                .body(containsString("<EngineVersion>" + RdsEngineCatalog.defaultVersion("mariadb")
                        + "</EngineVersion>"));
    }

    @Test
    void aPointInTimeRestoreIsOfItsSourcesEngine() {
        create("postgres", "16");
        restoreToNow().formParam("Engine", "mysql").post("/").then().statusCode(400)
                .body(containsString("<Code>InvalidParameterCombination</Code>"));
        noTarget();
        restoreToNow().formParam("Engine", "postgres").post("/").then().statusCode(200)
                .body(containsString("<Engine>postgres</Engine>"));
    }

    private void create(String engine, String version) {
        rds("CreateDBInstance").formParam("DBInstanceIdentifier", source).formParam("Engine", engine)
                .formParam("EngineVersion", version)
                .formParam("DBInstanceClass", "db.t3.micro").formParam("MasterUsername", "admin")
                .formParam("MasterUserPassword", "Password123!").formParam("AllocatedStorage", 20)
                .formParam("BackupRetentionPeriod", 1).post("/").then().statusCode(200);
        rds("CreateDBSnapshot").formParam("DBInstanceIdentifier", source)
                .formParam("DBSnapshotIdentifier", snapshot).post("/").then().statusCode(200);
    }

    private RequestSpecification restoreSnapshot() {
        return rds("RestoreDBInstanceFromDBSnapshot").formParam("DBInstanceIdentifier", target)
                .formParam("DBSnapshotIdentifier", snapshot);
    }

    private RequestSpecification restoreToNow() {
        return rds("RestoreDBInstanceToPointInTime").formParam("TargetDBInstanceIdentifier", target)
                .formParam("SourceDBInstanceIdentifier", source).formParam("UseLatestRestorableTime", true);
    }

    private void noTarget() {
        rds("DescribeDBInstances").formParam("DBInstanceIdentifier", target).post("/").then().statusCode(404)
                .body(containsString("DBInstanceNotFound"));
    }
}
