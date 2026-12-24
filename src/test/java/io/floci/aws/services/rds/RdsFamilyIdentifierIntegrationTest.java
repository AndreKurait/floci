package io.floci.aws.services.rds;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbClusterAlreadyExistsException;
import software.amazon.awssdk.services.rds.model.DbInstanceAlreadyExistsException;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * RDS, DocumentDB and Neptune share the identifiers of their clusters and instances, as they share the ARNs: a create
 * of one is refused under a name another holds, in the words AWS's evaluation suite records for the three.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsFamilyIdentifierIntegrationTest {

    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";
    private static final Map<String, String> NAMESPACES = Map.of(
            "aurora-postgresql", "RDS", "docdb", "DocDB", "neptune", "Neptune");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("rds-family");

    @ParameterizedTest(name = "{1} under a name {0} holds")
    @CsvSource({"docdb,neptune", "neptune,docdb", "aurora-postgresql,neptune", "aurora-postgresql,docdb",
            "docdb,aurora-postgresql", "neptune,aurora-postgresql"})
    void aNameOneServiceHoldsIsRefusedToTheOthers(String holder, String engine) {
        String name = stack.name();
        createCluster(name, holder);
        createInstance(name, name, holder);
        String other = name + "-other";
        createCluster(other, engine);
        try {
            assertRefused(DbClusterAlreadyExistsException.class, "DBClusterAlreadyExistsFault",
                    "DB Cluster already exists", () -> createCluster(name, engine));
            assertInstanceRefused(() -> createInstance(name, other, engine));

            stack.create(KEPT);
            assertRefusedInAStack("DBCluster", name, engine, """
                    "DBClusterIdentifier": "%s", %s""".formatted(name, login(engine)));
            assertRefusedInAStack("DBInstance", name, engine, """
                    "DBInstanceIdentifier": "%s", "DBClusterIdentifier": "%s", "DBInstanceClass": "db.r5.large" """
                    .formatted(name, other));

            assertEquals(holder, rds().describeDBClusters(request -> request.dbClusterIdentifier(name))
                    .dbClusters().getFirst().engine());
        } finally {
            rds().deleteDBInstance(request -> request.dbInstanceIdentifier(name).skipFinalSnapshot(true));
            for (String cluster : new String[] {name, other}) {
                rds().deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
            }
        }
    }

    @ParameterizedTest(name = "a copy under a name {0} holds")
    @ValueSource(strings = {"docdb", "neptune"})
    void aCopyOfAnInstanceIsRefusedUnderANameAnotherServiceHolds(String holder) {
        String name = stack.name();
        createCluster(name, holder);
        createInstance(name, name, holder);
        String source = name + "-source";
        rds().createDBInstance(request -> request.dbInstanceIdentifier(source).engine("postgres")
                .dbInstanceClass("db.t3.micro").allocatedStorage(20).backupRetentionPeriod(1)
                .masterUsername("dbadmin").masterUserPassword("secret99password"));
        try {
            rds().createDBSnapshot(request -> request.dbSnapshotIdentifier(source).dbInstanceIdentifier(source));

            assertInstanceRefused(() -> rds().createDBInstanceReadReplica(request -> request
                    .dbInstanceIdentifier(name).sourceDBInstanceIdentifier(source)));
            assertInstanceRefused(() -> rds().restoreDBInstanceFromDBSnapshot(request -> request
                    .dbInstanceIdentifier(name).dbSnapshotIdentifier(source)));
            assertInstanceRefused(() -> rds().restoreDBInstanceToPointInTime(request -> request
                    .targetDBInstanceIdentifier(name).sourceDBInstanceIdentifier(source)
                    .useLatestRestorableTime(true)));
        } finally {
            rds().deleteDBSnapshot(request -> request.dbSnapshotIdentifier(source));
            for (String instance : new String[] {source, name}) {
                rds().deleteDBInstance(request -> request.dbInstanceIdentifier(instance).skipFinalSnapshot(true));
            }
            rds().deleteDBCluster(request -> request.dbClusterIdentifier(name).skipFinalSnapshot(true));
        }
    }

    private static void assertInstanceRefused(Runnable create) {
        assertRefused(DbInstanceAlreadyExistsException.class, "DBInstanceAlreadyExists",
                "DB instance already exists", create);
    }

    private static void assertRefused(Class<? extends AwsServiceException> type, String code, String message,
                                      Runnable create) {
        AwsServiceException refused = assertThrows(type, create::run);
        assertEquals(400, refused.statusCode());
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }

    private void assertRefusedInAStack(String type, String name, String engine, String properties) {
        String rdsEngine = "aurora-postgresql".equals(engine) ? ", \"Engine\": \"aurora-postgresql\"" : "";
        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"},
                  "Taken": {"Type": "AWS::%s::%s", "Properties": {%s%s}}}}"""
                .formatted(NAMESPACES.get(engine), type, properties, rdsEngine), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
    }

    private static String login(String engine) {
        return "neptune".equals(engine) ? "\"DeletionProtection\": false"
                : "\"MasterUsername\": \"dbadmin\", \"MasterUserPassword\": \"secret99password\"";
    }

    private void createCluster(String name, String engine) {
        rds().createDBCluster(request -> {
            request.dbClusterIdentifier(name).engine(engine);
            if (!"neptune".equals(engine)) {
                request.masterUsername("dbadmin").masterUserPassword("secret99password");
            }
        });
    }

    private void createInstance(String name, String cluster, String engine) {
        rds().createDBInstance(request -> request.dbInstanceIdentifier(name).dbClusterIdentifier(cluster)
                .engine(engine).dbInstanceClass("db.r5.large"));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
