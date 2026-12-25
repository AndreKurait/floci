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
import software.amazon.awssdk.services.rds.model.DBProxy;
import software.amazon.awssdk.services.rds.model.DbProxyNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::RDS::DBProxy}: a new name makes a new proxy, and a failed update leaves the proxy as it was. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsDbProxyIntegrationTest {

    private static final String CREATED = """
            "EngineFamily": "POSTGRESQL", "RequireTLS": true, "IdleClientTimeout": 60,
            "RoleArn": "arn:aws:iam::000000000000:role/one", "Tags": [{"Key": "env", "Value": "dev"}]""";
    private static final String CHANGED = """
            "EngineFamily": "POSTGRESQL", "DebugLogging": true, "IdleClientTimeout": 90,
            "RoleArn": "arn:aws:iam::000000000000:role/two", "VpcSecurityGroupIds": [{"Ref": "Group"}],
            "Tags": [{"Key": "env", "Value": "prod"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-proxy");

    @Test
    void anotherNameReplacesTheProxyAndTheOldOneIsRemoved() {
        String name = output(stack.create(template("one", CREATED, "")), "Name");
        rds().addTagsToResource(request -> request.resourceName(proxy(name).dbProxyArn())
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template("one", CHANGED, ""), "UPDATE_COMPLETE");
        assertEquals(90, proxy(name).idleClientTimeout());
        assertEquals(Map.of("env", "prod", "owner", "ops"), tags(name));

        Stack replaced = stack.update(template("two", CHANGED.replace("POSTGRESQL", "MYSQL"), ""), "UPDATE_COMPLETE");
        String replacement = output(replaced, "Name");
        assertEquals("MYSQL", proxy(replacement).engineFamily());
        assertEquals(proxy(replacement).dbProxyArn(), output(replaced, "Arn"));
        assertThrows(DbProxyNotFoundException.class, () -> proxy(name));
    }

    @Test
    void aFailedUpdatePutsTheProxyBackAndRemovesAReplacement() {
        Stack created = stack.create(template("one", CREATED, ""));
        String name = output(created, "Name");
        DBProxy before = proxy(name);
        String failing = CfnStackWaits.failingResourceAfter("Proxy");

        stack.update(template("one", CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertSameSettings(before, proxy(name));
        assertEquals(Map.of("env", "dev"), tags(name));

        Stack rolledBack = stack.update(template("two", CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertSameSettings(before, proxy(name));
        assertEquals(output(created, "Arn"), output(rolledBack, "Arn"));
        assertEquals(List.of(name), rds().describeDBProxies(request -> { }).dbProxies().stream().map(DBProxy::dbProxyName)
                .filter(proxy -> proxy.startsWith(stack.name())).toList());
    }

    @Test
    void aChangeThatNeedsANewProxyUnderTheSameNameIsRefused() {
        String name = output(stack.create(template("one", CREATED, "")), "Name");

        Stack refused = stack.update(template("one", CREATED.replace("POSTGRESQL", "MYSQL"), ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(name, output(refused, "Name"));
        assertEquals("POSTGRESQL", proxy(name).engineFamily());
    }

    private String template(String suffix, String properties, String more) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.46.0.0/16"}},
                  "A": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.46.0.0/24",
                    "AvailabilityZone": "us-east-1a"}},
                  "B": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.46.1.0/24",
                    "AvailabilityZone": "us-east-1b"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "proxy"}},
                  "Proxy": {"Type": "AWS::RDS::DBProxy", "Properties": {"DBProxyName": "%s-%s", %s,
                    "DefaultAuthScheme": "IAM_AUTH", "VpcSubnetIds": [{"Ref": "A"}, {"Ref": "B"}]}}%s},
                 "Outputs": {"Name": {"Value": {"Ref": "Proxy"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Proxy", "DBProxyArn"]}}}}"""
                .formatted(stack.name(), suffix, properties, more);
    }

    private static void assertSameSettings(DBProxy before, DBProxy after) {
        assertEquals(before.toBuilder().updatedDate(null).build(), after.toBuilder().updatedDate(null).build());
    }

    private DBProxy proxy(String name) {
        return rds().describeDBProxies(request -> request.dbProxyName(name)).dbProxies().getFirst();
    }

    private Map<String, String> tags(String name) {
        return rds().listTagsForResource(request -> request.resourceName(proxy(name).dbProxyArn())).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
