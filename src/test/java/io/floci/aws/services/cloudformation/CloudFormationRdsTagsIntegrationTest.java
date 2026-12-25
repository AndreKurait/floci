package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Tag;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code Tags} on {@code AWS::RDS::DBInstance} and {@code AWS::RDS::DBCluster}, read back through
 * {@code ListTagsForResource}: they are there once the stack is created, a change to them updates the
 * database in place and leaves a tag added outside the stack alone, a template that drops them removes
 * them, and a failed update puts an instance's back. The update after one that was not undone gives them, and an
 * {@code AWS::RDS::DBSubnetGroup}, the tags of its own template.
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

    /** RDS refuses the setting before the tags are changed, and nothing is undone. */
    @ParameterizedTest
    @CsvSource({"db, false", "db, true", "subgrp, false", "subgrp, true"})
    void theUpdateAfterARefusedOneGivesTheTagsOfItsTemplate(String kind, boolean drops) {
        String arn = "arn:aws:rds:us-east-1:000000000000:" + kind + ":"
                + output(stack.create(refusable(kind, DEV, false)), "Id");
        assertEquals(Map.of("env", "dev", "team", "a"), tags(arn));

        updateWithoutRollback(refusable(kind, PROD, true), "UPDATE_FAILED");
        assertEquals(Map.of("env", "dev", "team", "a"), tags(arn));

        updateWithoutRollback(refusable(kind, drops ? null : PROD, false), "UPDATE_COMPLETE");
        assertEquals(drops ? Map.of() : Map.of("env", "prod", "owner", "b"), tags(arn));
    }

    @Test
    void aTagWhoseValueCanNoLongerBeReadIsTakenAway() {
        SsmClient ssm = stack.client(SsmClient.builder());
        String stored = "/" + stack.name() + "/value";
        String group = """
                {"Resources": {"Group": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {
                  "Description": "gone tag", "Family": "postgres16"%s}}
                }, "Outputs": {"Id": {"Value": {"Ref": "Group"}}}}
                """;
        ssm.putParameter(request -> request.name(stored).value("dev").type(ParameterType.STRING));
        String arn;
        try {
            arn = "arn:aws:rds:us-east-1:000000000000:pg:" + output(stack.create(group.formatted(
                    ", \"Tags\": [{\"Key\": \"env\", \"Value\": \"{{resolve:ssm:" + stored + "}}\"}]")), "Id");
            assertEquals(Map.of("env", "dev"), tags(arn));
        } finally {
            ssm.deleteParameter(request -> request.name(stored));
        }

        stack.update(group.formatted(""), "UPDATE_COMPLETE");

        assertEquals(Map.of(), tags(arn));
    }

    private void updateWithoutRollback(String template, String expectedStatus) {
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.updateStack(request -> request.stackName(stack.name()).templateBody(template).disableRollback(true));
        CfnStackWaits.awaitStatus(client, stack.name(), expectedStatus);
    }

    /** An instance or a subnet group; when {@code refused}, with less storage or a subnet that does not exist. */
    private static String refusable(String kind, String tags, boolean refused) {
        if ("db".equals(kind)) {
            return """
                    {"Resources": {
                      "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                        "DBInstanceClass": "db.t3.micro", "AllocatedStorage": %d, "MasterUsername": "dbadmin",
                        "MasterUserPassword": "password123"%s}}
                    }, "Outputs": {"Id": {"Value": {"Ref": "Db"}}}}
                    """.formatted(refused ? 20 : 30, tagsProperty(tags));
        }
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.81.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.81.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.81.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Group": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "refused update", "SubnetIds": [{"Ref": "SubnetA"}, %s]%s}}
                }, "Outputs": {"Id": {"Value": {"Ref": "Group"}}}}
                """.formatted(refused ? "\"subnet-0123456789abcdef0\"" : "{\"Ref\": \"SubnetB\"}", tagsProperty(tags));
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
