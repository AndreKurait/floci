package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack's AgentCore browsers, browser profiles and code interpreters are real, and asked for as the API asks. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAgentCoreToolIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String BROWSER = "AWS::BedrockAgentCore::BrowserCustom";
    private static final String PROFILE = "AWS::BedrockAgentCore::BrowserProfile";
    private static final String INTERPRETER = "AWS::BedrockAgentCore::CodeInterpreterCustom";

    @Test
    void aBrowserHasTheTemplatesSettingsAndTakesItsTagsInPlace() {
        String create = allow("bedrock-agentcore:CreateBrowser");
        String tag = allow("bedrock-agentcore:TagResource");
        String role = "arn:aws:iam::" + account + ":role/web";
        String pass = statement("Allow", "iam:PassRole", role);
        assertCreateRefused(caller(STACKS_ONLY, tag, pass), browser("one", "old", ""),
                "bedrock-agentcore:CreateBrowser", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, create, pass), browser("one", "old", ""),
                "bedrock-agentcore:TagResource", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, create, tag), browser("one", "old", ""), "iam:PassRole", role);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, create, tag, pass), browser("one", "old", ""), "CREATE_COMPLETE");

        String id = only("browsers", "browserSummaries.browserId");
        String arn = "arn:aws:bedrock-agentcore:us-east-1:" + account + ":browser-custom/" + id;
        read("browsers/" + id)
                .body("name", equalTo("one"))
                .body("networkConfiguration.vpcConfig.subnets[0]", equalTo("subnet-0123456789abcdef0"))
                .body("recording.enabled", equalTo(true))
                .body("recording.s3Location.prefix", equalTo("kept/"))
                .body("browserSigning.enabled", equalTo(true))
                .body("certificates[0].location.secretsManager.secretArn", containsString(":secret:root-ca"))
                .body("enterprisePolicies[0].location.s3.bucket", equalTo("policies"))
                .body("enterprisePolicies[0].type", equalTo("MANAGED"))
                .body("executionRoleArn", equalTo(role));

        Map<String, String> other =
                caller(STACKS_ONLY, statement("Allow", "bedrock-agentcore:TagResource", arn + "x"), pass);
        deploy("UpdateStack", other, browser("one", "new", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: bedrock-agentcore:TagResource"));
        deploy("UpdateStack", root, browser("one", "new", failingResourceAfter("Resource")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertTags("Resource", arn, Map.of("stage", "old"));
        // The handler's update may pass the role too, as AWS's schema lists it.
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "bedrock-agentcore:TagResource", arn), pass),
                browser("one", "new", ""), "UPDATE_COMPLETE");
        assertTags("Resource", arn, Map.of("stage", "new"));

        deploy("UpdateStack", root, browser("two", "new", ""), "UPDATE_COMPLETE");
        String replacement = only("browsers", "browserSummaries.browserId");
        read("browsers/" + replacement).body("name", equalTo("two"));

        cfn("DeleteStack", caller(STACKS_ONLY)).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        deleteStack(caller(STACKS_ONLY, statement("Allow", "bedrock-agentcore:DeleteBrowser",
                arn.replace(id, replacement))));
        list("browsers").body("browserSummaries", hasSize(0));
    }

    @Test
    void aProfileAndAnInterpreterFollowTheirStack() {
        String template = """
                {"Resources": {
                  "Profile": {"Type": "%s", "Properties": {"Name": "kept", "Description": "sessions"}},
                  "Interpreter": {"Type": "%s", "Properties": {"Name": "calc",
                    "NetworkConfiguration": {"NetworkMode": "SANDBOX"}, "Tags": {"stage": "one"}}}},
                 "Outputs": {
                  "Profile": {"Value": {"Fn::Join": [" ", [{"Ref": "Profile"},
                    {"Fn::GetAtt": ["Profile", "ProfileArn"]}, {"Fn::GetAtt": ["Profile", "Status"]}]]}},
                  "Interpreter": {"Value": {"Fn::Join": [" ", [{"Ref": "Interpreter"},
                    {"Fn::GetAtt": ["Interpreter", "CodeInterpreterArn"]}]]}}}}
                """.formatted(PROFILE, INTERPRETER);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String prefix = "arn:aws:bedrock-agentcore:us-east-1:" + account;
        String profile = only("browser-profiles", "profileSummaries.profileId");
        String interpreter = only("code-interpreters", "codeInterpreterSummaries.codeInterpreterId");
        String interpreterArn = prefix + ":code-interpreter-custom/" + interpreter;
        cfn("DescribeStacks", root).when().post("/").then().statusCode(200)
                .body(containsString(">" + profile + " " + prefix + ":browser-profile/" + profile + " READY<"))
                .body(containsString(">" + interpreter + " " + interpreterArn + "<"));
        read("browser-profiles/" + profile).body("description", equalTo("sessions"));
        read("code-interpreters/" + interpreter).body("networkConfiguration.networkMode", equalTo("SANDBOX"));
        assertTags("Interpreter", interpreterArn, Map.of("stage", "one"));

        deleteStack(root);
        list("browser-profiles").body("profileSummaries", hasSize(0));
        list("code-interpreters").body("codeInterpreterSummaries", hasSize(0));
    }

    @Test
    void aBrowserOfTheNameIsNotTakenOver() {
        given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .contentType("application/json")
                .body("{\"name\": \"one\", \"networkConfiguration\": {\"networkMode\": \"PUBLIC\"}}")
                .put("/browsers").then().statusCode(202);
        deploy("CreateStack", root, browser("one", "old", ""), "ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("already exists"));
        read("browsers/" + only("browsers", "browserSummaries.browserId"))
                .body("networkConfiguration.networkMode", equalTo("PUBLIC"));
    }

    private String browser(String name, String stage, String more) {
        String template = resource(BROWSER, """
                "Name": "%s", "ExecutionRoleArn": "arn:aws:iam::%s:role/web",
                "NetworkConfiguration": {"NetworkMode": "VPC", "VpcConfig": {
                  "SecurityGroups": ["sg-0123456789abcdef0"], "Subnets": ["subnet-0123456789abcdef0"]}},
                "RecordingConfig": {"Enabled": true, "S3Location": {"Bucket": "recordings", "Prefix": "kept/"}},
                "BrowserSigning": {"Enabled": true},
                "Certificates": [{"CertificateLocation": {
                  "SecretArn": "arn:aws:secretsmanager:us-east-1:%s:secret:root-ca"}}],
                "EnterprisePolicies": [{"Location": {"Bucket": "policies", "Prefix": "all.json"}, "Type": "MANAGED"}],
                "Tags": {"stage": "%s"}""".formatted(name, account, account, stage));
        return template.substring(0, template.length() - 2) + more + "}}";
    }

    private ValidatableResponse read(String path) {
        return given().port(port()).header("Authorization", auth(account, "bedrock-agentcore")).get("/" + path)
                .then().statusCode(200);
    }

    private ValidatableResponse list(String kind) {
        return given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .contentType("application/json").queryParam("type", "CUSTOM").post("/" + kind)
                .then().statusCode(200);
    }

    private String only(String kind, String member) {
        return list(kind).body(member, hasSize(1)).extract().path(member + "[0]");
    }

    private void assertTags(String logicalId, String arn, Map<String, String> expected) {
        assertEquals(expected, StackTags.besideOwn(stack, logicalId, given().port(port())
                .header("Authorization", auth(account, "bedrock-agentcore")).get("/tags/{arn}", arn)
                .then().statusCode(200).extract().path("tags")));
    }
}
