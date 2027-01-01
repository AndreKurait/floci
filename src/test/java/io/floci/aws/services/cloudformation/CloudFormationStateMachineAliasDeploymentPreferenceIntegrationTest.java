package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineAliasResponse;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DeploymentPreference} of {@code AWS::StepFunctions::StateMachineAlias}, which replaces
 * {@code RoutingConfiguration} to shift traffic gradually. Floci points the alias at the preference's version with all
 * traffic at once: exact for {@code ALL_AT_ONCE}, and the end state of {@code LINEAR} and {@code CANARY} without their
 * increments or the alarm rollback, which these tests pin as the documented gap rather than leave implied.
 */
@QuarkusTest
class CloudFormationStateMachineAliasDeploymentPreferenceIntegrationTest {
    private static final String ACCOUNT = "867530900005";

    private static String preference(String type, String version) {
        String shifting = "ALL_AT_ONCE".equals(type) ? "" : ",\"Percentage\":30,\"Interval\":90";
        return "{\"StateMachineVersionArn\":{\"Ref\":\"" + version + "\"},\"Type\":\"" + type + "\""
                + shifting + ",\"Alarms\":[\"never-evaluated\"]}";
    }

    private static String template(String aliasProperties) {
        return template(aliasProperties, "");
    }

    private static String template(String aliasProperties, String extraResources) {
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
                    "VersionA":{"Type":"AWS::StepFunctions::StateMachineVersion","Properties":{
                      "StateMachineArn":{"Ref":"Machine"},"Description":"a"}},
                    "VersionB":{"Type":"AWS::StepFunctions::StateMachineVersion","DependsOn":"VersionA","Properties":{
                      "StateMachineArn":{"Ref":"Machine"},"StateMachineRevisionId":"INITIAL","Description":"b"}},
                    "Alias":{"Type":"AWS::StepFunctions::StateMachineAlias","DependsOn":"VersionB","Properties":{
                      "Name":"live",%s}}%s
                  },
                  "Outputs":{
                    "VersionA":{"Value":{"Ref":"VersionA"}},
                    "VersionB":{"Value":{"Ref":"VersionB"}},
                    "Alias":{"Value":{"Ref":"Alias"}}
                  }
                }
                """.formatted(aliasProperties, extraResources);
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    /** The reason the Alias resource failed, from the stack's events: the stack's own reason only says it failed. */
    private static String aliasFailure(CloudFormationClient cfn, String stack) {
        return cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> "Alias".equals(event.logicalResourceId())
                        && "CREATE_FAILED".equals(event.resourceStatusAsString()))
                .map(event -> event.resourceStatusReason()).findFirst().orElse("no failure event");
    }

    /** The reasons of the Alias events of the stack, in order of arrival. */
    private static List<String> aliasReasons(CloudFormationClient cfn, String stack) {
        return cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> "Alias".equals(event.logicalResourceId()) && event.resourceStatusReason() != null)
                .map(event -> event.resourceStatusReason()).toList();
    }

    private static void assertRoutedTo(SfnClient sfn, String alias, String version) {
        DescribeStateMachineAliasResponse described = sfn.describeStateMachineAlias(request ->
                request.stateMachineAliasArn(alias));
        assertEquals(1, described.routingConfiguration().size());
        assertEquals(version, described.routingConfiguration().get(0).stateMachineVersionArn());
        assertEquals(100, described.routingConfiguration().get(0).weight());
    }

    @Test
    void anAliasCreatedWithAPreferencePointsAtItsVersionWithAllTraffic() {
        String stack = "cfn-alias-pref-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
             SfnClient sfn = AwsTestClients.create(SfnClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            try {
                // A canary of 30 percent over 90 minutes, with an alarm that does not exist: nothing waits and nothing fails.
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        template("\"DeploymentPreference\":" + preference("CANARY", "VersionA")), "CREATE_COMPLETE");
                Map<String, String> out = outputs(created);
                assertEquals("arn:aws:states", out.get("Alias").substring(0, 14));
                assertTrue(aliasReasons(cfn, stack).contains("CANARY shift over 90 minutes not emulated: the alias points "
                        + "at its version with all traffic at once; Alarms not evaluated"), aliasReasons(cfn, stack).toString());
                assertRoutedTo(sfn, out.get("Alias"), out.get("VersionA"));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void anUpdateShiftsAllTrafficToThePreferencesVersionForEveryType() {
        String stack = "cfn-alias-shift-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
             SfnClient sfn = AwsTestClients.create(SfnClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        template("\"DeploymentPreference\":" + preference("ALL_AT_ONCE", "VersionA")), "CREATE_COMPLETE");
                Map<String, String> out = outputs(created);
                String alias = out.get("Alias");
                assertRoutedTo(sfn, alias, out.get("VersionA"));

                for (String type : new String[] {"ALL_AT_ONCE", "LINEAR", "CANARY"}) {
                    // Each type moves the alias to the other version than the one before it, so every one is shown to shift.
                    String target = "LINEAR".equals(type) ? "VersionA" : "VersionB";
                    Stack updated = CfnStackWaits.updateStack(cfn, stack,
                            template("\"Description\":\"" + type + "\",\"DeploymentPreference\":"
                                    + preference(type, target)), "UPDATE_COMPLETE");
                    assertEquals(alias, outputs(updated).get("Alias"), "the alias is updated in place");
                    assertRoutedTo(sfn, alias, out.get(target));
                }
                // ALL_AT_ONCE is exact and says nothing; the other two say their shift was not emulated.
                List<String> notEmulated = aliasReasons(cfn, stack).stream()
                        .filter(reason -> reason.contains("not emulated")).toList();
                assertEquals(2, notEmulated.size(), notEmulated.toString());
                assertTrue(notEmulated.stream().anyMatch(reason -> reason.startsWith("LINEAR shift over 90 minutes")));
                assertTrue(notEmulated.stream().anyMatch(reason -> reason.startsWith("CANARY shift over 90 minutes")));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aShiftingPreferenceWithoutPercentageOrIntervalIsAccepted() {
        String stack = "cfn-alias-bare-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
             SfnClient sfn = AwsTestClients.create(SfnClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, template(
                        "\"DeploymentPreference\":{\"StateMachineVersionArn\":{\"Ref\":\"VersionA\"},"
                                + "\"Type\":\"LINEAR\"}"), "CREATE_COMPLETE");
                Map<String, String> out = outputs(created);
                assertRoutedTo(sfn, out.get("Alias"), out.get("VersionA"));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aFailedUpdateWithAPreferenceRollsBackToThePriorRouting() {
        String stack = "cfn-alias-rollback-" + UUID.randomUUID();
        // A role under the reserved service-linked path is refused. It depends on the alias, so it is created, and fails,
        // only after the alias moved: the rollback then has a real change to undo.
        String failing = ",\"Reserved\":{\"Type\":\"AWS::IAM::Role\",\"DependsOn\":\"Alias\",\"Properties\":{\"Path\":\"/aws-service-role/x.example/\","
                + "\"AssumeRolePolicyDocument\":{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"}}]}}}";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
             SfnClient sfn = AwsTestClients.create(SfnClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        template("\"Description\":\"before\",\"DeploymentPreference\":"
                                + preference("ALL_AT_ONCE", "VersionA")), "CREATE_COMPLETE");
                Map<String, String> out = outputs(created);
                String alias = out.get("Alias");

                CfnStackWaits.updateStack(cfn, stack,
                        template("\"Description\":\"after\",\"DeploymentPreference\":"
                                + preference("CANARY", "VersionB"), failing), "UPDATE_ROLLBACK_COMPLETE");
                // The alias was updated before the stack failed, or the test would pass without undoing anything.
                assertTrue(cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                                .anyMatch(event -> "Alias".equals(event.logicalResourceId())
                                        && "UPDATE_COMPLETE".equals(event.resourceStatusAsString())),
                        "the alias reached UPDATE_COMPLETE before the rollback");
                assertRoutedTo(sfn, alias, out.get("VersionA"));
                assertEquals("before", sfn.describeStateMachineAlias(request -> request.stateMachineAliasArn(alias))
                        .description());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void allAtOnceWithAlarmsSaysItsAlarmsWereNotEvaluated() {
        String stack = "cfn-alias-alarms-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            try {
                CfnStackWaits.createStack(cfn, stack,
                        template("\"DeploymentPreference\":" + preference("ALL_AT_ONCE", "VersionA")), "CREATE_COMPLETE");
                assertTrue(aliasReasons(cfn, stack).stream().anyMatch(reason -> reason.startsWith("ALL_AT_ONCE")
                        && reason.contains("Alarms not evaluated")), aliasReasons(cfn, stack).toString());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            String bare = "cfn-alias-noalarms-" + UUID.randomUUID();
            try {
                CfnStackWaits.createStack(cfn, bare, template("\"DeploymentPreference\":{\"StateMachineVersionArn\":"
                        + "{\"Ref\":\"VersionA\"},\"Type\":\"ALL_AT_ONCE\"}"), "CREATE_COMPLETE");
                assertTrue(aliasReasons(cfn, bare).stream().noneMatch(reason -> reason.contains("not evaluated")),
                        "ALL_AT_ONCE without Alarms is exact and says nothing: " + aliasReasons(cfn, bare));
            } finally {
                CfnStackWaits.deleteStack(cfn, bare);
            }
        }
    }

    @Test
    void aPreferenceTogetherWithARoutingConfigurationIsRefused() {
        String stack = "cfn-alias-both-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            try {
                CfnStackWaits.createStack(cfn, stack, template(
                        "\"RoutingConfiguration\":[{\"StateMachineVersionArn\":{\"Ref\":\"VersionA\"},\"Weight\":100}],"
                                + "\"DeploymentPreference\":" + preference("ALL_AT_ONCE", "VersionA")), "ROLLBACK_COMPLETE");
                assertTrue(aliasFailure(cfn, stack).contains("mutually exclusive"), aliasFailure(cfn, stack));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void anIncompletePreferenceIsRefusedWithItsReason() {
        Map<String, String> broken = new LinkedHashMap<>();
        broken.put("{\"Type\":\"ALL_AT_ONCE\"}",
                "#/DeploymentPreference: required key [StateMachineVersionArn] not found");
        broken.put("{\"StateMachineVersionArn\":{\"Ref\":\"VersionA\"},\"Type\":\"WOBBLY\"}",
                "#/DeploymentPreference/Type: failed validation constraint for keyword [enum]");
        broken.put("{\"StateMachineVersionArn\":{\"Ref\":\"VersionA\"},\"Type\":\"LINEAR\","
                + "\"Percentage\":20,\"Interval\":2101}",
                "#/DeploymentPreference/Interval: failed validation constraint for keyword [maximum]");
        broken.put("{\"StateMachineVersionArn\":{\"Ref\":\"VersionA\"},\"Type\":\"CANARY\","
                + "\"Percentage\":100,\"Interval\":5}",
                "#/DeploymentPreference/Percentage: failed validation constraint for keyword [maximum]");
        String version = "{\"StateMachineVersionArn\":{\"Ref\":\"VersionA\"},\"Type\":\"ALL_AT_ONCE\",\"Alarms\":";
        broken.put(version + "[]}", "#/DeploymentPreference/Alarms: expected minimum item count: 1, found: 0");
        broken.put(version + "[\"same\",\"same\"]}",
                "#/DeploymentPreference/Alarms: array items are not unique");
        broken.put(version + "[\"\"]}", "#/DeploymentPreference/Alarms/0: expected minLength: 1, actual: 0");
        broken.put(version + "[\"" + "x".repeat(257) + "\"]}",
                "#/DeploymentPreference/Alarms/0: expected maxLength: 256, actual: 257");
        for (Map.Entry<String, String> entry : broken.entrySet()) {
            String stack = "cfn-alias-bad-" + UUID.randomUUID();
            try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2)) {
                try {
                    CfnStackWaits.createStack(cfn, stack, template("\"DeploymentPreference\":" + entry.getKey()),
                            "ROLLBACK_COMPLETE");
                    assertTrue(aliasFailure(cfn, stack).contains(entry.getValue()),
                            entry.getKey() + " -> " + aliasFailure(cfn, stack));
                } finally {
                    CfnStackWaits.deleteStack(cfn, stack);
                }
            }
        }
    }
}
