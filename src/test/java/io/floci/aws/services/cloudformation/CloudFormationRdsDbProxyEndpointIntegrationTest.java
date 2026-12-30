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
import software.amazon.awssdk.services.rds.model.DBProxyEndpoint;
import software.amazon.awssdk.services.rds.model.DbProxyEndpointNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::RDS::DBProxyEndpoint}: made on its proxy, updated in place, and moved to a renamed proxy. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsDbProxyEndpointIntegrationTest {

    private static final String CREATED = """
            "TargetRole": "READ_ONLY", "Tags": [{"Key": "env", "Value": "dev"}]""";
    private static final String CHANGED = """
            "TargetRole": "READ_ONLY", "VpcSecurityGroupIds": [{"Ref": "Group"}],
            "Tags": [{"Key": "env", "Value": "prod"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-readers");

    @Test
    void theEndpointFollowsTheTemplateAndIsReplacedUnderANewName() {
        Stack created = stack.create(template("one", CREATED, ""));
        String name = output(created, "Name");
        DBProxyEndpoint endpoint = endpoint(name);
        assertEquals("READ_ONLY", endpoint.targetRoleAsString());
        assertEquals(output(created, "Arn"), endpoint.dbProxyEndpointArn());
        assertEquals(output(created, "Host"), endpoint.endpoint());
        assertEquals(output(created, "Vpc"), endpoint.vpcId());
        assertEquals("false", output(created, "Default"));
        rds().addTagsToResource(request -> request.resourceName(endpoint.dbProxyEndpointArn())
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template("one", CHANGED, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(output(created, "Group")), endpoint(name).vpcSecurityGroupIds());
        assertEquals(Map.of("env", "prod", "owner", "ops"), tags(name));

        Stack renamed = stack.update(template("two", CHANGED, ""), "UPDATE_COMPLETE");
        String replacement = output(renamed, "Name");
        assertEquals(stack.name() + "-readers-two", replacement);
        assertEquals(stack.name() + "-proxy", endpoint(replacement).dbProxyName());
        assertEquals(Map.of("env", "prod"), tags(replacement));
        assertThrows(DbProxyEndpointNotFoundException.class, () -> endpoint(name));

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(DbProxyEndpointNotFoundException.class, () -> endpoint(replacement));
    }

    @Test
    void aFailedUpdatePutsTheGroupsAndTheTagsBack() {
        Stack created = stack.create(template("one", CREATED, ""));
        String name = output(created, "Name");
        DBProxyEndpoint before = endpoint(name);
        String failing = CfnStackWaits.failingResourceAfter("Readers");

        for (String endpoint : List.of("one", "two")) {
            Stack rolledBack = stack.update(template(endpoint, CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(output(created, "Arn"), output(rolledBack, "Arn"));
            assertEquals(before, endpoint(name));
            assertEquals(Map.of("env", "dev"), tags(name));
        }
        assertThrows(DbProxyEndpointNotFoundException.class, () -> endpoint(stack.name() + "-readers-two"));
    }

    private String template(String endpoint, String properties, String more) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.48.0.0/16"}},
                  "A": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.48.0.0/24",
                    "AvailabilityZone": "us-east-1a"}},
                  "B": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.48.1.0/24",
                    "AvailabilityZone": "us-east-1b"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "readers"}},
                  "Proxy": {"Type": "AWS::RDS::DBProxy", "Properties": {"DBProxyName": "%1$s-proxy",
                    "EngineFamily": "POSTGRESQL", "RoleArn": "arn:aws:iam::000000000000:role/proxy",
                    "DefaultAuthScheme": "IAM_AUTH", "VpcSubnetIds": [{"Ref": "A"}, {"Ref": "B"}]}},
                  "Readers": {"Type": "AWS::RDS::DBProxyEndpoint", "Properties": {"DBProxyName": {"Ref": "Proxy"},
                    "DBProxyEndpointName": "%1$s-readers-%2$s", "VpcSubnetIds": [{"Ref": "A"}, {"Ref": "B"}],
                    %3$s}}%4$s},
                 "Outputs": {"Name": {"Value": {"Ref": "Readers"}},
                   "Group": {"Value": {"Fn::GetAtt": ["Group", "GroupId"]}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Readers", "DBProxyEndpointArn"]}},
                   "Host": {"Value": {"Fn::GetAtt": ["Readers", "Endpoint"]}},
                   "Vpc": {"Value": {"Fn::GetAtt": ["Readers", "VpcId"]}},
                   "Default": {"Value": {"Fn::GetAtt": ["Readers", "IsDefault"]}}}}"""
                .formatted(stack.name(), endpoint, properties, more);
    }

    private DBProxyEndpoint endpoint(String name) {
        return rds().describeDBProxyEndpoints(request -> request.dbProxyEndpointName(name)).dbProxyEndpoints()
                .getFirst();
    }

    private Map<String, String> tags(String name) {
        return RdsTags.declared(rds(), endpoint(name).dbProxyEndpointArn());
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
