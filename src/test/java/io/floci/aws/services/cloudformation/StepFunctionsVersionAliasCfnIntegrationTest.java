package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineAliasResponse;
import software.amazon.awssdk.services.sfn.model.RoutingConfigurationListItem;
import software.amazon.awssdk.services.sfn.model.StateMachineVersionListItem;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack's {@code AWS::StepFunctions::StateMachineVersion} and {@code AWS::StepFunctions::StateMachineAlias}. */
@QuarkusTest
class StepFunctionsVersionAliasCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sfn-alias");

    @Test
    void aNewRevisionReplacesTheVersionAndTheAliasFollowsItInPlace() {
        Stack created = stack.create(template("Red", "first"));
        String machine = output(created, "Machine");
        String version = output(created, "VersionRef");
        String alias = output(created, "AliasRef");
        assertEquals(machine + ":1", version);
        assertEquals(version, output(created, "VersionArn"));
        assertEquals(machine + ":live", alias);
        assertEquals(alias, output(created, "AliasArn"));
        assertEquals("INITIAL", output(created, "Revision"));
        assertRouted(alias, "first", version);

        Stack updated = stack.update(template("Blue", "second"), "UPDATE_COMPLETE");

        String next = output(updated, "VersionRef");
        assertEquals(machine + ":2", next);
        assertEquals(sfn().describeStateMachine(request -> request.stateMachineArn(machine)).revisionId(),
                output(updated, "Revision"));
        assertEquals(alias, output(updated, "AliasRef"));
        assertRouted(alias, "second", next);
        assertEquals(List.of(next), versions(machine));

        CfnStackWaits.deleteStack(stack.name());
        AwsSdkErrors.assertAwsError("ResourceNotFound", 400,
                () -> sfn().describeStateMachineAlias(request -> request.stateMachineAliasArn(alias)));
        AwsSdkErrors.assertAwsError("StateMachineDoesNotExist", 400,
                () -> sfn().describeStateMachine(request -> request.stateMachineArn(next)));
    }

    private void assertRouted(String alias, String description, String version) {
        DescribeStateMachineAliasResponse described =
                sfn().describeStateMachineAlias(request -> request.stateMachineAliasArn(alias));
        assertEquals(description, described.description());
        assertEquals(1, described.routingConfiguration().size());
        RoutingConfigurationListItem route = described.routingConfiguration().getFirst();
        assertEquals(version, route.stateMachineVersionArn());
        assertEquals(100, route.weight());
    }

    private List<String> versions(String machine) {
        return sfn().listStateMachineVersions(request -> request.stateMachineArn(machine)).stateMachineVersions()
                .stream().map(StateMachineVersionListItem::stateMachineVersionArn).toList();
    }

    private SfnClient sfn() {
        return stack.client(SfnClient.builder());
    }

    /** A machine whose only state is {@code state}, its version, pinned to its revision, and the alias on it. */
    private static String template(String state, String description) {
        return """
                {
                  "Resources":{
                    "Role":{"Type":"AWS::IAM::Role","Properties":{
                      "AssumeRolePolicyDocument":{"Version":"2012-10-17","Statement":[{
                        "Effect":"Allow","Principal":{"Service":"states.amazonaws.com"},
                        "Action":"sts:AssumeRole"}]}}},
                    "Machine":{"Type":"AWS::StepFunctions::StateMachine","Properties":{
                      "RoleArn":{"Fn::GetAtt":["Role","Arn"]},
                      "Definition":{"StartAt":"%1$s","States":{"%1$s":{"Type":"Succeed"}}}}},
                    "Version":{"Type":"AWS::StepFunctions::StateMachineVersion","Properties":{
                      "StateMachineArn":{"Ref":"Machine"},
                      "StateMachineRevisionId":{"Fn::GetAtt":["Machine","StateMachineRevisionId"]}}},
                    "Alias":{"Type":"AWS::StepFunctions::StateMachineAlias","Properties":{
                      "Name":"live","Description":"%2$s",
                      "RoutingConfiguration":[{"StateMachineVersionArn":{"Ref":"Version"},"Weight":100}]}}
                  },
                  "Outputs":{
                    "Machine":{"Value":{"Ref":"Machine"}},
                    "Revision":{"Value":{"Fn::GetAtt":["Machine","StateMachineRevisionId"]}},
                    "VersionRef":{"Value":{"Ref":"Version"}},
                    "VersionArn":{"Value":{"Fn::GetAtt":["Version","Arn"]}},
                    "AliasRef":{"Value":{"Ref":"Alias"}},
                    "AliasArn":{"Value":{"Fn::GetAtt":["Alias","Arn"]}}
                  }
                }
                """.formatted(state, description);
    }
}
