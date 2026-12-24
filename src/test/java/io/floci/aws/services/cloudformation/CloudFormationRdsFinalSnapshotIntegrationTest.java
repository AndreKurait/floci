package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBSnapshot;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.time.Instant;
import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DeletionPolicy: Snapshot} on {@code AWS::RDS::DBCluster} and {@code AWS::RDS::DBInstance}: a delete of the
 * stack, of the resource by an update, and the rollback of a create takes the snapshot before it deletes, and a
 * snapshot that cannot be taken fails the delete and keeps the instance.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsFinalSnapshotIntegrationTest {

    private static final String TOPIC = """
            ,
              "Topic": {"Type": "AWS::SNS::Topic"}""";

    private static final String TOPIC_ONLY = """
            {"Resources": {"Topic": {"Type": "AWS::SNS::Topic"}}}
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-final-snapshot");

    /** A database a test retains keeps its port on the server, which the classes after this one share. */
    @AfterEach
    void deleteTheDatabasesTheStackLeft() {
        RdsClient rds = rds();
        rds.describeDBInstances().dbInstances().stream().map(DBInstance::dbInstanceIdentifier)
                .filter(id -> id.startsWith(stack.name()))
                .forEach(id -> rds.deleteDBInstance(request -> request.dbInstanceIdentifier(id)
                        .skipFinalSnapshot(true)));
        rds.describeDBClusters().dbClusters().stream().map(DBCluster::dbClusterIdentifier)
                .filter(id -> id.startsWith(stack.name()))
                .forEach(id -> rds.deleteDBCluster(request -> request.dbClusterIdentifier(id)
                        .skipFinalSnapshot(true)));
    }

    @Test
    void aStackDeleteSnapshotsAClusterUnderSnapshotBeforeItIsDeleted() {
        String clusterId = output(stack.create(clusterTemplate("aurora-postgresql", "Snapshot", "")), "ClusterId");

        CfnStackWaits.deleteStack(stack.name());

        assertEquals(1, clusterSnapshots(clusterId).size());
        assertEquals("DBClusterNotFoundFault", describeClusterFailure(clusterId));
    }

    @Test
    void aStackDeleteSnapshotsAnInstanceUnderSnapshotBeforeItIsDeleted() {
        String dbId = output(stack.create(instanceTemplate("postgres", "Snapshot")), "DbId");

        CfnStackWaits.deleteStack(stack.name());

        assertEquals(1, instanceSnapshots(dbId).size());
        assertEquals("DBInstanceNotFound", describeInstanceFailure(dbId));
    }

    @Test
    void aStackDeleteTakesNoSnapshotOfAClusterUnderDelete() {
        String clusterId = output(stack.create(clusterTemplate("aurora-postgresql", "Delete", "")), "ClusterId");

        CfnStackWaits.deleteStack(stack.name());

        assertTrue(clusterSnapshots(clusterId).isEmpty());
        assertEquals("DBClusterNotFoundFault", describeClusterFailure(clusterId));
    }

    @Test
    void anUpdateThatDropsAClusterUnderSnapshotSnapshotsItBeforeItIsDeleted() {
        String clusterId = output(stack.create(clusterTemplate("aurora-postgresql", "Snapshot", TOPIC)), "ClusterId");

        stack.update(TOPIC_ONLY, "UPDATE_COMPLETE");

        assertEquals(1, clusterSnapshots(clusterId).size());
        assertEquals("DBClusterNotFoundFault", describeClusterFailure(clusterId));
    }

    @Test
    void aRollbackOfACreateSnapshotsAClusterThatWasCompleteUnderSnapshot() {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String template = clusterTemplate("aurora-postgresql", "Snapshot", CfnStackWaits.failingResourceAfter("Cluster"));
        cloudFormation.createStack(request -> request.stackName(stack.name()).templateBody(template));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "ROLLBACK_COMPLETE");

        assertEquals(1, clusterSnapshots(stack.name()).size());
        assertEquals("DBClusterNotFoundFault", describeClusterFailure(stack.name()));
        CfnStackWaits.deleteStack(stack.name());
    }

    @Test
    void anInstanceThatCannotBeSnapshotIsKeptAndTheStackDeleteFailsWithTheReason() {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String dbId = output(stack.create(instanceTemplate("sqlserver-ex", "Snapshot")), "DbId");

        cloudFormation.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "DELETE_FAILED");

        String reason = cloudFormation.describeStackEvents(request -> request.stackName(stack.name())).stackEvents()
                .stream().filter(event -> "Db".equals(event.logicalResourceId())
                        && "DELETE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse("");
        assertTrue(reason.contains("Could not take the final snapshot"), reason);
        assertTrue(reason.contains("not supported for engine SQLSERVER"), reason);
        assertEquals(dbId, rds().describeDBInstances(request -> request.dbInstanceIdentifier(dbId))
                .dbInstances().get(0).dbInstanceIdentifier());
        assertTrue(instanceSnapshots(dbId).isEmpty());

        cloudFormation.deleteStack(request -> request.stackName(stack.name()).retainResources("Db"));
        CfnStackWaits.awaitStackDeleted(stack.name());
    }

    @Test
    void aSnapshotLeftByADeleteThatFailedIsReplacedByTheNextDeleteOfTheInstance() {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String dbId = output(stack.create(instanceTemplate("postgres", "Snapshot").replace("\"Engine\"",
                "\"DeletionProtection\": true, \"Engine\"")), "DbId");

        cloudFormation.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "DELETE_FAILED");
        Instant first = rds().describeDBSnapshots(request -> request.dbInstanceIdentifier(dbId)).dbSnapshots().get(0)
                .snapshotCreateTime();
        assertEquals(dbId, rds().describeDBInstances(request -> request.dbInstanceIdentifier(dbId))
                .dbInstances().get(0).dbInstanceIdentifier());

        rds().modifyDBInstance(request -> request.dbInstanceIdentifier(dbId).deletionProtection(false)
                .applyImmediately(true));
        while (!Instant.now().isAfter(first)) {
            Thread.onSpinWait();
        }
        cloudFormation.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStackDeleted(stack.name());

        List<DBSnapshot> snapshots = rds().describeDBSnapshots(request -> request.dbInstanceIdentifier(dbId))
                .dbSnapshots();
        assertEquals(1, snapshots.size());
        assertTrue(snapshots.get(0).snapshotCreateTime().isAfter(first), "the snapshot is the one of the last delete");
        assertEquals("DBInstanceNotFound", describeInstanceFailure(dbId));
    }

    /** The cluster of {@code engine} under {@code policy}, and the {@code more} resources after it. */
    private String clusterTemplate(String engine, String policy, String more) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DeletionPolicy": "%s", "Properties": {
                    "DBClusterIdentifier": "%s", "Engine": "%s", "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123"}}%s
                }, "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}
                """.formatted(policy, stack.name(), engine, more);
    }

    private static String instanceTemplate(String engine, String policy) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "DeletionPolicy": "%s", "Properties": {
                    "Engine": "%s", "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20,
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"}}
                }, "Outputs": {"DbId": {"Value": {"Ref": "Db"}}}}
                """.formatted(policy, engine);
    }

    private List<String> clusterSnapshots(String clusterId) {
        return rds().describeDBClusterSnapshots(request -> request.dbClusterIdentifier(clusterId))
                .dbClusterSnapshots().stream().map(snapshot -> snapshot.dbClusterSnapshotIdentifier()).toList();
    }

    private List<String> instanceSnapshots(String instanceId) {
        return rds().describeDBSnapshots(request -> request.dbInstanceIdentifier(instanceId))
                .dbSnapshots().stream().map(snapshot -> snapshot.dbSnapshotIdentifier()).toList();
    }

    private String describeClusterFailure(String clusterId) {
        RdsException failure = assertThrows(RdsException.class,
                () -> rds().describeDBClusters(request -> request.dbClusterIdentifier(clusterId)));
        return failure.awsErrorDetails().errorCode();
    }

    private String describeInstanceFailure(String instanceId) {
        RdsException failure = assertThrows(RdsException.class,
                () -> rds().describeDBInstances(request -> request.dbInstanceIdentifier(instanceId)));
        return failure.awsErrorDetails().errorCode();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
