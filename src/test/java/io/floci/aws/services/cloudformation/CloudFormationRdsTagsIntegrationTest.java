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
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code Tags} on {@code AWS::RDS::DBInstance} and {@code AWS::RDS::DBCluster}, read back through
 * {@code ListTagsForResource}: they are there once the stack is created, a change to them updates the
 * database in place and leaves a tag added outside the stack alone, a template that drops them removes
 * them, and a failed update puts an instance's back.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsTagsIntegrationTest {

    private static final String DEV = """
            [{"Key": "env", "Value": "dev"}, {"Key": "team", "Value": "a"}]""";
    private static final String PROD = """
            [{"Key": "env", "Value": "prod"}, {"Key": "owner", "Value": "b"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-tags");

    @Test
    void anInstanceAndAClusterCarryTheirTemplateTagsAndFollowThemInPlace() {
        Stack created = stack.create(template(DEV, DEV, false));
        String dbId = output(created, "DbId");
        String clusterId = output(created, "ClusterId");
        assertEquals(Map.of("env", "dev", "team", "a"), tags(instanceArn(dbId)));
        assertEquals(Map.of("env", "dev", "team", "a"), tags(clusterArn(clusterId)));

        rds().addTagsToResource(request -> request.resourceName(instanceArn(dbId))
                .tags(Tag.builder().key("outside").value("x").build()));

        Stack changed = stack.update(template(PROD, PROD, false), "UPDATE_COMPLETE");
        assertEquals(dbId, output(changed, "DbId"));
        assertEquals(clusterId, output(changed, "ClusterId"));
        assertEquals(Map.of("env", "prod", "owner", "b", "outside", "x"), tags(instanceArn(dbId)));
        assertEquals(Map.of("env", "prod", "owner", "b"), tags(clusterArn(clusterId)));
    }

    @Test
    void aTemplateWithoutTagsLeavesNoneAndOneThatDropsThemRemovesThem() {
        Stack created = stack.create(template(null, null, false));
        String dbId = output(created, "DbId");
        String clusterId = output(created, "ClusterId");
        assertEquals(Map.of(), tags(instanceArn(dbId)));
        assertEquals(Map.of(), tags(clusterArn(clusterId)));

        stack.update(template(DEV, DEV, false), "UPDATE_COMPLETE");
        assertEquals(Map.of("env", "dev", "team", "a"), tags(instanceArn(dbId)));
        assertEquals(Map.of("env", "dev", "team", "a"), tags(clusterArn(clusterId)));

        stack.update(template(null, null, false), "UPDATE_COMPLETE");
        assertEquals(Map.of(), tags(instanceArn(dbId)));
        assertEquals(Map.of(), tags(clusterArn(clusterId)));
    }

    @Test
    void aFailedUpdatePutsTheInstanceTagsBack() {
        String dbId = output(stack.create(instanceTemplate(DEV, false)), "DbId");
        assertEquals(Map.of("env", "dev", "team", "a"), tags(instanceArn(dbId)));

        // The retag happens, then a later resource fails, so the stack rolls back.
        stack.update(instanceTemplate(PROD, true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("env", "dev", "team", "a"), tags(instanceArn(dbId)));
    }

    @Test
    void aFailedUpdatePutsTheClusterTagsBack() {
        String clusterId = output(stack.create(clusterTemplate(DEV, false)), "ClusterId");
        assertEquals(Map.of("env", "dev", "team", "a"), tags(clusterArn(clusterId)));

        // The retag happens, then a later resource fails, so the stack rolls back. The tags were all the update
        // changed, so the cluster's rollback is complete.
        stack.update(clusterTemplate(PROD, true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("env", "dev", "team", "a"), tags(clusterArn(clusterId)));
    }

    /** The cluster alone, with a resource that fails after it when {@code laterFails}. */
    private static String clusterTemplate(String tags, boolean laterFails) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"%s}}%s
                }, "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}
                """.formatted(tagsProperty(tags), laterFails ? CfnStackWaits.failingResourceAfter("Cluster") : "");
    }

    /** A standalone instance and an Aurora cluster, each with the {@code Tags} given, or none when null. */
    private static String template(String instanceTags, String clusterTags, boolean laterFails) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123"%s}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"%s}}%s
                }, "Outputs": {
                  "DbId": {"Value": {"Ref": "Db"}},
                  "ClusterId": {"Value": {"Ref": "Cluster"}}
                }}
                """.formatted(tagsProperty(instanceTags), tagsProperty(clusterTags),
                laterFails ? CfnStackWaits.failingResourceAfter("Db") : "");
    }

    /** The instance alone, with a resource that fails after it when {@code laterFails}. */
    private static String instanceTemplate(String tags, boolean laterFails) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123"%s}}%s
                }, "Outputs": {"DbId": {"Value": {"Ref": "Db"}}}}
                """.formatted(tagsProperty(tags), laterFails ? CfnStackWaits.failingResourceAfter("Db") : "");
    }

    private static String tagsProperty(String tags) {
        return tags == null ? "" : ", \"Tags\": " + tags;
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private String instanceArn(String id) {
        return rds().describeDBInstances(request -> request.dbInstanceIdentifier(id))
                .dbInstances().getFirst().dbInstanceArn();
    }

    private String clusterArn(String id) {
        return rds().describeDBClusters(request -> request.dbClusterIdentifier(id))
                .dbClusters().getFirst().dbClusterArn();
    }

    private Map<String, String> tags(String arn) {
        return rds().listTagsForResource(request -> request.resourceName(arn)).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
