package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.DualStackSubnets;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.docdb.model.DBCluster;
import software.amazon.awssdk.services.docdb.model.DBClusterSnapshot;
import software.amazon.awssdk.services.docdb.model.DBInstance;
import software.amazon.awssdk.services.docdb.model.DBSubnetGroup;
import software.amazon.awssdk.services.docdb.model.DocDbException;
import software.amazon.awssdk.services.docdb.model.Parameter;
import software.amazon.awssdk.services.docdb.model.Subnet;
import software.amazon.awssdk.services.docdb.model.Tag;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::DocDB::*} types through the AWS SDK. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationDocDbIntegrationTest {

    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";
    private static final String CREDENTIALS = "\"MasterUsername\": \"writer\", \"MasterUserPassword\": \"password1\"";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-docdb");

    @Test
    void resourcesAreMadeChangedAndRemovedWithTheStack() {
        String oldSettings = """
                "BackupRetentionPeriod": 3, "PreferredBackupWindow": "01:00-01:30", "DeletionProtection": true,
                "CopyTagsToSnapshot": true,""";
        String newSettings = "\"BackupRetentionPeriod\": 5, \"DeletionProtection\": false, "
                + "\"CopyTagsToSnapshot\": false,";
        Stack created = stack.create(template("old", oldSettings, ""));
        DBCluster cluster = cluster();
        assertEquals(stack.name(), output(created, "Cluster"));
        assertEquals(cluster.dbClusterResourceId(), output(created, "ResourceId"));
        assertEquals(cluster.endpoint(), output(created, "Endpoint"));
        assertEquals(String.valueOf(cluster.port()), output(created, "Port"));
        assertEquals("writer", cluster.masterUsername());
        assertTrue(cluster.storageEncrypted());
        assertEquals(output(created, "Subnets"), cluster.dbSubnetGroup());
        assertEquals(output(created, "Parameters"), cluster.dbClusterParameterGroup());
        assertThat(output(created, "Instance"), startsWith(stack.name().toLowerCase()));
        assertState("old", true, 3);
        docDb().addTagsToResource(request -> request.resourceName(cluster.dbClusterArn())
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template("new", newSettings, CfnStackWaits.failingResourceAfter("Instance")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertState("old", true, 3);
        assertEquals("ops", tags(cluster.dbClusterArn()).get("owner"));

        Stack updated = stack.update(template("new", newSettings, ""), "UPDATE_COMPLETE");
        assertState("new", false, 5);
        assertEquals("ops", tags(cluster.dbClusterArn()).get("owner"));
        assertEquals("01:00-01:30", cluster().preferredBackupWindow());
        assertEquals(output(created, "Instance"), output(updated, "Instance"));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(DocDbException.class, this::cluster);
        assertThrows(DocDbException.class, () -> instance(output(created, "Instance")));
        assertThrows(DocDbException.class, () -> subnets(output(created, "Subnets")));
        assertThrows(DocDbException.class, () -> parameters(output(created, "Parameters")));
    }

    /** Each is changed in place, and a rollback puts back what the resource had, also where that was nothing. */
    @Test
    void theNetworkStorageCapacityAndInstanceSettingsFollowTheTemplate() {
        stack.create(dualStack("", "", ""));
        assertSettings("IPV4", null, null, "rds-ca-rsa2048-g1", false);
        String clusterSettings = """
                , "NetworkType": "DUAL", "StorageType": "iopt1",
                "ServerlessV2ScalingConfiguration": {"MinCapacity": 0.5, "MaxCapacity": %s}""";
        String instanceSettings = """
                , "CACertificateIdentifier": "rds-ca-rsa4096-g1", "EnablePerformanceInsights": true""";

        stack.update(dualStack(clusterSettings.formatted("16"), instanceSettings,
                CfnStackWaits.failingResourceAfter("Instance")), "UPDATE_ROLLBACK_COMPLETE");
        assertSettings("IPV4", null, null, "rds-ca-rsa2048-g1", false);

        String version = """
                "Outputs": {"Version": {"Value": {"Fn::GetAtt": ["Cluster", "ServerlessV2PlatformVersion"]}},""";
        Stack updated = stack.update(dualStack(clusterSettings.formatted("16"), instanceSettings, "")
                .replace("\"Outputs\": {", version), "UPDATE_COMPLETE");
        assertEquals("4", output(updated, "Version"));
        assertSettings("DUAL", "iopt1", 16.0, "rds-ca-rsa4096-g1", true);

        stack.update(dualStack(clusterSettings.formatted("32"), "", CfnStackWaits.failingResourceAfter("Instance")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertSettings("DUAL", "iopt1", 16.0, "rds-ca-rsa4096-g1", true);

        stack.update(dualStack("", "", ""), "UPDATE_COMPLETE");
        assertSettings("DUAL", "iopt1", 16.0, "rds-ca-rsa4096-g1", true);
    }

    @Test
    void aCapacityRangeOrCertificateThatThereIsNotFailsTheUpdate() {
        stack.create(dualStack("", "", ""));

        stack.update(dualStack(", \"ServerlessV2ScalingConfiguration\": {\"MinCapacity\": 8, \"MaxCapacity\": 4}", "",
                ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()),
                containsString("minimum capacity must be less than or equal to maximum capacity"));
        stack.update(dualStack("", ", \"CACertificateIdentifier\": \"rds-ca-1999\"", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("rds-ca-1999 not found"));
        assertSettings("IPV4", null, null, "rds-ca-rsa2048-g1", false);
    }

    /** Another master user replaces the cluster, which takes its instance with it. */
    @Test
    void aSettingThatIsFixedAtCreationReplacesTheCluster() {
        String template = """
                {"Resources": {
                  "Cluster": {"Type": "AWS::DocDB::DBCluster", "Properties":
                    {"MasterUsername": "%s", "MasterUserPassword": "password1"}},
                  "Instance": {"Type": "AWS::DocDB::DBInstance", "Properties":
                    {"DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "db.r5.large"}}},
                 "Outputs": {"Cluster": {"Value": {"Ref": "Cluster"}}, "Instance": {"Value": {"Ref": "Instance"}}}}
                """;
        Stack created = stack.create(template.formatted("first"));
        Stack updated = stack.update(template.formatted("second"), "UPDATE_COMPLETE");
        assertNotEquals(output(created, "Cluster"), output(updated, "Cluster"));
        assertEquals("second", cluster(output(updated, "Cluster")).masterUsername());
        assertEquals(output(updated, "Cluster"), instance(output(updated, "Instance")).dbClusterIdentifier());
        assertThrows(DocDbException.class, () -> cluster(output(created, "Cluster")));
        assertThrows(DocDbException.class, () -> instance(output(created, "Instance")));
    }

    /** The user name comes from a secret, and the subnet group is what decides here. */
    @ParameterizedTest
    @MethodSource("subnetGroups")
    void aFixedSettingBesideASecretReplacesTheClusterOnlyForAnotherValue(String before, String after, boolean kept) {
        Stack created = stack.create(besideASecret(before, ""));

        stack.update(besideASecret(after, CfnStackWaits.failingResourceAfter("Cluster")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(output(created, "ResourceId"), cluster(output(created, "Cluster")).dbClusterResourceId());

        Stack updated = stack.update(besideASecret(after, ""), "UPDATE_COMPLETE");
        assertEquals(kept, output(created, "ResourceId").equals(output(updated, "ResourceId")));
        assertEquals(output(updated, kept ? "First" : "Second"),
                cluster(output(updated, "Cluster")).dbSubnetGroup());
    }

    /** The template parameter gives the text of a reference, and what that one reads moves. */
    @Test
    void aFixedSettingWhoseParameterHoldsAReferenceReplacesTheClusterWhereItsValueMoved() {
        String template = besideASecret("{\"Ref\": \"Group\"}", "").replaceFirst("\\{",
                "{\"Parameters\": {\"Group\": {\"Type\": \"String\", \"Default\": \"{{resolve:ssm:"
                        + stack.name() + "}}\"}},");
        SsmClient ssm = stack.client(SsmClient.builder());
        ssm.putParameter(request -> request.name(stack.name()).type("String").value(stack.name() + "-first"));
        try {
            Stack created = stack.create(template);
            ssm.putParameter(request -> request.name(stack.name()).value(stack.name() + "-second").overwrite(true));

            Stack updated = stack.update(template, "UPDATE_COMPLETE");
            assertNotEquals(output(created, "ResourceId"), output(updated, "ResourceId"));
            assertEquals(output(updated, "Second"), cluster(output(updated, "Cluster")).dbSubnetGroup());
        } finally {
            ssm.deleteParameter(request -> request.name(stack.name()));
        }
    }

    static Stream<Arguments> subnetGroups() {
        String literal = "\"%s-first\"";
        String ref = "{\"Ref\": \"First\"}";
        String attribute = "{\"Fn::GetAtt\": [\"Name\", \"Value\"]}";
        return Stream.of(Arguments.of(literal, ref, true), Arguments.of(literal, attribute, true),
                Arguments.of(ref, literal, true), Arguments.of(literal, "{\"Ref\": \"Second\"}", false));
    }

    @Test
    void aClusterIsRestoredFromASnapshotOrAnotherCluster() {
        String source = stack.name() + "-source";
        docDb().createDBCluster(request -> request.dbClusterIdentifier(source).engine("docdb").masterUsername("writer")
                .masterUserPassword("password1"));
        docDb().createDBClusterSnapshot(request -> request.dbClusterIdentifier(source)
                .dbClusterSnapshotIdentifier(source));
        try {
            stack.create(alone("\"SnapshotIdentifier\": \"" + source + "\""));
            assertEquals("writer", cluster().masterUsername());
            stack.update(KEPT, "UPDATE_COMPLETE");

            String copy = "\"SourceDBClusterIdentifier\": \"" + source + "\"";
            stack.update(alone(copy), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("UseLatestRestorableTime"));
            stack.update(alone(copy + ", \"UseLatestRestorableTime\": true"), "UPDATE_COMPLETE");
            assertEquals("writer", cluster().masterUsername());
        } finally {
            docDb().deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(source));
            docDb().deleteDBCluster(request -> request.dbClusterIdentifier(source).skipFinalSnapshot(true));
        }
    }

    @Test
    void aStackDeleteUnderSnapshotLeavesASnapshotOfTheClusterItDeletes() {
        stack.create(alone(CREDENTIALS)
                .replace("\"Properties\"", "\"DeletionPolicy\": \"Snapshot\", \"Properties\""));

        CfnStackWaits.deleteStack(stack.name());

        assertThrows(DocDbException.class, this::cluster);
        List<DBClusterSnapshot> snapshots = docDb().describeDBClusterSnapshots(request -> request.dbClusterIdentifier(stack.name()))
                .dbClusterSnapshots();
        assertEquals(1, snapshots.size());
        docDb().deleteDBClusterSnapshot(request -> request
                .dbClusterSnapshotIdentifier(snapshots.getFirst().dbClusterSnapshotIdentifier()));
    }

    @Test
    void aClusterNeedsAPasswordAndANameThatIsFree() {
        stack.create(KEPT);
        stack.update(alone("\"MasterUsername\": \"writer\""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("MasterUserPassword"));
        docDb().createDBCluster(request -> request.dbClusterIdentifier(stack.name()).engine("docdb")
                .masterUsername("other").masterUserPassword("password1"));
        try {
            stack.update(alone(CREDENTIALS), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("other", cluster().masterUsername());
        } finally {
            docDb().deleteDBCluster(request -> request.dbClusterIdentifier(stack.name()).skipFinalSnapshot(true));
        }
    }

    private void assertState(String stage, boolean isProtected, int retention) {
        boolean old = "old".equals(stage);
        DBCluster cluster = cluster();
        assertEquals(isProtected, cluster.deletionProtection());
        assertEquals(retention, cluster.backupRetentionPeriod());
        assertEquals(old, cluster.copyTagsToSnapshot());
        assertEquals(stage, tags(cluster.dbClusterArn()).get("stage"));
        DBInstance instance = instance(cluster.dbClusterMembers().getFirst().dbInstanceIdentifier());
        assertEquals(old ? "db.r5.large" : "db.r6g.large", instance.dbInstanceClass());
        assertEquals(old, instance.autoMinorVersionUpgrade());
        assertEquals(stage, tags(instance.dbInstanceArn()).get("stage"));
        DBSubnetGroup subnets = subnets(cluster.dbSubnetGroup());
        assertEquals(stage, subnets.dbSubnetGroupDescription());
        assertEquals(old ? 2 : 3, subnets.subnets().stream().map(Subnet::subnetIdentifier).distinct().count());
        assertEquals(stage, tags(subnets.dbSubnetGroupArn()).get("stage"));
        assertEquals(old ? Map.of("tls", "enabled", "audit_logs", "enabled")
                : Map.of("tls", "disabled", "ttl_monitor", "disabled"), parameters(cluster.dbClusterParameterGroup()));
    }

    private void assertSettings(String networkType, String storageType, Double maxCapacity, String certificate,
                                boolean insights) {
        DBCluster cluster = cluster();
        assertEquals(networkType, cluster.networkType());
        assertEquals(storageType, cluster.storageType());
        if (maxCapacity == null) {
            assertNull(cluster.serverlessV2ScalingConfiguration());
            assertNull(cluster.serverlessV2PlatformVersion());
        } else {
            assertEquals(0.5, cluster.serverlessV2ScalingConfiguration().minCapacity());
            assertEquals(maxCapacity, cluster.serverlessV2ScalingConfiguration().maxCapacity());
            assertEquals("4", cluster.serverlessV2PlatformVersion());
        }
        DBInstance instance = instance(cluster.dbClusterMembers().getFirst().dbInstanceIdentifier());
        assertEquals(certificate, instance.caCertificateIdentifier());
        assertEquals(certificate, instance.certificateDetails().caIdentifier());
        assertEquals(insights, instance.performanceInsightsEnabled());
        assertEquals(insights, instance.performanceInsightsKMSKeyId() != null);
    }

    /** A cluster and its instance in two subnets with IPv6. */
    private String dualStack(String clusterSettings, String instanceSettings, String more) {
        return """
                {"Resources": {%s,
                  "Subnets": {"Type": "AWS::DocDB::DBSubnetGroup", "Properties": {"DBSubnetGroupDescription": "dual",
                    "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Cluster": {"Type": "AWS::DocDB::DBCluster", "Properties": {"DBClusterIdentifier": "%s", %s,
                    "DBSubnetGroupName": {"Ref": "Subnets"}%s}},
                  "Instance": {"Type": "AWS::DocDB::DBInstance", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "db.r5.large"%s}}%s},
                 "Outputs": {"Instance": {"Value": {"Ref": "Instance"}}}}
                """.formatted(DualStackSubnets.resources(), stack.name(), CREDENTIALS, clusterSettings,
                instanceSettings, more);
    }

    private String template(String stage, String settings, String more) {
        boolean old = "old".equals(stage);
        return """
                {"Resources": {
                  "Subnets": {"Type": "AWS::DocDB::DBSubnetGroup", "Properties": {"DBSubnetGroupDescription": "%2$s",
                    "SubnetIds": %3$s, "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                  "Parameters": {"Type": "AWS::DocDB::DBClusterParameterGroup", "Properties": {"Family": "docdb5.0",
                    "Description": "settings", "Parameters": %4$s}},
                  "Secret": {"Type": "AWS::SecretsManager::Secret", "Properties": {"GenerateSecretString":
                    {"SecretStringTemplate": "{\\"username\\": \\"writer\\"}", "GenerateStringKey": "password",
                     "ExcludePunctuation": true}}},
                  "Cluster": {"Type": "AWS::DocDB::DBCluster", "Properties": {"DBClusterIdentifier": "%1$s", %5$s
                    "MasterUsername": {"Fn::Sub": "{{resolve:secretsmanager:${Secret}:SecretString:username}}"},
                    "MasterUserPassword": {"Fn::Sub": "{{resolve:secretsmanager:${Secret}:SecretString:password}}"},
                    "EngineVersion": "5.0.0", "StorageEncrypted": true, "DBSubnetGroupName": {"Ref": "Subnets"},
                    "DBClusterParameterGroupName": {"Ref": "Parameters"},
                    "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                  "Instance": {"Type": "AWS::DocDB::DBInstance", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "%6$s",
                    "AutoMinorVersionUpgrade": %7$s, "Tags": [{"Key": "stage", "Value": "%2$s"}]}}%8$s},
                 "Outputs": {
                  "Cluster": {"Value": {"Ref": "Cluster"}}, "Instance": {"Value": {"Ref": "Instance"}},
                  "Subnets": {"Value": {"Ref": "Subnets"}}, "Parameters": {"Value": {"Ref": "Parameters"}},
                  "ResourceId": {"Value": {"Fn::GetAtt": ["Cluster", "ClusterResourceId"]}},
                  "Endpoint": {"Value": {"Fn::GetAtt": ["Cluster", "Endpoint"]}},
                  "Port": {"Value": {"Fn::GetAtt": ["Cluster", "Port"]}}}}
                """.formatted(stack.name(), stage, defaultSubnets(old ? 2 : 3),
                old ? "{\"tls\": \"enabled\", \"audit_logs\": \"enabled\"}"
                        : "{\"tls\": \"disabled\", \"ttl_monitor\": \"disabled\"}",
                settings, old ? "db.r5.large" : "db.r6g.large", old, more);
    }

    private String besideASecret(String subnetGroup, String more) {
        return """
                {"Resources": {
                  "Secret": {"Type": "AWS::SecretsManager::Secret", "Properties": {"GenerateSecretString":
                    {"SecretStringTemplate": "{\\"username\\": \\"writer\\"}", "GenerateStringKey": "password",
                     "ExcludePunctuation": true}}},
                  "First": {"Type": "AWS::DocDB::DBSubnetGroup", "Properties": {"DBSubnetGroupName": "%1$s-first",
                    "DBSubnetGroupDescription": "first", "SubnetIds": %2$s}},
                  "Second": {"Type": "AWS::DocDB::DBSubnetGroup", "Properties": {"DBSubnetGroupName": "%1$s-second",
                    "DBSubnetGroupDescription": "second", "SubnetIds": %2$s}},
                  "Name": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%1$s-first"}},
                  "Cluster": {"Type": "AWS::DocDB::DBCluster", "DependsOn": ["First", "Second"], "Properties": {
                    "MasterUsername": {"Fn::Sub": "{{resolve:secretsmanager:${Secret}:SecretString:username}}"},
                    "MasterUserPassword": {"Fn::Sub": "{{resolve:secretsmanager:${Secret}:SecretString:password}}"},
                    "DBSubnetGroupName": %3$s}}%4$s},
                 "Outputs": {"Cluster": {"Value": {"Ref": "Cluster"}},
                  "ResourceId": {"Value": {"Fn::GetAtt": ["Cluster", "ClusterResourceId"]}},
                  "First": {"Value": {"Ref": "First"}}, "Second": {"Value": {"Ref": "Second"}}}}
                """.formatted(stack.name(), defaultSubnets(2), subnetGroup.formatted(stack.name()), more);
    }

    private List<String> defaultSubnets(int count) {
        return stack.client(Ec2Client.builder()).describeSubnets(request -> request
                .filters(filter -> filter.name("default-for-az").values("true"))).subnets().stream()
                .map(subnet -> "\"" + subnet.subnetId() + "\"").limit(count).toList();
    }

    private String alone(String properties) {
        return """
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"},
                  "Cluster": {"Type": "AWS::DocDB::DBCluster", "Properties": {"DBClusterIdentifier": "%s", %s}}}}
                """.formatted(stack.name(), properties);
    }

    private DBCluster cluster() {
        return cluster(stack.name());
    }

    private DBCluster cluster(String id) {
        return docDb().describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    private DBInstance instance(String id) {
        return docDb().describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    private DBSubnetGroup subnets(String name) {
        return docDb().describeDBSubnetGroups(request -> request.dbSubnetGroupName(name)).dbSubnetGroups().getFirst();
    }

    private Map<String, String> parameters(String group) {
        return docDb().describeDBClusterParameters(request -> request.dbClusterParameterGroupName(group).source("user"))
                .parameters().stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    private Map<String, String> tags(String arn) {
        return docDb().listTagsForResource(request -> request.resourceName(arn)).tagList().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private DocDbClient docDb() {
        return stack.client(DocDbClient.builder());
    }
}
