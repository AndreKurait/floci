package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.DualStackSubnets;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.neptune.model.DBCluster;
import software.amazon.awssdk.services.neptune.model.DBClusterRole;
import software.amazon.awssdk.services.neptune.model.DBClusterSnapshot;
import software.amazon.awssdk.services.neptune.model.DBInstance;
import software.amazon.awssdk.services.neptune.model.NeptuneException;
import software.amazon.awssdk.services.neptune.model.Parameter;
import software.amazon.awssdk.services.neptune.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The {@code AWS::Neptune::*} types through the AWS SDK. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationNeptuneIntegrationTest {

    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";
    private static final String ROLE = "arn:aws:iam::000000000000:role/";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-neptune");

    @Test
    void resourcesAreMadeChangedAndRemovedWithTheStack() {
        String oldSettings = """
                "AssociatedRoles": [{"RoleArn": "%1$sold"}, {"RoleArn": "%1$sboth"}], "IamAuthEnabled": true,
                "EnableCloudwatchLogsExports": ["audit"], "PreferredBackupWindow": "01:00-01:30",""".formatted(ROLE);
        String newSettings = """
                "AssociatedRoles": [{"RoleArn": "%1$sboth"}, {"RoleArn": "%1$snew"}], "IamAuthEnabled": false,
                "ServerlessScalingConfiguration": {"MinCapacity": 1, "MaxCapacity": 2.5},""".formatted(ROLE);
        Stack created = stack.create(template("old", oldSettings, ""));
        DBCluster cluster = cluster();
        assertEquals(stack.name(), output(created, "Cluster"));
        assertEquals(cluster.dbClusterResourceId(), output(created, "ResourceId"));
        assertEquals(cluster.endpoint(), output(created, "Endpoint"));
        assertEquals(String.valueOf(cluster.port()), output(created, "Port"));
        assertThat(output(created, "Instance"), startsWith(stack.name().toLowerCase()));
        assertOld();

        stack.update(template("new", newSettings, CfnStackWaits.failingResourceAfter("Instance")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertOld();

        Stack updated = stack.update(template("new", newSettings, ""), "UPDATE_COMPLETE");
        DBCluster changed = cluster();
        assertEquals(List.of(ROLE + "both", ROLE + "new"), roles(changed));
        assertEquals(List.of(), changed.enabledCloudwatchLogsExports());
        assertEquals(false, changed.iamDatabaseAuthenticationEnabled());
        assertEquals(2.5, changed.serverlessV2ScalingConfiguration().maxCapacity());
        assertEquals("01:00-01:30", changed.preferredBackupWindow());
        assertEquals("new", tags(changed.dbClusterArn()).get("stage"));
        DBInstance instance = instance(output(updated, "Instance"));
        assertEquals("db.r6g.large", instance.dbInstanceClass());
        assertEquals(output(updated, "InstanceParameters"),
                instance.dbParameterGroups().getFirst().dbParameterGroupName());
        assertEquals(Map.of("neptune_query_timeout", "200"), parameters(output(updated, "InstanceParameters")));
        assertEquals(output(created, "Instance"), output(updated, "Instance"));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(NeptuneException.class, this::cluster);
        assertThrows(NeptuneException.class, () -> instance(output(created, "Instance")));
        assertThrows(NeptuneException.class, () -> parameters(output(created, "InstanceParameters")));
    }

    @Test
    void aClusterIsRestoredFromASnapshotButNotToAPointInTime() {
        String source = stack.name() + "-source";
        neptune().createDBCluster(request -> request.dbClusterIdentifier(source).engine("neptune")
                .backupRetentionPeriod(7));
        neptune().createDBClusterSnapshot(request -> request.dbClusterIdentifier(source)
                .dbClusterSnapshotIdentifier(source));
        try {
            stack.create(alone("\"SnapshotIdentifier\": \"" + source + "\""));
            assertEquals(7, cluster().backupRetentionPeriod());
            stack.update(KEPT, "UPDATE_COMPLETE");
            stack.update(alone("\"SourceDBClusterIdentifier\": \"" + source + "\""), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("point in time"));
            assertThrows(NeptuneException.class, this::cluster);
        } finally {
            neptune().deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(source));
            neptune().deleteDBCluster(request -> request.dbClusterIdentifier(source).skipFinalSnapshot(true));
        }
    }

    @Test
    void aStackDeleteUnderSnapshotLeavesASnapshotOfTheClusterItDeletes() {
        stack.create(alone("\"BackupRetentionPeriod\": 7")
                .replace("\"Properties\"", "\"DeletionPolicy\": \"Snapshot\", \"Properties\""));

        CfnStackWaits.deleteStack(stack.name());

        assertThrows(NeptuneException.class, this::cluster);
        List<DBClusterSnapshot> snapshots = neptune().describeDBClusterSnapshots(request -> request.dbClusterIdentifier(stack.name()))
                .dbClusterSnapshots();
        assertEquals(1, snapshots.size());
        neptune().deleteDBClusterSnapshot(request -> request
                .dbClusterSnapshotIdentifier(snapshots.getFirst().dbClusterSnapshotIdentifier()));
    }

    /** A cluster of another major version gives its instances the group named for it, until a rollback. */
    @Test
    void aMajorUpgradeGivesTheInstancesTheirParameterGroup() {
        stack.create(upgrade("1.2.1.0", ""));
        assertUpgrade("1.2.1.0", "IPV4", "default.neptune1.2");

        stack.update(upgrade("1.2.1.1", ""), "UPDATE_COMPLETE");
        assertUpgrade("1.2.1.1", "IPV4", "default.neptune1.2");

        stack.update(upgrade("1.3.2.1", CfnStackWaits.failingResourceAfter("Instance")), "UPDATE_ROLLBACK_COMPLETE");
        assertUpgrade("1.2.1.1", "IPV4", "default.neptune1.2");

        Stack updated = stack.update(upgrade("1.3.2.1", ""), "UPDATE_COMPLETE");
        assertUpgrade("1.3.2.1", "IPV4", output(updated, "Group"));
    }

    @Test
    void theNetworkTypeFollowsTheTemplate() {
        String dual = ", \"NetworkType\": \"DUAL\"";
        stack.create(dualStack("", ""));
        assertUpgrade("1.3.2.1", "IPV4", "default.neptune1.3");

        stack.update(dualStack(dual, CfnStackWaits.failingResourceAfter("Instance")), "UPDATE_ROLLBACK_COMPLETE");
        assertUpgrade("1.3.2.1", "IPV4", "default.neptune1.3");

        stack.update(dualStack(dual, ""), "UPDATE_COMPLETE");
        assertUpgrade("1.3.2.1", "DUAL", "default.neptune1.3");
    }

    /** A parameter gives its text for the boolean that the cluster was made with. */
    @Test
    void aClusterStaysWhereAParameterSaysThatItIsEncrypted() {
        String template = """
                {"Parameters": {"Encrypted": {"Type": "String", "Default": "true"}},
                 "Resources": {"Cluster": {"Type": "AWS::Neptune::DBCluster",
                  "Properties": {"StorageEncrypted": %s, "BackupRetentionPeriod": %s}}},
                 "Outputs": {"ResourceId": {"Value": {"Fn::GetAtt": ["Cluster", "ClusterResourceId"]}}}}""";
        Stack created = stack.create(template.formatted("true", "1"));

        Stack updated = stack.update(template.formatted("{\"Ref\": \"Encrypted\"}", "2"), "UPDATE_COMPLETE");

        assertEquals(output(created, "ResourceId"), output(updated, "ResourceId"));
    }

    private void assertUpgrade(String engineVersion, String networkType, String instanceGroup) {
        DBCluster cluster = cluster();
        assertEquals(engineVersion, cluster.engineVersion());
        assertEquals(networkType, cluster.networkType());
        DBInstance instance = instance(cluster.dbClusterMembers().getFirst().dbInstanceIdentifier());
        assertEquals(networkType, instance.networkType());
        assertEquals(instanceGroup, instance.dbParameterGroups().getFirst().dbParameterGroupName());
    }

    private String upgrade(String engineVersion, String more) {
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::Neptune::DBParameterGroup", "Properties": {
                    "Family": "neptune1.3", "Description": "after the upgrade",
                    "Parameters": {"neptune_query_timeout": 100}}},
                  "Cluster": {"Type": "AWS::Neptune::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                    "EngineVersion": "%s", "DBInstanceParameterGroupName": {"Ref": "Group"}}},
                  "Instance": {"Type": "AWS::Neptune::DBInstance", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "db.r5.large"}}%s},
                 "Outputs": {"Group": {"Value": {"Ref": "Group"}}}}
                """.formatted(stack.name(), engineVersion, more);
    }

    private String dualStack(String settings, String more) {
        return """
                {"Resources": {%s,
                  "Subnets": {"Type": "AWS::Neptune::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "dual", "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Cluster": {"Type": "AWS::Neptune::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                    "DBSubnetGroupName": {"Ref": "Subnets"}%s}},
                  "Instance": {"Type": "AWS::Neptune::DBInstance", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "db.r5.large"}}%s}}
                """.formatted(DualStackSubnets.resources(), stack.name(), settings, more);
    }

    private void assertOld() {
        DBCluster cluster = cluster();
        assertEquals(List.of(ROLE + "old", ROLE + "both"), roles(cluster));
        assertEquals(List.of("audit"), cluster.enabledCloudwatchLogsExports());
        assertEquals(true, cluster.iamDatabaseAuthenticationEnabled());
        assertNull(cluster.serverlessV2ScalingConfiguration());
        assertEquals("old", tags(cluster.dbClusterArn()).get("stage"));
        DBInstance instance = instance(cluster.dbClusterMembers().getFirst().dbInstanceIdentifier());
        assertEquals("db.r5.large", instance.dbInstanceClass());
        String group = instance.dbParameterGroups().getFirst().dbParameterGroupName();
        assertEquals(Map.of("neptune_query_timeout", "100", "neptune_result_cache", "1"), parameters(group));
    }

    private String template(String stage, String settings, String more) {
        boolean old = "old".equals(stage);
        List<String> subnets = stack.client(Ec2Client.builder()).describeSubnets(request -> request
                .filters(filter -> filter.name("default-for-az").values("true"))).subnets().stream()
                .map(subnet -> "\"" + subnet.subnetId() + "\"").limit(2).toList();
        return """
                {"Resources": {
                  "Subnets": {"Type": "AWS::Neptune::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "%2$s", "SubnetIds": %3$s}},
                  "Parameters": {"Type": "AWS::Neptune::DBClusterParameterGroup", "Properties": {
                    "Family": "neptune1.3", "Description": "settings", "Parameters": {"neptune_streams": "1"}}},
                  "InstanceParameters": {"Type": "AWS::Neptune::DBParameterGroup", "Properties": {
                    "Family": "neptune1.3", "Description": "settings", "Parameters": %4$s}},
                  "Cluster": {"Type": "AWS::Neptune::DBCluster", "Properties": {"DBClusterIdentifier": "%1$s", %5$s
                    "DBSubnetGroupName": {"Ref": "Subnets"}, "DBClusterParameterGroupName": {"Ref": "Parameters"},
                    "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                  "Instance": {"Type": "AWS::Neptune::DBInstance", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBInstanceClass": "%6$s",
                    "DBParameterGroupName": {"Ref": "InstanceParameters"}}}%7$s},
                 "Outputs": {
                  "Cluster": {"Value": {"Ref": "Cluster"}}, "Instance": {"Value": {"Ref": "Instance"}},
                  "InstanceParameters": {"Value": {"Ref": "InstanceParameters"}},
                  "ResourceId": {"Value": {"Fn::GetAtt": ["Cluster", "ClusterResourceId"]}},
                  "Endpoint": {"Value": {"Fn::GetAtt": ["Cluster", "Endpoint"]}},
                  "Port": {"Value": {"Fn::GetAtt": ["Cluster", "Port"]}}}}
                """.formatted(stack.name(), stage, subnets,
                old ? "{\"neptune_query_timeout\": 100, \"neptune_result_cache\": 1}"
                        : "{\"neptune_query_timeout\": 200}",
                settings, old ? "db.r5.large" : "db.r6g.large", more);
    }

    private String alone(String properties) {
        return """
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"},
                  "Cluster": {"Type": "AWS::Neptune::DBCluster", "Properties": {"DBClusterIdentifier": "%s", %s}}}}
                """.formatted(stack.name(), properties);
    }

    private static List<String> roles(DBCluster cluster) {
        return cluster.associatedRoles().stream().map(DBClusterRole::roleArn).toList();
    }

    private DBCluster cluster() {
        return neptune().describeDBClusters(request -> request.dbClusterIdentifier(stack.name())).dbClusters()
                .getFirst();
    }

    private DBInstance instance(String id) {
        return neptune().describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    private Map<String, String> parameters(String group) {
        return neptune().describeDBParameters(request -> request.dbParameterGroupName(group).source("user"))
                .parameters().stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    private Map<String, String> tags(String arn) {
        return neptune().listTagsForResource(request -> request.resourceName(arn)).tagList().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private NeptuneClient neptune() {
        return stack.client(NeptuneClient.builder());
    }
}
