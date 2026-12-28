package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code ReplicationSourceIdentifier} of {@code AWS::RDS::DBCluster}: the new cluster is a read replica of the source
 * and has its credentials. An update sends nothing for the property, so the cluster stays the replica it is.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterReadReplicaIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-replica");

    private RdsClient rds;

    @BeforeEach
    void openClient() {
        rds = stack.client(RdsClient.builder());
    }

    @AfterEach
    void closeClient() {
        rds.close();
    }

    @Test
    void aClusterIsAReadReplicaOfItsSourceAndStaysOneWhenTheTemplateDropsTheSource() {
        String source = "\"ReplicationSourceIdentifier\": {\"Fn::GetAtt\": [\"Source\", \"DBInstanceArn\"]}";
        String id = output(stack.create(template(source + ", \"BackupRetentionPeriod\": 3")), "ClusterId");
        DBCluster created = describe(id);
        String sourceArn = rds.describeDBInstances().dbInstances().stream()
                .filter(instance -> instance.readReplicaDBClusterIdentifiers().equals(List.of(id)))
                .findFirst().orElseThrow().dbInstanceArn();
        assertEquals(sourceArn, created.replicationSourceIdentifier());
        assertEquals("shopadmin", created.masterUsername());
        assertEquals("shopdata", created.databaseName());
        assertEquals(3, created.backupRetentionPeriod());

        assertEquals(id, output(stack.update(template(source + ", \"BackupRetentionPeriod\": 5"),
                "UPDATE_COMPLETE"), "ClusterId"));
        assertEquals(5, describe(id).backupRetentionPeriod());

        assertEquals(id, output(stack.update(template("\"BackupRetentionPeriod\": 5"), "UPDATE_COMPLETE"),
                "ClusterId"));
        assertEquals(sourceArn, describe(id).replicationSourceIdentifier());
    }

    @Test
    void aLoginBesideTheSourceIsRefused() {
        stack.create(template("\"ReplicationSourceIdentifier\": {\"Fn::GetAtt\": [\"Source\", \"DBInstanceArn\"]}, "
                + "\"MasterUsername\": \"other\", \"MasterUserPassword\": \"password456\""), "ROLLBACK_COMPLETE");

        String reason = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(reason.contains("Cannot specify user name"), reason);
    }

    private static String template(String properties) {
        return """
                {"Resources": {
                  "Source": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "EngineVersion": "16.3", "DBInstanceClass": "db.m6g.large", "AllocatedStorage": "20",
                    "MasterUsername": "shopadmin", "MasterUserPassword": "password123", "DBName": "shopdata"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DependsOn": "Source", "Properties": {
                    "Engine": "aurora-postgresql", "EngineVersion": "16.3", %s}}
                }, "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}
                """.formatted(properties);
    }

    private DBCluster describe(String id) {
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }
}
