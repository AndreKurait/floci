package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.neptune.NeptuneClient;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** As {@link CloudFormationUnchangedSettingsIamIntegrationTest}, for the databases of the RDS API. */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class CloudFormationUnchangedDatabaseSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    /** Any change of a resource needs the right to pass the roles its template gives it. */
    private static final String STACKS_AND_ROLES = STACKS_ONLY + "," + allow("iam:PassRole");

    private static final String LOGIN = "\"MasterUsername\":\"dbadmin\",\"MasterUserPassword\":\"password123\",";
    private static final String TAGS = "\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"},{\"Key\":\"stage\","
            + "\"Value\":\"one\"}]";

    @Test
    void aDocumentDbClusterKeepsWhatAnUpdateLeaves() {
        String template = resource("AWS::DocDB::DBCluster", LOGIN + """
                "DeletionProtection":true,"BackupRetentionPeriod":7,""" + TAGS);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        DocDbClient docDb = AwsTestClients.create(DocDbClient.builder(), account, Region.US_EAST_1, baseUri);
        String id = docDb.describeDBClusters().dbClusters().getFirst().dbClusterIdentifier();
        String arn = docDb.describeDBClusters().dbClusters().getFirst().dbClusterArn();
        docDb.modifyDBCluster(request -> request.dbClusterIdentifier(id).deletionProtection(false)
                .backupRetentionPeriod(3));
        docDb.addTagsToResource(request -> request.resourceName(arn).tags(tag -> tag.key("team").value("blue")));
        Supplier<List<Object>> settings = () -> docDb.describeDBClusters().dbClusters().stream()
                .<Object>flatMap(cluster -> Stream.of(cluster.deletionProtection(), cluster.backupRetentionPeriod()))
                .toList();
        Supplier<List<String>> tags = () -> docDb.listTagsForResource(request -> request.resourceName(arn)).tagList()
                .stream().map(tag -> tag.key() + "=" + tag.value()).sorted().toList();

        String backedUp = template.replace("\"BackupRetentionPeriod\":7", "\"BackupRetentionPeriod\":9");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("rds:ModifyDBCluster")), backedUp, "UPDATE_COMPLETE");
        assertEquals(List.of("stage=one", "team=blue"), tags.get());
        docDb.modifyDBCluster(request -> request.dbClusterIdentifier(id).deletionProtection(false)
                .backupRetentionPeriod(3));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("rds:AddTagsToResource")),
                backedUp.replace("\"one\"", "\"two\""), "UPDATE_COMPLETE");
        assertEquals(List.of("stage=two", "team=red"), tags.get());
        assertEquals(List.of(false, 3), settings.get());
        docDb.close();
    }

    @Test
    void aNeptuneClusterKeepsWhatAnUpdateLeaves() {
        String role = "arn:aws:iam::" + account + ":role/";
        String template = resource("AWS::Neptune::DBCluster", """
                "DeletionProtection":true,"BackupRetentionPeriod":7,"AssociatedRoles":[{"RoleArn":"%sgiven"}],"""
                .formatted(role) + TAGS);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        NeptuneClient neptune = AwsTestClients.create(NeptuneClient.builder(), account, Region.US_EAST_1, baseUri);
        String id = neptune.describeDBClusters().dbClusters().getFirst().dbClusterIdentifier();
        String arn = neptune.describeDBClusters().dbClusters().getFirst().dbClusterArn();
        neptune.removeRoleFromDBCluster(request -> request.dbClusterIdentifier(id).roleArn(role + "given"));
        neptune.addTagsToResource(request -> request.resourceName(arn).tags(tag -> tag.key("team").value("blue")));
        Supplier<List<Object>> settings = () -> neptune.describeDBClusters().dbClusters().stream()
                .<Object>flatMap(cluster -> Stream.of(cluster.deletionProtection(), cluster.backupRetentionPeriod(),
                        cluster.associatedRoles().size())).toList();
        Supplier<List<String>> tags = () -> neptune.listTagsForResource(request -> request.resourceName(arn)).tagList()
                .stream().map(tag -> tag.key() + "=" + tag.value()).sorted().toList();

        String backedUp = template.replace("\"BackupRetentionPeriod\":7", "\"BackupRetentionPeriod\":9");
        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:ModifyDBCluster")), backedUp, "UPDATE_COMPLETE");
        assertEquals(List.of(true, 9, 0), settings.get());
        assertEquals(List.of("stage=one", "team=blue"), tags.get());
        neptune.modifyDBCluster(request -> request.dbClusterIdentifier(id).deletionProtection(false)
                .backupRetentionPeriod(3));

        String retagged = backedUp.replace("\"one\"", "\"two\"");
        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:AddTagsToResource")), retagged, "UPDATE_COMPLETE");
        assertEquals(List.of("stage=two", "team=red"), tags.get());
        assertEquals(List.of(false, 3, 0), settings.get());

        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:AddRoleToDBCluster", "rds:RemoveRoleFromDBCluster")),
                retagged.replace("role/given", "role/other"), "UPDATE_COMPLETE");
        assertEquals(List.of(false, 3, 1), settings.get());
        neptune.close();
    }
}
