package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterAutomatedBackup;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The {@code DeleteAutomatedBackups} of {@code AWS::RDS::DBCluster}: a stack that deletes a cluster
 * declared with {@code false} leaves its automated backups retained, a template that leaves it out
 * deletes them with the cluster, an update changes what a later delete does, and a failed update
 * puts back what the previous template declared.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterDeleteBackupsIntegrationTest {

    private static final String KEEP = ", \"DeleteAutomatedBackups\": false";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-delete-backups");

    @Test
    void aDeleteKeepsTheAutomatedBackupsOfAClusterDeclaredToKeepThem() {
        String resourceId = output(stack.create(template(KEEP, false)), "ResourceId");

        CfnStackWaits.deleteStack(stack.name());

        assertEquals(List.of("retained"), retained(resourceId));
        rds().deleteDBClusterAutomatedBackup(request -> request.dbClusterResourceId(resourceId));
    }

    @Test
    void aDeleteTakesTheAutomatedBackupsOfAClusterThatDoesNotSayOtherwise() {
        String resourceId = output(stack.create(template("", false)), "ResourceId");

        CfnStackWaits.deleteStack(stack.name());

        assertEquals("DBClusterAutomatedBackupNotFoundFault", describeFailure(resourceId));
    }

    @Test
    void anUpdateThatDeclaresTheClusterToKeepItsBackupsChangesWhatTheDeleteDoes() {
        Stack created = stack.create(template("", false));
        String clusterId = output(created, "ClusterId");
        String resourceId = output(created, "ResourceId");

        Stack changed = stack.update(template(KEEP, false), "UPDATE_COMPLETE");
        assertEquals(clusterId, output(changed, "ClusterId"));
        CfnStackWaits.deleteStack(stack.name());

        assertEquals(List.of("retained"), retained(resourceId));
        rds().deleteDBClusterAutomatedBackup(request -> request.dbClusterResourceId(resourceId));
    }

    @Test
    void aFailedUpdatePutsBackWhatThePreviousTemplateDeclared() {
        String resourceId = output(stack.create(template(KEEP, false)), "ResourceId");

        // The cluster takes the new setting, then a later resource fails, so the stack rolls back.
        stack.update(template("", true), "UPDATE_ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stack.name());

        assertEquals(List.of("retained"), retained(resourceId));
        rds().deleteDBClusterAutomatedBackup(request -> request.dbClusterResourceId(resourceId));
    }

    /** The cluster with the {@code properties} given, and a resource that fails after it when {@code laterFails}. */
    private static String template(String properties, boolean laterFails) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"%s}}%s
                }, "Outputs": {
                  "ClusterId": {"Value": {"Ref": "Cluster"}},
                  "ResourceId": {"Value": {"Fn::GetAtt": ["Cluster", "DBClusterResourceId"]}}
                }}
                """.formatted(properties, laterFails ? CfnStackWaits.failingResourceAfter("Cluster") : "");
    }

    /** The status of each automated backup a deleted cluster left. */
    private List<String> retained(String clusterResourceId) {
        List<DBClusterAutomatedBackup> kept = rds().describeDBClusterAutomatedBackups(request ->
                request.dbClusterResourceId(clusterResourceId)).dbClusterAutomatedBackups();
        return kept.stream().map(DBClusterAutomatedBackup::status).toList();
    }

    /** The error code the service answers when it is asked for the backups of {@code clusterResourceId}. */
    private String describeFailure(String clusterResourceId) {
        RdsException failure = assertThrows(RdsException.class, () ->
                rds().describeDBClusterAutomatedBackups(request -> request.dbClusterResourceId(clusterResourceId)));
        return failure.awsErrorDetails().errorCode();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
