package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineAliasResponse;
import software.amazon.awssdk.services.sfn.model.SfnException;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::StepFunctions::StateMachineVersion} and {@code ...StateMachineAlias} through a stack. */
@QuarkusTest
class CloudFormationStateMachineAliasIntegrationTest {
    private static final String ACCOUNT = "867530900004";

    @Test
    void versionAndAliasAreProvisionedUpdatedInPlaceAndDeleted() {
        String stack = "cfn-sfn-alias-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
                SfnClient sfn = AwsTestClients.create(SfnClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            cfn.createStack(request -> request.stackName(stack).templateBody(template("first"))
                    .capabilitiesWithStrings("CAPABILITY_IAM"));
            Map<String, String> created = outputs(cfn, stack, "CREATE_COMPLETE");
            String machine = created.get("Machine");
            String version = created.get("VersionRef");
            String alias = created.get("AliasRef");
            try {
                assertEquals(version, created.get("VersionArn"));
                assertEquals(alias, created.get("AliasArn"));
                assertTrue(version.startsWith(machine + ":"), version);
                assertEquals(version, created.get("InitialVersionRef"),
                        "INITIAL still names the never-updated revision after a version was published");
                assertEquals(machine + ":live", alias);
                assertTrue(created.get("UnnamedRef").startsWith(machine + ":" + stack + "-Unnamed-"),
                        "an alias with no Name is named from its logical id: " + created.get("UnnamedRef"));
                DescribeStateMachineAliasResponse described = sfn.describeStateMachineAlias(request -> request.stateMachineAliasArn(alias));
                assertEquals("first", described.description());
                assertEquals(version, described.routingConfiguration().get(0).stateMachineVersionArn());
                assertEquals(100, described.routingConfiguration().get(0).weight());

                cfn.updateStack(request -> request.stackName(stack).templateBody(template("second"))
                        .capabilitiesWithStrings("CAPABILITY_IAM"));
                Map<String, String> updated = outputs(cfn, stack, "UPDATE_COMPLETE");
                assertEquals(alias, updated.get("AliasRef"), "an alias description change updates in place");
                assertEquals("second",
                        sfn.describeStateMachineAlias(request -> request.stateMachineAliasArn(alias)).description());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            SfnException gone = assertThrows(SfnException.class, () ->
                    sfn.describeStateMachineAlias(request -> request.stateMachineAliasArn(alias)));
            assertEquals("ResourceNotFound", gone.awsErrorDetails().errorCode());
        }
    }

    private static Map<String, String> outputs(CloudFormationClient cfn, String stack, String status) {
        return CfnStackWaits.awaitStatus(cfn, stack, status).outputs()
                .stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String template(String description) {
        return """
                {
                  "Resources":{
                    "Role":{"Type":"AWS::IAM::Role","Properties":{
                      "AssumeRolePolicyDocument":{"Version":"2012-10-17","Statement":[{
                        "Effect":"Allow","Principal":{"Service":"states.amazonaws.com"},
                        "Action":"sts:AssumeRole"}]}}},
                    "Machine":{"Type":"AWS::StepFunctions::StateMachine","Properties":{
                      "RoleArn":{"Fn::GetAtt":["Role","Arn"]},
                      "Definition":{"StartAt":"Done","States":{"Done":{"Type":"Succeed"}}}}},
                    "Version":{"Type":"AWS::StepFunctions::StateMachineVersion","Properties":{
                      "StateMachineArn":{"Ref":"Machine"}}},
                    "InitialVersion":{"Type":"AWS::StepFunctions::StateMachineVersion","DependsOn":"Version",
                      "Properties":{"StateMachineArn":{"Ref":"Machine"},"StateMachineRevisionId":"INITIAL"}},
                    "Unnamed":{"Type":"AWS::StepFunctions::StateMachineAlias","DependsOn":"InitialVersion","Properties":{
                      "RoutingConfiguration":[{"StateMachineVersionArn":{"Ref":"Version"},"Weight":100}]}},
                    "Alias":{"Type":"AWS::StepFunctions::StateMachineAlias","DependsOn":"InitialVersion","Properties":{
                      "Name":"live","Description":"%s",
                      "RoutingConfiguration":[{"StateMachineVersionArn":{"Ref":"Version"},"Weight":100}]}}
                  },
                  "Outputs":{
                    "Machine":{"Value":{"Ref":"Machine"}},
                    "VersionRef":{"Value":{"Ref":"Version"}},
                    "VersionArn":{"Value":{"Fn::GetAtt":["Version","Arn"]}},
                    "AliasRef":{"Value":{"Ref":"Alias"}},
                    "AliasArn":{"Value":{"Fn::GetAtt":["Alias","Arn"]}},
                    "InitialVersionRef":{"Value":{"Ref":"InitialVersion"}},
                    "UnnamedRef":{"Value":{"Ref":"Unnamed"}}
                  }
                }
                """.formatted(description);
    }
}
