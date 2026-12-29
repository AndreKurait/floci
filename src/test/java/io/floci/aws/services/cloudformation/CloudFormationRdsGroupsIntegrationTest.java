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
import software.amazon.awssdk.services.rds.model.Parameter;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code Parameters} of both kinds of RDS parameter group and the {@code Tags} of a subnet group. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsGroupsIntegrationTest {

    private static final String FIRST = """
            {"max_connections": 200, "log_statement": "ddl"}""";
    private static final String SECOND = """
            {"max_connections": "300", "rds.force_ssl": 1}""";
    private static final String TAGS = """
            [{"Key": "env", "Value": "dev"}, {"Key": "team", "Value": "a"}]""";
    private static final String OTHER_TAGS = """
            [{"Key": "env", "Value": "prod"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-groups");

    @Test
    void theGroupsHaveTheParametersOfTheTemplateAndFollowThem() {
        Stack created = stack.create(template(FIRST, TAGS, ""));
        Map<String, String> first = Map.of("max_connections", "200", "log_statement", "ddl");
        assertEquals(first, instanceParameters(created));
        assertEquals(first, clusterParameters(created));
        assertEquals(Map.of("env", "dev", "team", "a"), tags(created));

        rds().modifyDBParameterGroup(request -> request.dbParameterGroupName(output(created, "InstanceGroup"))
                .parameters(Parameter.builder().parameterName("work_mem").parameterValue("4096")
                        .applyMethod("immediate").build()));
        Stack changed = stack.update(template(SECOND, OTHER_TAGS, ""), "UPDATE_COMPLETE");

        assertEquals(output(created, "InstanceGroup"), output(changed, "InstanceGroup"));
        assertEquals(Map.of("max_connections", "300", "rds.force_ssl", "1", "work_mem", "4096"),
                instanceParameters(changed));
        assertEquals(Map.of("max_connections", "300", "rds.force_ssl", "1"), clusterParameters(changed));
        assertEquals(Map.of("env", "prod"), tags(changed));

        stack.update(template(null, null, ""), "UPDATE_COMPLETE");
        // As in AWS's handlers, an instance's group keeps its parameters when the template has none any more.
        assertEquals(Map.of("max_connections", "300", "rds.force_ssl", "1", "work_mem", "4096"),
                instanceParameters(changed));
        assertEquals(Map.of(), clusterParameters(changed));
        assertEquals(Map.of(), tags(changed));
    }

    @Test
    void aFailedUpdatePutsTheParametersBack() {
        Stack created = stack.create(groupsTemplate(FIRST, ""));

        stack.update(groupsTemplate(SECOND, CfnStackWaits.failingResourceAfter("ClusterGroup")),
                "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> first = Map.of("max_connections", "200", "log_statement", "ddl");
        assertEquals(first, instanceParameters(created));
        assertEquals(first, clusterParameters(created));
    }

    private static String template(String parameters, String tags, String more) {
        return """
                {"Resources": {
                  "A": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.0.0.0/24", "AvailabilityZone": "us-east-1a"}},
                  "B": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.0.1.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                  "Subnets": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {"DBSubnetGroupDescription": "s",
                    "SubnetIds": [{"Ref": "A"}, {"Ref": "B"}]%s}},
                %s
                }, "Outputs": {%s, "SubnetGroupArn": {"Value": {"Fn::GetAtt": ["Subnets", "DBSubnetGroupArn"]}}}}
                """.formatted(tags == null ? "" : ", \"Tags\": " + tags, groups(parameters) + more, OUTPUTS);
    }

    private static final String OUTPUTS = """
            "InstanceGroup": {"Value": {"Ref": "InstanceGroup"}}, "ClusterGroup": {"Value": {"Ref": "ClusterGroup"}}""";

    private static String groupsTemplate(String parameters, String more) {
        return "{\"Resources\": {" + groups(parameters) + more + "}, \"Outputs\": {" + OUTPUTS + "}}";
    }

    private static String groups(String parameters) {
        String property = parameters == null ? "" : ", \"Parameters\": " + parameters;
        // A DB cluster parameter group has to have the property.
        String required = parameters == null ? ", \"Parameters\": {}" : property;
        return """
                  "InstanceGroup": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {
                    "Description": "g", "Family": "postgres16"%s}},
                  "ClusterGroup": {"Type": "AWS::RDS::DBClusterParameterGroup", "Properties": {
                    "Description": "g", "Family": "aurora-postgresql16"%s}}""".formatted(property, required);
    }

    private Map<String, String> instanceParameters(Stack created) {
        return rds().describeDBParameters(request -> request.source("user")
                        .dbParameterGroupName(output(created, "InstanceGroup"))).parameters().stream()
                .collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    private Map<String, String> clusterParameters(Stack created) {
        return rds().describeDBClusterParameters(request -> request.source("user")
                        .dbClusterParameterGroupName(output(created, "ClusterGroup"))).parameters().stream()
                .collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    private Map<String, String> tags(Stack created) {
        return rds().listTagsForResource(request -> request.resourceName(output(created, "SubnetGroupArn")))
                .tagList().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
