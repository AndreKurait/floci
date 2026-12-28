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
import software.amazon.awssdk.services.rds.model.ConnectionPoolConfigurationInfo;
import software.amazon.awssdk.services.rds.model.DBProxyTarget;
import software.amazon.awssdk.services.rds.model.DBProxyTargetGroup;
import software.amazon.awssdk.services.rds.model.DbProxyNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::RDS::DBProxyTargetGroup}: it moves with a renamed proxy, and a failed update puts it back. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsDbProxyTargetGroupIntegrationTest {

    private static final String CREATED = """
            "DBInstanceIdentifiers": [{"Ref": "First"}], "Tags": [{"Key": "env", "Value": "dev"}],
            "ConnectionPoolConfigurationInfo": {"MaxConnectionsPercent": 90, "MaxIdleConnectionsPercent": 40,
              "ConnectionBorrowTimeout": 17, "InitQuery": "SET x=1",
              "SessionPinningFilters": ["EXCLUDE_VARIABLE_SETS"]}""";
    private static final String CHANGED = """
            "DBInstanceIdentifiers": [{"Ref": "Second"}], "Tags": [{"Key": "env", "Value": "prod"}],
            "ConnectionPoolConfigurationInfo": {"MaxConnectionsPercent": 50}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-targets");

    @Test
    void theGroupFollowsTheTemplateAndARenamedProxy() {
        Stack created = stack.create(template("one", CREATED, ""));
        String proxy = output(created, "Proxy");
        assertEquals("90 40 17 SET x=1 [EXCLUDE_VARIABLE_SETS]", pool(proxy));
        assertEquals(List.of(output(created, "First")), targets(proxy));
        assertEquals(output(created, "Group"), group(proxy).targetGroupArn());
        rds().addTagsToResource(request -> request.resourceName(group(proxy).targetGroupArn())
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template("one", CHANGED, ""), "UPDATE_COMPLETE");
        assertEquals("50 25 120 null []", pool(proxy));
        assertEquals(List.of(output(created, "Second")), targets(proxy));
        assertEquals(Map.of("env", "prod", "owner", "ops"), tags(proxy));

        Stack renamed = stack.update(template("two", CHANGED, ""), "UPDATE_COMPLETE");
        String replacement = output(renamed, "Proxy");
        assertNotEquals(proxy, replacement);
        assertEquals(output(renamed, "Group"), group(replacement).targetGroupArn());
        assertEquals("50 25 120 null []", pool(replacement));
        assertEquals(List.of(output(created, "Second")), targets(replacement));
        assertEquals(Map.of("env", "prod"), tags(replacement));
        assertThrows(DbProxyNotFoundException.class, () -> group(proxy));
    }

    @Test
    void aFailedUpdatePutsTheTargetsThePoolAndTheTagsBack() {
        Stack created = stack.create(template("one", CREATED, ""));
        String proxy = output(created, "Proxy");
        String failing = CfnStackWaits.failingResourceAfter("Targets");

        for (String suffix : List.of("one", "two")) {
            Stack rolledBack = stack.update(template(suffix, CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(output(created, "Group"), output(rolledBack, "Group"));
            assertEquals("90 40 17 SET x=1 [EXCLUDE_VARIABLE_SETS]", pool(proxy));
            assertEquals(List.of(output(created, "First")), targets(proxy));
            assertEquals(Map.of("env", "dev"), tags(proxy));
        }
        assertThrows(DbProxyNotFoundException.class, () -> group(stack.name() + "-two"));
    }

    @Test
    void anUpdateLeavesWhatTheTemplateDidNotChange() {
        Stack created = stack.create(template("one", CREATED, ""));
        String proxy = output(created, "Proxy");
        String second = output(created, "Second");
        rds().modifyDBProxyTargetGroup(request -> request.dbProxyName(proxy).targetGroupName("default")
                .connectionPoolConfig(pool -> pool.maxConnectionsPercent(30).maxIdleConnectionsPercent(10)));
        String outside = pool(proxy);
        assertTrue(outside.startsWith("30 10 "), outside);

        String retargeted = CREATED.replace("First", "Second");
        stack.update(template("one", retargeted, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(second), targets(proxy));
        assertEquals(outside, pool(proxy));

        rds().deregisterDBProxyTargets(request -> request.dbProxyName(proxy).dbInstanceIdentifiers(second));
        String pooled = retargeted.replace("\"MaxConnectionsPercent\": 90", "\"MaxConnectionsPercent\": 80");
        stack.update(template("one", pooled, ""), "UPDATE_COMPLETE");
        assertEquals("80 40 17 SET x=1 [EXCLUDE_VARIABLE_SETS]", pool(proxy));
        assertEquals(List.of(), targets(proxy));

        stack.update(template("one", pooled.replace("\"dev\"", "\"prod\""), ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("env", "prod"), tags(proxy));
        assertEquals(List.of(), targets(proxy));
    }

    private String template(String suffix, String properties, String more) {
        String database = """
                {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres", "AllocatedStorage": "20",
                  "DBInstanceClass": "db.t3.micro", "MasterUsername": "admin_user",
                  "MasterUserPassword": "correct-horse-1"}}""";
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.47.0.0/16"}},
                  "A": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.47.0.0/24",
                    "AvailabilityZone": "us-east-1a"}},
                  "B": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.47.1.0/24",
                    "AvailabilityZone": "us-east-1b"}},
                  "First": %1$s, "Second": %1$s,
                  "Proxy": {"Type": "AWS::RDS::DBProxy", "Properties": {"DBProxyName": "%2$s-%3$s",
                    "EngineFamily": "POSTGRESQL", "RoleArn": "arn:aws:iam::000000000000:role/proxy",
                    "DefaultAuthScheme": "IAM_AUTH", "VpcSubnetIds": [{"Ref": "A"}, {"Ref": "B"}]}},
                  "Targets": {"Type": "AWS::RDS::DBProxyTargetGroup", "Properties": {
                    "DBProxyName": {"Ref": "Proxy"}, "TargetGroupName": "default", %4$s}}%5$s},
                 "Outputs": {"Proxy": {"Value": {"Ref": "Proxy"}}, "Group": {"Value": {"Ref": "Targets"}},
                   "First": {"Value": {"Ref": "First"}}, "Second": {"Value": {"Ref": "Second"}}}}"""
                .formatted(database, stack.name(), suffix, properties, more);
    }

    private DBProxyTargetGroup group(String proxy) {
        return rds().describeDBProxyTargetGroups(request -> request.dbProxyName(proxy)).targetGroups().getFirst();
    }

    private String pool(String proxy) {
        ConnectionPoolConfigurationInfo pool = group(proxy).connectionPoolConfig();
        return pool.maxConnectionsPercent() + " " + pool.maxIdleConnectionsPercent() + " "
                + pool.connectionBorrowTimeout() + " " + pool.initQuery() + " " + pool.sessionPinningFilters();
    }

    private List<String> targets(String proxy) {
        return rds().describeDBProxyTargets(request -> request.dbProxyName(proxy)).targets().stream()
                .map(DBProxyTarget::rdsResourceId).toList();
    }

    private Map<String, String> tags(String proxy) {
        return rds().listTagsForResource(request -> request.resourceName(group(proxy).targetGroupArn())).tagList()
                .stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
