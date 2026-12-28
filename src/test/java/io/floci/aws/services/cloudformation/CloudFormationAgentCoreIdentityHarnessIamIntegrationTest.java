package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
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

/** A stack's AgentCore credential providers and harness are real, and asked for as the API asks. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAgentCoreIdentityHarnessIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String KEY = "ApiKeyCredentialProvider";
    private static final String LOGIN = "Oauth2CredentialProvider";
    private static final String TAGS = "TagResource";

    private static final String[] OLD = {"""
            "ApiKeySecretSource": "EXTERNAL", "ApiKeySecretConfig": {"SecretId": "crm", "JsonKey": "old"},
            "Tags": [{"Key": "stage", "Value": "old"}]""", """
            "Oauth2ProviderConfigInput": {"CustomOauth2ProviderConfig": {"ClientId": "old", "ClientSecret": "s3cret",
              "OauthDiscovery": {"DiscoveryUrl": "https://idp.example.com/.well-known/openid-configuration"}}}""", """
            "Model": {"BedrockModelConfig": {"ModelId": "old", "AdditionalParams": {"TopLevel": 1}}},
            "SystemPrompt": [{"Text": "Be brief."}], "EnvironmentVariables": {"STAGE": "old"},
            "Memory": {"AgentCoreMemoryConfiguration": {"RetrievalConfig": {"/Users": {"TopK": 3}},
              "Arn": "arn:aws:bedrock-agentcore:us-east-1:123456789012:memory/chats-0123456789"}},
            "Hooks": [{"BeforeInvocation": {"Name": "check", "Target": {"Lambda": {
              "Arn": "arn:aws:lambda:us-east-1:123456789012:function:check"}}}}]"""};
    private static final String[] NEW = {"""
            "ApiKeySecretSource": "EXTERNAL", "ApiKeySecretConfig": {"SecretId": "crm", "JsonKey": "new"},
            "Tags": [{"Key": "stage", "Value": "new"}]""", """
            "Oauth2ProviderConfigInput": {"CustomOauth2ProviderConfig": {"ClientId": "new", "ClientSecret": "s3cret",
              "OauthDiscovery": {"DiscoveryUrl": "https://idp.example.com/.well-known/openid-configuration"}}},
            "Tags": [{"Key": "stage", "Value": "new"}]""", """
            "Model": {"BedrockModelConfig": {"ModelId": "new"}}, "MaxIterations": 5"""};

    private final String role = "arn:aws:iam::" + account + ":role/agent";
    private final String pass = statement("Allow", "iam:PassRole", role);
    private final String agentCore = "arn:aws:bedrock-agentcore:us-east-1:" + account + ":";
    private final String key = agentCore + "token-vault/default/apikeycredentialprovider/crm";
    private final String login = agentCore + "token-vault/default/oauth2credentialprovider/idp";
    private final String vault = agentCore + "token-vault/default";

    @Test
    void theProvidersAndTheHarnessFollowTheTemplate() {
        String[] deletes = {"Delete" + KEY, "Delete" + LOGIN, "DeleteHarness"};
        String[] creates = {"Create" + KEY, "Create" + LOGIN, "CreateHarness", TAGS, deletes[0], deletes[1]};
        assertCreateRefused(caller(STACKS_ONLY, on("*", creates)), template(OLD, ""), "iam:PassRole", role);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, pass, on("*", creates),
                        "{\"Effect\": \"Deny\", \"Action\": \"*\", \"Resource\": \"" + key + "\"}"), template(OLD, ""),
                "bedrock-agentcore:Create" + KEY, key);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, pass, on("*", creates)), template(OLD, ""), "CREATE_COMPLETE");
        String id = get("harnesses").body("harnesses", hasSize(1)).extract().path("harnesses[0].harnessId");
        String arn = agentCore + "harness/" + id;
        cfn("DescribeStacks", root).when().post("/").then().statusCode(200)
                .body(containsString(">" + key.replace("bedrock-agentcore", "acps") + " crm old<"))
                .body(containsString(">" + login.replace("bedrock-agentcore", "acps") + " READY<"))
                .body(containsString(">" + arn + " " + id + " READY 1 harness_helper<"));
        assertOld(id, "1");

        deploy("UpdateStack", root, template(NEW, failingResourceAfter("Helper")), "UPDATE_ROLLBACK_COMPLETE");
        assertOld(id, "3");
        assertTags("Key", key, Map.of("stage", "old"));
        assertTags("Login", login, Map.of());
        deploy("UpdateStack", updater(key + "x", login + "x", arn), template(NEW, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: bedrock-agentcore:Update"));
        deploy("UpdateStack", updater(key, login, arn), template(NEW, ""), "UPDATE_COMPLETE");
        identity("Get" + KEY, "crm").body("apiKeySecretJsonKey", equalTo("new"));
        identity("Get" + LOGIN, "idp")
                .body("oauth2ProviderConfigOutput.customOauth2ProviderConfig.clientId", equalTo("new"));
        assertTags("Key", key, Map.of("stage", "new"));
        assertTags("Login", login, Map.of("stage", "new"));
        get("harnesses/" + id)
                .body("harness.model.bedrockModelConfig.modelId", equalTo("new"))
                .body("harness.maxIterations", equalTo(5))
                .body("harness.systemPrompt[0].text", equalTo("Be brief."));

        cfn("DeleteStack", caller(STACKS_ONLY, on(vault, deletes), on(key + "x", deletes), on(login + "x", deletes),
                on(arn + "x", deletes))).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        deleteStack(caller(STACKS_ONLY, on(vault, deletes), on(key, deletes), on(login, deletes), on(arn, deletes)));
        get("harnesses").body("harnesses", hasSize(0));
        agentCore().body("{\"name\": \"crm\"}").post("/identities/Get" + KEY).then().statusCode(404);
        agentCore().body("{\"name\": \"idp\"}").post("/identities/Get" + LOGIN).then().statusCode(404);
    }

    /** Tags are changed on the ARN of bedrock-agentcore, though the stack knows a provider by one of acps. */
    @Test
    void aProviderIsTaggedOnlyByWhoMayTagIt() {
        deploy("CreateStack", root, template(OLD, ""), "CREATE_COMPLETE");
        String retagged = template(OLD, "").replace("\"Value\": \"old\"", "\"Value\": \"new\"");

        deploy("UpdateStack", caller(STACKS_ONLY, on(key + "x", TAGS), on(login, TAGS)), retagged,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: bedrock-agentcore:TagResource on resource: " + key));
        assertTags("Key", key, Map.of("stage", "old"));
        deploy("UpdateStack", caller(STACKS_ONLY, on(key, TAGS)), retagged, "UPDATE_COMPLETE");
        assertTags("Key", key, Map.of("stage", "new"));
    }

    @Test
    void aProviderOfTheNameIsNotTakenOver() {
        agentCore().body("{\"name\": \"crm\", \"apiKey\": \"mine\"}").post("/identities/Create" + KEY)
                .then().statusCode(201);
        deploy("CreateStack", root, template(OLD, ""), "ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("already exists"));
        identity("Get" + KEY, "crm").body("apiKeySecretSource", equalTo("MANAGED"));
    }

    private Map<String, String> updater(String keyArn, String loginArn, String harnessArn) {
        return caller(STACKS_ONLY, pass, on(vault, "Update" + KEY, "Update" + LOGIN),
                on(keyArn, "Update" + KEY, TAGS), on(loginArn, "Update" + LOGIN, TAGS),
                on(harnessArn, "UpdateHarness"));
    }

    private void assertOld(String id, String version) {
        identity("Get" + KEY, "crm")
                .body("apiKeySecretArn.secretArn", equalTo("crm"))
                .body("apiKeySecretJsonKey", equalTo("old"));
        identity("Get" + LOGIN, "idp")
                .body("oauth2ProviderConfigOutput.customOauth2ProviderConfig.clientId", equalTo("old"));
        get("harnesses/" + id)
                .body("harness.harnessVersion", equalTo(version))
                .body("harness.executionRoleArn", equalTo(role))
                .body("harness.model.bedrockModelConfig.modelId", equalTo("old"))
                .body("harness.model.bedrockModelConfig.additionalParams.TopLevel", equalTo(1))
                .body("harness.environmentVariables.STAGE", equalTo("old"))
                .body("harness.memory.agentCoreMemoryConfiguration.retrievalConfig.'/Users'.topK", equalTo(3))
                .body("harness.hooks[0].beforeInvocation.target.lambda.arn", containsString(":function:check"));
    }

    private void assertTags(String logicalId, String arn, Map<String, String> tags) {
        assertEquals(tags, StackTags.besideOwn(stack, logicalId,
                agentCore().get("/tags/{arn}", arn).then().statusCode(200).extract().path("tags")));
    }

    private String template(String[] properties, String more) {
        return """
                {"Resources": {
                  "Key": {"Type": "AWS::BedrockAgentCore::ApiKeyCredentialProvider", "Properties": {"Name": "crm", %s}},
                  "Login": {"Type": "AWS::BedrockAgentCore::OAuth2CredentialProvider", "Properties": {"Name": "idp",
                    "CredentialProviderVendor": "CustomOauth2", %s}},
                  "Helper": {"Type": "AWS::BedrockAgentCore::Harness", "DependsOn": ["Key", "Login"], "Properties": {
                    "HarnessName": "helper", "ExecutionRoleArn": "%s", %s}}%s},
                 "Outputs": {
                  "Key": {"Value": {"Fn::Join": [" ", [{"Ref": "Key"},
                    {"Fn::GetAtt": ["Key", "ApiKeySecretArn.SecretArn"]},
                    {"Fn::GetAtt": ["Key", "ApiKeySecretJsonKey"]}]]}},
                  "Login": {"Value": {"Fn::Join": [" ", [{"Ref": "Login"}, {"Fn::GetAtt": ["Login", "Status"]}]]}},
                  "Helper": {"Value": {"Fn::Join": [" ", [{"Ref": "Helper"}, {"Fn::GetAtt": ["Helper", "HarnessId"]},
                    {"Fn::GetAtt": ["Helper", "Status"]}, {"Fn::GetAtt": ["Helper", "Version"]},
                    {"Fn::GetAtt": ["Helper", "Environment.AgentCoreRuntimeEnvironment.AgentRuntimeName"]}]]}}}}
                """.formatted(properties[0], properties[1], role, properties[2], more);
    }

    private static String on(String resource, String... operations) {
        return "{\"Effect\": \"Allow\", \"Action\": [\"bedrock-agentcore:"
                + String.join("\", \"bedrock-agentcore:", operations) + "\"], \"Resource\": \"" + resource + "\"}";
    }

    private ValidatableResponse get(String path) {
        return agentCore().get("/" + path).then().statusCode(200);
    }

    private ValidatableResponse identity(String operation, String name) {
        return agentCore().body("{\"name\": \"" + name + "\"}").post("/identities/" + operation).then()
                .statusCode(200);
    }

    private RequestSpecification agentCore() {
        return given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .contentType("application/json");
    }
}
