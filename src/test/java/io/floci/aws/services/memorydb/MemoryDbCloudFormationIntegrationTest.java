package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.MemoryDbParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.services.memorydb.model.User;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::MemoryDB} types, with clusters that start no container. */
@QuarkusTest
@TestProfile(MemoryDbSubnetGroupIntegrationTest.MockMode.class)
class MemoryDbCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String FAMILY = "memorydb_valkey7";

    @Inject
    MemoryDbService memoryDb;

    @Inject
    MemoryDbParameterGroupService parameterGroups;

    @Inject
    MemoryDbParameterCatalog catalog;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-mdb");

    @Test
    void aClusterAndWhatItUsesChangeInPlaceAndRollBack() {
        Stack created = stack.create(cluster("one", ""));
        String name = stack.name();
        for (String type : List.of("User", "Acl", "Subnets", "Parameters", "Cluster")) {
            assertEquals(name, output(created, type), "Ref is the name");
            assertThat(output(created, type + "Arn"), containsString(":000000000000:"));
        }
        assertEquals("available", output(created, "Status"));
        assertTrue(memoryDb.getCluster(name, REGION).isTlsEnabled(), "TLS is on by default");
        assertEquals("6379", output(created, "Port"));
        assertFalse(output(created, "Address").isEmpty());
        assertHas(created, "one");

        stack.update(cluster("two", CfnStackWaits.failingResourceAfter("Cluster")), "UPDATE_ROLLBACK_COMPLETE");
        assertHas(created, "one");

        assertHas(stack.update(cluster("two", ""), "UPDATE_COMPLETE"), "two");

        CfnStackWaits.deleteStack(name);
        assertThrows(AwsException.class, () -> memoryDb.getCluster(name, REGION));
        assertThrows(AwsException.class, () -> memoryDb.describeAcls(name, REGION));
        assertThrows(AwsException.class, () -> memoryDb.describeUsers(name, REGION));
        assertThrows(AwsException.class, () -> memoryDb.describeSubnetGroups(name, REGION));
        assertThrows(AwsException.class, () -> parameterGroups.describe(name, null, null, REGION));
    }

    /**
     * An ACL that holds the default user from before its refusal: the update drops it, as the template does, and the
     * failing resource rolls the stack back, which puts it back. The restore keeps it; the default user signs in
     * nowhere but open-access, so the stack's update and rollback grant nothing.
     */
    @Test
    void aStackOverAnAclThatHoldsTheDefaultUserRollsBackToIt() {
        stack.create(cluster("one", ""));
        memoryDb.restoreAclMembers(stack.name(), List.of("default", stack.name()), REGION);

        stack.update(cluster("two", CfnStackWaits.failingResourceAfter("Cluster")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("default", stack.name()), acl().getUserNames());
    }

    @Test
    void settingsThatATemplateDropsStay() {
        stack.create("""
                {"Resources": {
                  "User": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s",
                    "AccessString": "on ~a* +get", "AuthenticationMode": {"Type": "password", "Passwords": ["one"]}}},
                  "Acl": {"Type": "AWS::MemoryDB::ACL", "Properties": {"ACLName": "%1$s",
                    "UserNames": [{"Ref": "User"}]}},
                  "Parameters": {"Type": "AWS::MemoryDB::ParameterGroup", "Properties": {
                    "ParameterGroupName": "%1$s", "Family": "%2$s", "Parameters": {"activedefrag": "yes"}}}}}"""
                .formatted(stack.name(), FAMILY));

        stack.update("""
                {"Resources": {
                  "User": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s"}},
                  "Acl": {"Type": "AWS::MemoryDB::ACL", "Properties": {"ACLName": "%1$s"}},
                  "Parameters": {"Type": "AWS::MemoryDB::ParameterGroup", "Properties": {
                    "ParameterGroupName": "%1$s", "Family": "%2$s"}}}}"""
                .formatted(stack.name(), FAMILY), "UPDATE_COMPLETE");

        assertEquals("on ~a* +get", user().getAccessString());
        assertEquals(List.of("one"), user().getPasswords());
        assertEquals(List.of(stack.name()), acl().getUserNames());
        assertEquals(Map.of("activedefrag", "yes"), parameterGroup().overrides());
    }

    /** One UpdateParameterGroup takes 20 parameters at most. */
    @Test
    void aParameterGroupTakesMoreParametersThanOneRequest() {
        ObjectNode parameters = mapper.createObjectNode();
        catalog.parameters(FAMILY, Map.of()).stream().map(parameter -> parameter.get("Name"))
                .filter(parameter -> catalog.parameter(FAMILY, parameter).modifiable())
                .forEach(parameter -> parameters.put(parameter,
                        catalog.parameter(FAMILY, parameter).defaultValue()));
        assertTrue(parameters.size() > 20, "the family has enough parameters for a second request");

        stack.create("""
                {"Resources": {"Parameters": {"Type": "AWS::MemoryDB::ParameterGroup", "Properties": {
                  "ParameterGroupName": "%s", "Family": "%s", "Parameters": %s}}}}"""
                .formatted(stack.name(), FAMILY, parameters));

        assertEquals(parameters.size(), parameterGroup().overrides().size());
    }

    @Test
    void aNameInUseIsRefusedAndItsOwnerKept() {
        String user = """
                {"Resources": {"User": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%s",
                  "AccessString": "on ~* +%s", "AuthenticationMode": {"Type": "iam"}}}}}""";
        stack.create(user.formatted(stack.name(), "get"));
        String other = stack.name() + "-second";

        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), other,
                user.formatted(stack.name(), "set"), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(other), containsString("already exists"));
        CfnStackWaits.deleteStack(other);
        assertEquals("on ~* +get", user().getAccessString());
    }

    private void assertHas(Stack current, String step) {
        boolean first = "one".equals(step);
        String name = stack.name();
        User user = user();
        assertEquals("on ~" + step + "* +get", user.getAccessString());
        assertEquals(List.of("password-" + step), user.getPasswords());
        assertEquals(first ? List.of(name) : List.of(name + "-other"), acl().getUserNames());
        SubnetGroup subnets = memoryDb.describeSubnetGroups(name, REGION).iterator().next();
        assertEquals(step, subnets.getDescription());
        assertEquals(Set.of(subnet("a"), subnet(first ? "b" : "c")), subnets.getSubnetAvailabilityZones().keySet());
        assertEquals(first ? Map.of("maxmemory-policy", "allkeys-lru")
                : Map.of("maxmemory-policy", "volatile-lru", "activedefrag", "yes"), parameterGroup().overrides());

        Cluster cluster = memoryDb.getCluster(name, REGION);
        assertEquals(step, cluster.getDescription());
        assertEquals(first ? name : "open-access", cluster.getAclName());
        assertEquals(first ? "db.t4g.small" : "db.r6g.large", cluster.getNodeType());
        assertEquals(first ? 1 : 2, cluster.getNumberOfShards());
        assertEquals(first ? null : 1, cluster.getNumberOfReplicasPerShard());
        assertEquals(first ? 1 : 3, cluster.getSnapshotRetentionLimit());
        assertEquals("sun:23:00-mon:01:30", cluster.getMaintenanceWindow(), "a dropped setting stays");
        assertEquals(name, cluster.getParameterGroupName());
        assertEquals(name, cluster.getSubnetGroupName());
        assertTrue(cluster.isTlsEnabled());
        for (String type : List.of("UserArn", "AclArn", "SubnetsArn", "ClusterArn")) {
            assertEquals(Map.of("Step", step), StackTags.others(memoryDb.storedTags(output(current, type))), type);
        }
        assertEquals(Map.of("Step", step),
                StackTags.others(parameterGroups.storedTags(output(current, "ParametersArn"))));
    }

    private User user() {
        return memoryDb.describeUsers(stack.name(), REGION).iterator().next();
    }

    private Acl acl() {
        return memoryDb.describeAcls(stack.name(), REGION).iterator().next();
    }

    private MemoryDbParameterGroup parameterGroup() {
        return parameterGroups.describe(stack.name(), null, null, REGION).values().getFirst();
    }

    private static String subnet(String zone) {
        return Ec2Service.defaultSubnetId(REGION, zone, "000000000000");
    }

    private String cluster(String step, String more) {
        boolean first = "one".equals(step);
        return """
                {"Resources": {
                  "User": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s",
                    "AccessString": "on ~%2$s* +get",
                    "AuthenticationMode": {"Type": "password", "Passwords": ["password-%2$s"]},
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Other": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s-other",
                    "AccessString": "on ~* +@all", "AuthenticationMode": {"Type": "iam"}}},
                  "Acl": {"Type": "AWS::MemoryDB::ACL", "Properties": {"ACLName": "%1$s",
                    "UserNames": [{"Ref": "%3$s"}], "Tags": [{"Key": "Step", "Value": "%2$s"}]},
                    "DependsOn": ["User", "Other"]},
                  "Subnets": {"Type": "AWS::MemoryDB::SubnetGroup", "Properties": {"SubnetGroupName": "%1$s",
                    "Description": "%2$s", "SubnetIds": ["%4$s", "%5$s"],
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Parameters": {"Type": "AWS::MemoryDB::ParameterGroup", "Properties": {
                    "ParameterGroupName": "%1$s", "Family": "%6$s", "Description": "d", "Parameters": {%7$s},
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Cluster": {"Type": "AWS::MemoryDB::Cluster", "Properties": {"ClusterName": "%1$s",
                    "Description": "%2$s", "SubnetGroupName": {"Ref": "Subnets"},
                    "ParameterGroupName": {"Ref": "Parameters"}, %8$s,
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}, "DependsOn": "Acl"}%9$s},
                 "Outputs": {
                  "User": {"Value": {"Ref": "User"}}, "UserArn": {"Value": {"Fn::GetAtt": ["User", "Arn"]}},
                  "Acl": {"Value": {"Ref": "Acl"}}, "AclArn": {"Value": {"Fn::GetAtt": ["Acl", "Arn"]}},
                  "Subnets": {"Value": {"Ref": "Subnets"}},
                  "SubnetsArn": {"Value": {"Fn::GetAtt": ["Subnets", "ARN"]}},
                  "Parameters": {"Value": {"Ref": "Parameters"}},
                  "ParametersArn": {"Value": {"Fn::GetAtt": ["Parameters", "ARN"]}},
                  "Cluster": {"Value": {"Ref": "Cluster"}},
                  "ClusterArn": {"Value": {"Fn::GetAtt": ["Cluster", "ARN"]}},
                  "Status": {"Value": {"Fn::GetAtt": ["Cluster", "Status"]}},
                  "Address": {"Value": {"Fn::GetAtt": ["Cluster", "ClusterEndpoint.Address"]}},
                  "Port": {"Value": {"Fn::GetAtt": ["Cluster", "ClusterEndpoint.Port"]}}}}"""
                .formatted(stack.name(), step, first ? "User" : "Other", subnet("a"), subnet(first ? "b" : "c"),
                        FAMILY, first ? "\"maxmemory-policy\": \"allkeys-lru\""
                                : "\"maxmemory-policy\": \"volatile-lru\", \"activedefrag\": \"yes\"",
                        first ? """
                                "NodeType": "db.t4g.small", "ACLName": {"Ref": "Acl"}, "SnapshotRetentionLimit": 1,
                                "MaintenanceWindow": "sun:23:00-mon:01:30\"""" : """
                                "NodeType": "db.r6g.large", "ACLName": "open-access", "SnapshotRetentionLimit": 3,
                                "NumShards": 2, "NumReplicasPerShard": 1""", more);
    }
}
