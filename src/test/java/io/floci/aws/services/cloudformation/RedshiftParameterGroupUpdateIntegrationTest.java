package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Parameter;
import software.amazon.awssdk.services.redshift.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The parameters of an AWS::Redshift::ClusterParameterGroup follow the template on an update and on its rollback. */
@QuarkusTest
class RedshiftParameterGroupUpdateIntegrationTest {

    private static final String STACK = "redshift-parameters";
    private static final String TEMPLATE = """
            {"Parameters": {"Logging": {"Type": "String", "Default": "true"}},
             "Resources": {"Group": {"Type": "AWS::Redshift::ClusterParameterGroup", "Properties": {
               "ParameterGroupName": "%s", "ParameterGroupFamily": "redshift-1.0", "Description": "d"%s}}%s}}
            """;
    private static final String DECLARED = """
            , "Parameters": [
              {"ParameterName": "enable_user_activity_logging", "ParameterValue": {"Ref": "Logging"}},
              {"ParameterName": "statement_timeout", "ParameterValue": "5000"}],
            "Tags": [{"Key": "team", "Value": "blue"}]""";
    private static final String FEWER = """
            , "Parameters": [{"ParameterName": "statement_timeout", "ParameterValue": "9000"}],
            "Tags": [{"Key": "team", "Value": "red"}]""";

    @Test
    void anUpdateResetsWhatTheTemplateDropsAndItsRollbackSetsItAgain() {
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1);
             RedshiftClient redshift = AwsTestClients.create(RedshiftClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(stacks, STACK, template(DECLARED, ""), "CREATE_COMPLETE");
            Map<String, String> declared = Map.of("enable_user_activity_logging", "true", "statement_timeout", "5000");
            assertEquals(declared, set(redshift));

            CfnStackWaits.updateStack(stacks, STACK, template(FEWER, CfnStackWaits.failingResourceAfter("Group")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(declared, set(redshift));
            assertEquals(List.of("blue"), teams(redshift));

            CfnStackWaits.updateStack(stacks, STACK, template(FEWER, ""), "UPDATE_COMPLETE");
            assertEquals(Map.of("statement_timeout", "9000"), set(redshift));
            assertEquals(List.of("red"), teams(redshift));

            CfnStackWaits.updateStack(stacks, STACK, template("", ""), "UPDATE_COMPLETE");
            assertEquals(Map.of(), set(redshift));
            CfnStackWaits.deleteStack(stacks, STACK);
        }
    }

    private static String template(String parameters, String later) {
        return TEMPLATE.formatted(STACK, parameters, later);
    }

    private static List<String> teams(RedshiftClient redshift) {
        return redshift.describeClusterParameterGroups(request -> request.parameterGroupName(STACK)).parameterGroups()
                .getFirst().tags().stream().filter(tag -> tag.key().equals("team")).map(Tag::value).toList();
    }

    /** The parameters that the group has a value of its own for. */
    private static Map<String, String> set(RedshiftClient redshift) {
        return redshift.describeClusterParameters(request -> request.parameterGroupName(STACK).source("user"))
                .parameters().stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }
}
