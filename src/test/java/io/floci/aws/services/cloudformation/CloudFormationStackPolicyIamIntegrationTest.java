package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * "To add a policy to an existing stack, you must have permission to the CloudFormation SetStackPolicy action"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/protect-stack-resources.html).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationStackPolicyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String POLICY = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"Update:*\","
            + "\"Principal\":\"*\",\"Resource\":\"*\"}]}";
    private static final String STORED = "GetStackPolicyResponse.GetStackPolicyResult.StackPolicyBody";
    private static final String UPDATES = allow("cloudformation:CreateStack", "cloudformation:UpdateStack", "ssm:*");

    @ParameterizedTest
    @ValueSource(strings = {"StackPolicyBody", "StackPolicyURL", "StackPolicyDuringUpdateBody",
            "StackPolicyDuringUpdateURL"})
    void anUpdateThatGivesAPolicyNeedsTheActionThatSetsOne(String member) {
        deploy("CreateStack", root, parameter("v1"), "CREATE_COMPLETE");
        String value = member.endsWith("URL") ? "https://s3.us-east-1.amazonaws.com/" + stack + "/policy.json" : POLICY;

        update(caller(UPDATES), "v2", member, value).statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                .body("ErrorResponse.Error.Message", containsString("cloudformation:SetStackPolicy on resource: "
                        + "arn:aws:cloudformation:us-east-1:" + account + ":stack/" + stack + "/"));
        cfn("DescribeStacks", root).when().post("/").then().statusCode(200)
                .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        update(caller(UPDATES, allow("cloudformation:SetStackPolicy")), "v2", member, value)
                .body("ErrorResponse.Error.Code", not(equalTo("AccessDenied")));
        CfnStackWaits.awaitTerminal(stack, root.get("Authorization"));
    }

    @Test
    void theActionIsNeededOnTheStackItself() {
        deploy("CreateStack", root, parameter("v1"), "CREATE_COMPLETE");
        String stacks = "arn:aws:cloudformation:us-east-1:" + account + ":stack/";

        update(caller(UPDATES, statement("Allow", "cloudformation:SetStackPolicy", stacks + "other/*")), "v2",
                "StackPolicyBody", POLICY).statusCode(403);
        assertStored(null);

        update(caller(UPDATES, statement("Allow", "cloudformation:SetStackPolicy", stacks + stack + "/*")), "v2",
                "StackPolicyBody", POLICY).statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", root.get("Authorization"));
        assertStored(POLICY);
    }

    /** The page speaks of a stack that is there, and the reference lists no such action for CreateStack. */
    @Test
    void aStackIsCreatedWithAPolicyAndUpdatedWithoutOneByWhoMaySetNone() {
        Map<String, String> caller = caller(UPDATES);
        cfn("CreateStack", caller).formParam("TemplateBody", parameter("v1")).formParam("StackPolicyBody", POLICY)
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> cfn("DeleteStack", root).when().post("/"));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", root.get("Authorization"));

        deploy("UpdateStack", caller, parameter("v2"), "UPDATE_COMPLETE");
        assertStored(POLICY);
    }

    private ValidatableResponse update(Map<String, String> caller, String value, String member, String policy) {
        return cfn("UpdateStack", caller).formParam("TemplateBody", parameter(value)).formParam(member, policy)
                .when().post("/").then();
    }

    private void assertStored(String policy) {
        cfn("GetStackPolicy", root).when().post("/").then().statusCode(200)
                .body(STORED, policy == null ? not(containsString("Statement")) : equalTo(policy));
    }

    private static String parameter(String value) {
        return resource("AWS::SSM::Parameter", "\"Type\":\"String\",\"Value\":\"" + value + "\"");
    }
}
