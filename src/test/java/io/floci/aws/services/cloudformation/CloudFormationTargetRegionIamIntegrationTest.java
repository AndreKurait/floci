package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * {@code cloudformation:TargetRegion} is the Regions a request for instances of a stack set names, whether its caller
 * or a stack sends it, and {@code cloudformation:ImportResourceTypes} the types of the resources a change set imports.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationTargetRegionIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ALL = statement("Allow", "*", "*");
    private static final String CREATE = "cloudformation:CreateStackInstances";
    private static final String DELETE = "cloudformation:DeleteStackInstances";
    private static final String UPDATE = "cloudformation:UpdateStackSet";
    private static final String OVERRIDE = "cloudformation:UpdateStackInstances";
    private static final String EAST = "us-east-1";
    private static final String WEST = "eu-west-1";
    private static final String TEMPLATE = "{\"Resources\":{\"Made\":{\"Type\":\"AWS::SQS::Queue\"}}}";

    private final String set = "set-" + suffix;

    @BeforeEach
    void createExecutionRole() {
        EnforcementFixtures.createRole(cleanup, port(), account, "/", "AWSCloudFormationStackSetExecutionRole",
                policyOf(ALL));
    }

    @Test
    void instancesAreChangedOnlyInTheRegionsThePolicyNames() {
        CfnRequests.cfn("CreateStackSet", null).headers(root).formParam("StackSetName", set)
                .formParam("TemplateBody", TEMPLATE).post("/").then().statusCode(200);
        Map<String, String> caller = caller(
                "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + CREATE + "\",\"" + UPDATE + "\",\""
                        + OVERRIDE + "\"]}",
                inRegion("Allow", "ForAllValues:StringEquals", CREATE, EAST),
                inRegion("Allow", "ForAnyValue:StringEquals", UPDATE, EAST),
                inRegion("Allow", "ForAllValues:StringEquals", OVERRIDE, EAST),
                inRegion("Deny", "ForAnyValue:StringEquals", DELETE, WEST));

        assertDenied(instances("CreateStackInstances", caller, WEST), CREATE);
        assertDenied(instances("CreateStackInstances", caller, EAST, WEST), CREATE);
        instances("CreateStackInstances", caller, EAST).statusCode(200);
        instances("CreateStackInstances", root, WEST).statusCode(200);

        assertDenied(instances("UpdateStackSet", caller, WEST), UPDATE);
        instances("UpdateStackSet", caller, EAST).statusCode(200);
        // One that names no Region updates every instance and gives the key no value.
        assertDenied(CfnRequests.cfn("UpdateStackSet", null).headers(caller).formParam("StackSetName", set)
                .formParam("TemplateBody", TEMPLATE).post("/").then(), UPDATE);

        assertDenied(instances("UpdateStackInstances", caller, WEST), OVERRIDE);
        assertDenied(instances("UpdateStackInstances", caller, EAST, WEST), OVERRIDE);
        instances("UpdateStackInstances", caller, EAST).statusCode(200);

        assertDenied(instances("DeleteStackInstances", caller, WEST), DELETE);
        assertDenied(instances("DeleteStackInstances", caller, EAST, WEST), DELETE);
        instances("DeleteStackInstances", caller, EAST).statusCode(200);
        instances("DeleteStackInstances", root, WEST).statusCode(200);
        CfnRequests.cfn("DeleteStackSet", null).headers(root).formParam("StackSetName", set).post("/").then()
                .statusCode(200);
    }

    @Test
    void aStackMakesInstancesOnlyInTheRegionsThePolicyNames() {
        Map<String, String> caller = caller(
                "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + CREATE + "\"]}",
                inRegion("Allow", "ForAllValues:StringEquals", CREATE, EAST));

        assertCreateRefused(caller, stackSet(EAST, WEST), CREATE, "stackset/" + set);
        deleteStack(root);
        deploy("CreateStack", caller, stackSet(EAST), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, stackSet(EAST, WEST), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + CREATE));
        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                inRegion("Deny", "ForAnyValue:StringEquals", DELETE, WEST)), stackSet(EAST, WEST), DELETE);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aStackOverridesParametersOnlyInTheRegionsThePolicyNames() {
        Map<String, String> caller = caller(ALL, inRegion("Deny", "ForAnyValue:StringEquals", OVERRIDE, WEST));
        deploy("CreateStack", root, delaying(1, 1), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, delaying(2, 2), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + OVERRIDE));
        deploy("UpdateStack", caller, delaying(2, 1), "UPDATE_COMPLETE");

        deleteStack(root);
    }

    @Test
    void aStackDropsInstancesOnlyInTheRegionsThePolicyNames() {
        Map<String, String> caller = caller(ALL, inRegion("Deny", "ForAnyValue:StringEquals", DELETE, WEST));
        deploy("CreateStack", root, stackSet(EAST, WEST), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, stackSet(EAST), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + DELETE));
        cfn("DeleteStack", caller).post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DELETE));

        deleteStack(root);
    }

    @Test
    void aChangeSetImportsOnlyResourcesOfTheTypesThePolicyNames() {
        String action = "cloudformation:CreateChangeSet";
        String rule = "AWS::EC2::SecurityGroupIngress";
        Map<String, String> denied = caller(ALL, onImport("Deny", "StringLike", action, "AWS::SQS::*"));
        Map<String, String> allowed = caller(onImport("Allow", "StringEquals", action, rule));

        for (Map<String, String> caller : List.of(denied, allowed)) {
            assertDenied(importing(caller, "AWS::SQS::Queue"), action);
            assertDenied(importing(caller, rule, "AWS::SQS::Queue"), action);
            importing(caller, rule).body(not(containsString("is not authorized to perform")));
        }
        assertDenied(importing(allowed), action);
    }

    private ValidatableResponse importing(Map<String, String> caller, String... types) {
        Map<String, String> resources = IntStream.range(0, types.length).boxed().flatMap(index -> Stream.of(
                Map.entry("ResourcesToImport.member." + (index + 1) + ".ResourceType", types[index]),
                Map.entry("ResourcesToImport.member." + (index + 1) + ".LogicalResourceId", "Made" + index)))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return cfn("CreateChangeSet", caller).formParam("ChangeSetName", "import").formParam("ChangeSetType", "IMPORT")
                .formParam("TemplateBody", TEMPLATE).formParams(resources).post("/").then();
    }

    private ValidatableResponse instances(String action, Map<String, String> caller, String... regions) {
        Map<String, String> named = IntStream.range(0, regions.length).boxed()
                .collect(Collectors.toMap(index -> "Regions.member." + (index + 1), index -> regions[index]));
        return CfnRequests.cfn(action, null).headers(caller).formParam("StackSetName", set)
                .formParam("Accounts.member.1", account).formParams(named)
                .formParam("RetainStacks", "false").formParam("TemplateBody", TEMPLATE).post("/").then();
    }

    private String stackSet(String... regions) {
        return resource("AWS::CloudFormation::StackSet", """
                "StackSetName": "%s", "PermissionModel": "SELF_MANAGED", "TemplateBody": "%s",
                "StackInstancesGroup": [{"DeploymentTargets": {"Accounts": ["%s"]}, "Regions": ["%s"]}]"""
                .formatted(set, TEMPLATE.replace("\"", "\\\""), account, String.join("\", \"", regions)));
    }

    /** A stack set whose instances' queues have delays of their own. */
    private String delaying(int east, int west) {
        String template = """
                {"Parameters":{"Delay":{"Type":"Number"}},"Resources":{"Made":{"Type":"AWS::SQS::Queue",
                 "Properties":{"DelaySeconds":{"Ref":"Delay"}}}}}""";
        return resource("AWS::CloudFormation::StackSet", """
                "StackSetName": "%s", "PermissionModel": "SELF_MANAGED", "TemplateBody": "%s",
                "Parameters": [{"ParameterKey": "Delay", "ParameterValue": "0"}],
                "StackInstancesGroup": [%s, %s]""".formatted(set, template.replace("\"", "\\\"").replace("\n", " "),
                delayed(EAST, east), delayed(WEST, west)));
    }

    private String delayed(String region, int seconds) {
        return """
                {"DeploymentTargets": {"Accounts": ["%s"]}, "Regions": ["%s"],
                 "ParameterOverrides": [{"ParameterKey": "Delay", "ParameterValue": "%d"}]}"""
                .formatted(account, region, seconds);
    }

    private static void assertDenied(ValidatableResponse response, String action) {
        response.statusCode(403).body(containsString("is not authorized to perform: " + action));
    }

    private static String inRegion(String effect, String operator, String action, String region) {
        return on(effect, operator, action, "cloudformation:TargetRegion", region);
    }

    private static String onImport(String effect, String operator, String action, String type) {
        return on(effect, operator, action, "cloudformation:ImportResourceTypes", type);
    }

    private static String on(String effect, String operator, String action, String key, String value) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"*","Condition":{"%s":{"%s":"%s"}}}"""
                .formatted(effect, action, operator, key, value);
    }
}
