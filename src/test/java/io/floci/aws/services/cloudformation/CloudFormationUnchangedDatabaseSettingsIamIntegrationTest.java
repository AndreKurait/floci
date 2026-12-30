package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterRole;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBInstanceRole;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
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
                .stream().filter(tag -> !tag.key().startsWith("aws:"))
                .map(tag -> tag.key() + "=" + tag.value()).sorted().toList();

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
                .stream().filter(tag -> !tag.key().startsWith("aws:"))
                .map(tag -> tag.key() + "=" + tag.value()).sorted().toList();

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

    /**
     * Dropping the source of a read replica promotes it, which is a right of its own, and the only one an update that
     * does nothing else needs.
     */
    @ParameterizedTest
    @CsvSource({"SourceDBInstanceIdentifier,AWS::RDS::DBInstance,DBInstanceClass,true",
            "SourceDBClusterIdentifier,AWS::RDS::DBCluster,DBClusterInstanceClass,true",
            "SourceDBInstanceIdentifier,AWS::RDS::DBInstance,DBInstanceClass,false",
            "SourceDBClusterIdentifier,AWS::RDS::DBCluster,DBClusterInstanceClass,false"})
    void aPromotionAsksForItsRight(String source, String sourceType, String classProperty, boolean modifies) {
        String template = "{\"Resources\":{\"Source\":{\"Type\":\"" + sourceType + "\",\"Properties\":{" + LOGIN
                + "\"Engine\":\"postgres\",\"AllocatedStorage\":\"100\",\"" + classProperty
                + "\":\"db.m5d.large\"}},\"Resource\":{\"Type\":\"AWS::RDS::DBInstance\",\"Properties\":{"
                + "\"DBInstanceClass\":\"db.m5d.large\"%s}}}}";
        deploy("CreateStack", root, template.formatted(",\"" + source + "\":{\"Ref\":\"Source\"}"),
                "CREATE_COMPLETE");
        String promoted = template.formatted(modifies ? ",\"BackupRetentionPeriod\":2" : "");
        String everyOther = modifies ? allow("rds:ModifyDBInstance", "rds:AddRoleToDBInstance")
                : allow("rds:AddRoleToDBInstance") + "," + statement("Deny", "rds:ModifyDBInstance", "*");
        try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri)) {
            Supplier<List<DBInstance>> replicas = () -> rds.describeDBInstances().dbInstances().stream()
                    .filter(instance -> instance.readReplicaSourceDBInstanceIdentifier() != null
                            || instance.readReplicaSourceDBClusterIdentifier() != null).toList();
            List<DBInstance> before = replicas.get();
            assertEquals(1, before.size());

            deploy("UpdateStack", caller(STACKS_ONLY, everyOther + ","
                    + statement("Deny", "rds:PromoteReadReplica", "*")), promoted, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: rds:PromoteReadReplica on resource: "
                            + before.getFirst().dbInstanceArn()));
            assertEquals(before, replicas.get());

            deploy("UpdateStack", caller(STACKS_ONLY, everyOther + "," + allow("rds:PromoteReadReplica")), promoted,
                    "UPDATE_COMPLETE");
            assertEquals(List.of(), replicas.get());
        }
    }

    /** A DB cluster that is to be a read replica takes the right on its source, asked for directly and by a stack. */
    @Test
    void aReplicaClusterAsksForItsSource() {
        String source = "arn:aws:rds:us-east-1:" + account + ":db:shop";
        String template = resource("AWS::RDS::DBCluster", "\"Engine\":\"aurora-postgresql\","
                + "\"EngineVersion\":\"16.3\",\"ReplicationSourceIdentifier\":\"" + source + "\"");
        Map<String, String> notOfTheSource = caller(STACKS_ONLY, allow("rds:CreateDBCluster"),
                statement("Deny", "rds:CreateDBCluster", source));
        try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri)) {
            rds.createDBInstance(request -> request.dbInstanceIdentifier("shop").engine("postgres")
                    .engineVersion("16.3").dbInstanceClass("db.m6g.large").allocatedStorage(20)
                    .masterUsername("shopadmin").masterUserPassword("password123"));

            createReplica(notOfTheSource, source).statusCode(403)
                    .body(containsString("rds:CreateDBCluster on resource: " + source));
            assertCreateRefused(notOfTheSource, template, "rds:CreateDBCluster", source);
            assertEquals(List.of(), rds.describeDBClusters().dbClusters());
            deleteStack(root);

            deploy("CreateStack", caller(STACKS_ONLY, allow("rds:CreateDBCluster")), template, "CREATE_COMPLETE");
            assertEquals(source, rds.describeDBClusters().dbClusters().getFirst().replicationSourceIdentifier());
            deleteStack(root);
            createReplica(caller(allow("rds:CreateDBCluster")), source).statusCode(200);
            rds.deleteDBCluster(request -> request.dbClusterIdentifier("direct").skipFinalSnapshot(true));
            rds.deleteDBInstance(request -> request.dbInstanceIdentifier("shop").skipFinalSnapshot(true));
        }
    }

    private ValidatableResponse createReplica(Map<String, String> caller, String source) {
        return EnforcementFixtures.query(port(),
                caller.get("Authorization").replace("/cloudformation/", "/rds/"), "CreateDBCluster",
                "DBClusterIdentifier", "direct", "Engine", "aurora-postgresql", "EngineVersion", "16.3",
                "ReplicationSourceIdentifier", source);
    }

    /** So does a blue/green deployment on the database it copies. */
    @Test
    void aBlueGreenDeploymentAsksForItsSource() {
        String source = "arn:aws:rds:us-east-1:" + account + ":db:blue";
        try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri)) {
            rds.createDBInstance(request -> request.dbInstanceIdentifier("blue").engine("postgres")
                    .engineVersion("16.3").dbInstanceClass("db.m6g.large").allocatedStorage(20)
                    .masterUsername("shopadmin").masterUserPassword("password123"));
            String user = caller(allow("rds:CreateBlueGreenDeployment"),
                    statement("Deny", "rds:CreateBlueGreenDeployment", source)).get("Authorization");

            EnforcementFixtures.query(port(), user.replace("/cloudformation/", "/rds/"), "CreateBlueGreenDeployment",
                            "BlueGreenDeploymentName", "copy", "Source", source)
                    .statusCode(403)
                    .body(containsString("rds:CreateBlueGreenDeployment on resource: " + source));

            assertEquals(List.of(), rds.describeBlueGreenDeployments(request -> { }).blueGreenDeployments());
            rds.deleteDBInstance(request -> request.dbInstanceIdentifier("blue").skipFinalSnapshot(true));
        }
    }

    /** A cluster's delete takes the right on the final snapshot it is to make too. */
    @Test
    void aClusterDeleteAsksForItsFinalSnapshot() {
        String snapshot = "arn:aws:rds:us-east-1:" + account + ":cluster-snapshot:last";
        try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri)) {
            rds.createDBCluster(request -> request.dbClusterIdentifier("ending").engine("aurora-postgresql")
                    .masterUsername("shopadmin").masterUserPassword("password123"));
            String user = caller(allow("rds:DeleteDBCluster"), statement("Deny", "rds:DeleteDBCluster", snapshot))
                    .get("Authorization").replace("/cloudformation/", "/rds/");

            EnforcementFixtures.query(port(), user, "DeleteDBCluster", "DBClusterIdentifier", "ending",
                            "FinalDBSnapshotIdentifier", "Last")
                    .statusCode(403)
                    .body(containsString("rds:DeleteDBCluster on resource: " + snapshot));

            EnforcementFixtures.query(port(), user, "DeleteDBCluster", "DBClusterIdentifier", "ending",
                    "SkipFinalSnapshot", "true").statusCode(200);
        }
    }

    @Test
    void aClusterKeepsWhatAnUpdateLeaves() {
        String role = "arn:aws:iam::" + account + ":role/";
        String template = resource("AWS::RDS::DBCluster", LOGIN + """
                "Engine":"aurora-postgresql","DeletionProtection":true,"BackupRetentionPeriod":7,
                "EnableHttpEndpoint":true,"AssociatedRoles":[{"RoleArn":"%sgiven","FeatureName":"s3Import"}],"""
                .formatted(role) + TAGS);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri);
        String id = rds.describeDBClusters().dbClusters().getFirst().dbClusterIdentifier();
        String arn = rds.describeDBClusters().dbClusters().getFirst().dbClusterArn();
        rds.disableHttpEndpoint(request -> request.resourceArn(arn));
        rds.removeRoleFromDBCluster(request -> request.dbClusterIdentifier(id).roleArn(role + "given")
                .featureName("s3Import"));
        Supplier<List<Object>> settings = () -> rds.describeDBClusters().dbClusters().stream()
                .<Object>flatMap(cluster -> Stream.of(cluster.deletionProtection(), cluster.backupRetentionPeriod(),
                        cluster.httpEndpointEnabled(), cluster.associatedRoles().size())).toList();

        String backedUp = template.replace("\"BackupRetentionPeriod\":7", "\"BackupRetentionPeriod\":9");
        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:ModifyDBCluster")), backedUp, "UPDATE_COMPLETE");
        assertEquals(List.of(true, 9, false, 0), settings.get());
        rds.modifyDBCluster(request -> request.dbClusterIdentifier(id).deletionProtection(false)
                .backupRetentionPeriod(3));

        String retagged = backedUp.replace("\"one\"", "\"two\"");
        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:AddTagsToResource", "rds:RemoveTagsFromResource")),
                failingAfter("Resource", retagged), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(false, 3, false, 0), settings.get());
        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:AddTagsToResource")), retagged, "UPDATE_COMPLETE");
        assertEquals(List.of(false, 3, false, 0), settings.get());

        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:AddRoleToDBCluster", "rds:RemoveRoleFromDBCluster")),
                retagged.replace("role/given", "role/other"), "UPDATE_COMPLETE");
        assertEquals(List.of(false, 3, false, 1), settings.get());
        rds.close();
    }

    @Test
    void anInstanceKeepsWhatAnUpdateLeaves() {
        String role = "arn:aws:iam::" + account + ":role/";
        String template = resource("AWS::RDS::DBInstance", LOGIN + """
                "Engine":"postgres","DBInstanceClass":"db.t4g.small","AllocatedStorage":20,
                "DeletionProtection":true,"PubliclyAccessible":false,"EnableIAMDatabaseAuthentication":true,
                "AssociatedRoles":[{"RoleArn":"%sgiven","FeatureName":"s3Import"}],""".formatted(role) + TAGS);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri);
        String id = rds.describeDBInstances().dbInstances().getFirst().dbInstanceIdentifier();
        rds.modifyDBInstance(request -> request.dbInstanceIdentifier(id).deletionProtection(false)
                .publiclyAccessible(true).enableIAMDatabaseAuthentication(false).applyImmediately(true));
        rds.removeRoleFromDBInstance(request -> request.dbInstanceIdentifier(id).roleArn(role + "given")
                .featureName("s3Import"));
        Supplier<List<Object>> settings = () -> rds.describeDBInstances().dbInstances().stream()
                .<Object>flatMap(instance -> Stream.of(instance.deletionProtection(), instance.publiclyAccessible(),
                        instance.iamDatabaseAuthenticationEnabled(), instance.associatedRoles().size())).toList();

        String retagged = template.replace("\"one\"", "\"two\"");
        deploy("UpdateStack", caller(STACKS_AND_ROLES, allow("rds:AddTagsToResource")), retagged, "UPDATE_COMPLETE");
        assertEquals(List.of(false, true, false, 0), settings.get());

        deploy("UpdateStack", caller(STACKS_AND_ROLES,
                allow("rds:AddRoleToDBInstance", "rds:RemoveRoleFromDBInstance")),
                retagged.replace("role/given", "role/other"), "UPDATE_COMPLETE");
        assertEquals(List.of(false, true, false, 1), settings.get());
        rds.close();
    }

    /** A policy that denies making an instance public denies it to a stack's update as to a direct request. */
    @Test
    void anUpdateThatMakesAnInstancePublicIsDeniedByItsConditionKey() {
        String template = resource("AWS::RDS::DBInstance", LOGIN + """
                "Engine":"postgres","DBInstanceClass":"db.t4g.small","AllocatedStorage":20,
                "PubliclyAccessible":false""");
        String open = template.replace("\"PubliclyAccessible\":false", "\"PubliclyAccessible\":true");
        String small = "\"AllocatedStorage\":20";
        String large = "\"AllocatedStorage\":30";
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        Map<String, String> notPublic = caller(STACKS_ONLY, allow("rds:ModifyDBInstance"), """
                {"Effect":"Deny","Action":"rds:ModifyDBInstance","Resource":"*",
                 "Condition":{"Bool":{"rds:PubliclyAccessible":"true"}}}""");
        try (RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri)) {
            Supplier<DBInstance> instance = () -> rds.describeDBInstances().dbInstances().getFirst();
            String refusal = "is not authorized to perform: rds:ModifyDBInstance on resource: "
                    + instance.get().dbInstanceArn();

            EnforcementFixtures.query(port(), notPublic.get("Authorization").replace("/cloudformation/", "/rds/"),
                            "ModifyDBInstance", "DBInstanceIdentifier", instance.get().dbInstanceIdentifier(),
                            "PubliclyAccessible", "true")
                    .statusCode(403).body(containsString(refusal));
            deploy("UpdateStack", notPublic, open, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(refusal));
            assertEquals(false, instance.get().publiclyAccessible());

            deploy("UpdateStack", notPublic, template.replace(small, large), "UPDATE_COMPLETE");
            assertEquals(30, instance.get().allocatedStorage());
            deploy("UpdateStack", root, open.replace(small, large), "UPDATE_COMPLETE");
            assertEquals(true, instance.get().publiclyAccessible());
        }
    }

    /**
     * One the next update leaves stays, and an update of the roles takes it off for a caller who may do that. The
     * rollback of that gives it back. Both need the right to pass the role, too.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Cluster | "Engine": "aurora-postgresql"
            Instance | "Engine": "postgres", "DBInstanceClass": "db.t4g.small", "AllocatedStorage": 20
            """)
    void theRoleOfASkippedRollbackGoesWithTheNextUpdateOfTheRoles(String kind, String properties) {
        String type = "AWS::RDS::DB" + kind;
        String before = LOGIN + properties;
        String role = ", \"AssociatedRoles\": [{\"RoleArn\": \"arn:aws:iam::" + account
                + ":role/%s\", \"FeatureName\": \"s3Import\"}]";
        String remove = "rds:RemoveRoleFromDB" + kind;
        String all = allow("*");
        String mayNotRemove = statement("Deny", remove, "*");
        RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri);
        Supplier<List<String>> roles = () -> "Cluster".equals(kind)
                ? rds.describeDBClusters().dbClusters().getFirst().associatedRoles().stream()
                        .map(DBClusterRole::roleArn).toList()
                : rds.describeDBInstances().dbInstances().getFirst().associatedRoles().stream()
                        .map(DBInstanceRole::roleArn).toList();
        List<String> left = List.of("arn:aws:iam::" + account + ":role/left");
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        assertUndoRefused(caller(all, statement("Deny", "sns:CreateTopic", "*"), mayNotRemove),
                resource(type, before + role.formatted("left")), remove);
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));

        String next = before + ", \"DeletionProtection\": false, \"BackupRetentionPeriod\": 9";
        deploy("UpdateStack", caller(all, mayNotRemove), resource(type, next), "UPDATE_COMPLETE");
        assertEquals(left, roles.get());

        String other = resource(type, next + role.formatted("other"));
        deploy("UpdateStack", caller(all, mayNotRemove), other, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(left, roles.get());

        String mayNotPass = statement("Deny", "iam:PassRole", left.getFirst());
        deploy("UpdateStack", caller(all, mayNotPass), other, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: iam:PassRole on resource: " + left.getFirst()));
        assertEquals(left, roles.get());

        String give = "rds:AddRoleToDB" + kind;
        assertUndoRefused(caller(all, statement("Deny", "sns:CreateTopic", "*"), statement("Deny", give, "*")),
                resource(type, next + ", \"AssociatedRoles\": []"), give);
        assertEquals(List.of(), roles.get());
        continueRollback(caller(all, mayNotPass), "UPDATE_ROLLBACK_FAILED");
        assertEquals(List.of(), roles.get());
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(left, roles.get());

        deploy("UpdateStack", root, other, "UPDATE_COMPLETE");
        assertEquals(List.of("arn:aws:iam::" + account + ":role/other"), roles.get());
        rds.close();
    }

    /** The rollback takes it off, which needs the right to pass it beside the right to take one off. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::RDS::DBCluster | "Engine": "aurora-postgresql",
            AWS::RDS::DBInstance | "Engine": "postgres", "DBInstanceClass": "db.t4g.small", "AllocatedStorage": 20,
            AWS::Neptune::DBCluster | ''
            """)
    void aRoleOfAFailedUpdateIsTakenOffOnlyByWhoMayPassIt(String type, String engine) {
        boolean neptune = type.contains("Neptune");
        String properties = engine + (neptune ? "" : LOGIN) + "\"BackupRetentionPeriod\": 7";
        String feature = neptune ? "" : ", \"FeatureName\": \"s3Import\"";
        String role = "arn:aws:iam::" + account + ":role/added";
        String take = "rds:RemoveRoleFrom" + type.substring(type.lastIndexOf(':') + 1);
        String all = allow("*");
        deploy("CreateStack", root, resource(type, properties), "CREATE_COMPLETE");

        assertUndoRefused(caller(all, statement("Deny", "sns:CreateTopic", "*"), statement("Deny", take, "*")),
                resource(type, properties + ", \"AssociatedRoles\": [{\"RoleArn\": \"" + role + "\"" + feature + "}]"),
                take);
        continueRollback(caller(all, statement("Deny", "iam:PassRole", role)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: iam:PassRole on resource: " + role));
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
    }

    @Test
    void aGlobalClusterKeepsWhatAnUpdateLeaves() {
        String template = resource("AWS::RDS::GlobalCluster", """
                "Engine":"aurora-postgresql","EngineVersion":"16.3","DeletionProtection":true,""" + TAGS);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        RdsClient rds = AwsTestClients.create(RdsClient.builder(), account, Region.US_EAST_1, baseUri);
        String id = rds.describeGlobalClusters().globalClusters().getFirst().globalClusterIdentifier();
        rds.modifyGlobalCluster(request -> request.globalClusterIdentifier(id).deletionProtection(false));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("rds:AddTagsToResource")),
                template.replace("\"one\"", "\"two\""), "UPDATE_COMPLETE");

        assertEquals(false, rds.describeGlobalClusters().globalClusters().getFirst().deletionProtection());
        rds.close();
    }
}
