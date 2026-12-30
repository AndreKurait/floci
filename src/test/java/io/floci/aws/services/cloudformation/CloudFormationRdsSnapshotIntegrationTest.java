package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.RdsTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterSnapshot;
import software.amazon.awssdk.services.rds.model.DBSnapshot;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code AWS::RDS::DBSnapshot} and {@code AWS::RDS::ClusterSnapshot}: taken with the stack, tagged in place, and
 * replaced under another name.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsSnapshotIntegrationTest {

    private static final List<String> INSTANCE_ATTRIBUTES = List.of("DBSnapshotArn", "Engine", "EngineVersion",
            "Status", "SnapshotType", "MasterUsername", "Encrypted", "IAMDatabaseAuthenticationEnabled",
            "DbiResourceId", "SnapshotCreateTime", "OriginalSnapshotCreateTime", "InstanceCreateTime");
    private static final List<String> CLUSTER_ATTRIBUTES = List.of("DBClusterSnapshotArn", "Engine", "EngineVersion",
            "EngineMode", "Status", "SnapshotType", "MasterUsername", "LicenseModel", "StorageEncrypted",
            "IAMDatabaseAuthenticationEnabled", "DbClusterResourceId", "SnapshotCreateTime", "ClusterCreateTime");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-snap");

    @Test
    void theSnapshotsFollowTheTemplateAndLeaveWithIt() {
        Stack created = stack.create(template("one", "dev", ""));
        DBSnapshot instance = instances().getFirst();
        DBClusterSnapshot cluster = clusters().getFirst();
        assertEquals(stack.name() + "-one", instance.dbSnapshotIdentifier());
        assertEquals(stack.name() + "-one", cluster.dbClusterSnapshotIdentifier());
        assertEquals(instance.dbSnapshotArn(), output(created, "Instance"));
        assertEquals(cluster.dbClusterSnapshotArn(), output(created, "Cluster"));
        assertEquals(List.of(instance.dbSnapshotArn(), instance.engine(), instance.engineVersion(), instance.status(),
                instance.snapshotType(), instance.masterUsername(), "" + instance.encrypted(),
                "" + instance.iamDatabaseAuthenticationEnabled(), instance.dbiResourceId(),
                "" + instance.snapshotCreateTime(), "" + instance.snapshotCreateTime(),
                "" + instance.instanceCreateTime()), attributes(created, "Snapshot", INSTANCE_ATTRIBUTES));
        assertEquals(List.of(cluster.dbClusterSnapshotArn(), cluster.engine(), cluster.engineVersion(),
                cluster.engineMode(), cluster.status(), cluster.snapshotType(), cluster.masterUsername(),
                cluster.licenseModel(), "" + cluster.storageEncrypted(),
                "" + cluster.iamDatabaseAuthenticationEnabled(), cluster.dbClusterResourceId(),
                "" + cluster.snapshotCreateTime(), "" + cluster.clusterCreateTime()),
                attributes(created, "ClusterSnapshot", CLUSTER_ATTRIBUTES));
        assertEquals(String.join(",", cluster.availabilityZones()), output(created, "Zones"));
        List<String> arns = List.of(instance.dbSnapshotArn(), cluster.dbClusterSnapshotArn());
        arns.forEach(arn -> rds().addTagsToResource(request -> request.resourceName(arn)
                .tags(Tag.builder().key("owner").value("ops").build())));

        stack.update(template("one", "prod", CfnStackWaits.failingResourceAfter("Taken")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertTags(arns, Map.of("env", "dev", "owner", "ops"));

        Stack updated = stack.update(template("one", "prod", ""), "UPDATE_COMPLETE");
        assertEquals(arns, List.of(output(updated, "Instance"), output(updated, "Cluster")));
        assertTags(arns, Map.of("env", "prod", "owner", "ops"));

        stack.update(template("two", "test", CfnStackWaits.failingResourceAfter("Taken")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertSnapshots("one");
        assertTags(arns, Map.of("env", "prod", "owner", "ops"));

        Stack replaced = stack.update(template("two", "prod", ""), "UPDATE_COMPLETE");
        List<String> others = List.of(output(replaced, "Instance"), output(replaced, "Cluster"));
        assertEquals(others, List.of(instances().getFirst().dbSnapshotArn(),
                clusters().getFirst().dbClusterSnapshotArn()));
        assertSnapshots("two");
        assertTags(others, Map.of("env", "prod"));

        stack.update(template("two", "prod", "").replaceFirst("(?s),\\s*\"Snapshot\": .*", "}}"), "UPDATE_COMPLETE");
        assertEquals(List.of(), instances());
        assertEquals(List.of(), clusters());
    }

    private String template(String suffix, String env, String more) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"DBInstanceIdentifier": "%1$s",
                    "Engine": "postgres", "EngineVersion": "16.3", "DBInstanceClass": "db.t3.micro",
                    "AllocatedStorage": "20", "MasterUsername": "admin", "MasterUserPassword": "password123"}},
                  "Aurora": {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%1$s-c",
                    "Engine": "aurora-postgresql", "EngineVersion": "16.3", "MasterUsername": "admin",
                    "MasterUserPassword": "password123"}},
                  "Snapshot": {"Type": "AWS::RDS::DBSnapshot", "Properties": {
                    "DBSnapshotIdentifier": "%1$s-%2$s", "DBInstanceIdentifier": {"Ref": "Db"},
                    "Tags": [{"Key": "env", "Value": "%3$s"}]}},
                  "ClusterSnapshot": {"Type": "AWS::RDS::ClusterSnapshot", "Properties": {
                    "DBClusterSnapshotIdentifier": "%1$s-%2$s", "DBClusterIdentifier": {"Ref": "Aurora"},
                    "Tags": [{"Key": "env", "Value": "%3$s"}]}},
                  "Taken": {"Type": "AWS::CloudFormation::WaitConditionHandle",
                    "DependsOn": ["Snapshot", "ClusterSnapshot"]}%4$s},
                 "Outputs": {"Instance": {"Value": {"Ref": "Snapshot"}},
                   "Cluster": {"Value": {"Ref": "ClusterSnapshot"}},
                   %5$s, %6$s,
                   "Zones": {"Value": {"Fn::Join": [",",
                     {"Fn::GetAtt": ["ClusterSnapshot", "AvailabilityZones"]}]}}}}"""
                .formatted(stack.name(), suffix, env, more, outputs("Snapshot", INSTANCE_ATTRIBUTES),
                        outputs("ClusterSnapshot", CLUSTER_ATTRIBUTES));
    }

    private static String outputs(String resource, List<String> attributes) {
        return attributes.stream()
                .map(name -> """
                        "%1$s%2$s": {"Value": {"Fn::GetAtt": ["%1$s", "%2$s"]}}""".formatted(resource, name))
                .collect(Collectors.joining(", "));
    }

    private static List<String> attributes(Stack stack, String resource, List<String> names) {
        return names.stream().map(name -> output(stack, resource + name)).toList();
    }

    /** The instance and the cluster have the one snapshot named with {@code suffix} each. */
    private void assertSnapshots(String suffix) {
        List<String> expected = List.of(stack.name() + "-" + suffix);
        assertEquals(expected, instances().stream().map(DBSnapshot::dbSnapshotIdentifier).toList());
        assertEquals(expected, clusters().stream().map(DBClusterSnapshot::dbClusterSnapshotIdentifier).toList());
    }

    private void assertTags(List<String> arns, Map<String, String> expected) {
        arns.forEach(arn -> assertEquals(expected, RdsTags.declared(rds(), arn)));
    }

    private List<DBSnapshot> instances() {
        return rds().describeDBSnapshots(request -> request.dbInstanceIdentifier(stack.name())).dbSnapshots();
    }

    private List<DBClusterSnapshot> clusters() {
        return rds().describeDBClusterSnapshots(request -> request.dbClusterIdentifier(stack.name() + "-c"))
                .dbClusterSnapshots();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
