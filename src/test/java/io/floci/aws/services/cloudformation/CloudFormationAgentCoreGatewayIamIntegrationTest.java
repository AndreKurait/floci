package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack's AgentCore gateway, target and rule are real, and asked for as the API asks. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAgentCoreGatewayIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String[] CREATES =
            {"CreateGateway", "TagResource", "CreateGatewayTarget", "CreateGatewayRule"};
    private static final String[] UPDATES =
            {"UpdateGateway", "TagResource", "UpdateGatewayTarget", "UpdateGatewayRule"};
    private static final String[] DELETES = {"DeleteGateway", "DeleteGatewayTarget", "DeleteGatewayRule"};

    private static final String[] OLD = {"""
            "Description": "first", "AuthorizerType": "CUSTOM_JWT", "Tags": {"stage": "old"},
            "AuthorizerConfiguration": {"CustomJWTAuthorizer": {"AdvertisedScopeMapping": {"Read": "api/read"},
              "DiscoveryUrl": "https://idp.example.com/.well-known/openid-configuration",
              "AllowedClients": ["web"]}}""", """
            "Name": "weather", "CredentialProviderConfigurations": [{"CredentialProviderType": "GATEWAY_IAM_ROLE"}],
            "TargetConfiguration": {"Mcp": {"Lambda": {
              "LambdaArn": "arn:aws:lambda:us-east-1:123456789012:function:weather", "ToolSchema": {"InlinePayload": [
                {"Name": "weather", "Description": "by city", "InputSchema": {"Type": "object",
                  "Properties": {"City": {"Type": "string"}}}}]}}}}""", """
            "Priority": 10, "Conditions": [{"MatchPaths": {"AnyOf": ["/weather/*"]}}],
            "Actions": [{"RouteToTarget": {"StaticRoute": {"TargetName": "weather"}}}]"""};
    private static final String[] NEW = {"""
            "AuthorizerType": "NONE", "Tags": {"stage": "new"}, "WafConfiguration": {"FailureMode": "FAIL_OPEN"}""", """
            "Name": "web", "Description": "added", "TargetConfiguration": {"Http": {"AgentcoreRuntime": {
              "Arn": "arn:aws:bedrock-agentcore:us-east-1:123456789012:runtime/web-0123456789",
              "Qualifier": "DEFAULT"}}}""", """
            "Priority": 20, "Description": "added",
            "Actions": [{"RouteToTarget": {"StaticRoute": {"TargetName": "web"}}}]"""};

    private final String role = "arn:aws:iam::" + account + ":role/gateway";
    private final String pass = statement("Allow", "iam:PassRole", role);

    @Test
    void aGatewayItsTargetAndItsRuleFollowTheTemplate() {
        assertCreateRefused(caller(STACKS_ONLY, onAll(CREATES)), template(OLD, ""), "iam:PassRole", role);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, pass, onAll("CreateGateway", "TagResource", "DeleteGateway")),
                template(OLD, ""), "bedrock-agentcore:CreateGatewayTarget", ":gateway/");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, pass, onAll(CREATES)), template(OLD, ""), "CREATE_COMPLETE");
        String gateway = get("gateways/").body("items", hasSize(1)).extract().path("items[0].gatewayId");
        String arn = "arn:aws:bedrock-agentcore:us-east-1:" + account + ":gateway/" + gateway;
        String target = get("gateways/" + gateway + "/targets/").extract().path("items[0].targetId");
        String rule = get("gateways/" + gateway + "/rules").extract().path("gatewayRules[0].ruleId");
        cfn("DescribeStacks", root).when().post("/").then().statusCode(200)
                .body(containsString(">" + gateway + " " + arn + " READY<"))
                .body(containsString(">" + gateway + "|" + target + " MCP " + target + "<"))
                .body(containsString(">" + gateway + "|" + rule + " " + rule + "<"));
        assertOld(gateway, target, rule);

        deploy("UpdateStack", root, template(NEW, failingResourceAfter("Rule")), "UPDATE_ROLLBACK_COMPLETE");
        assertOld(gateway, target, rule);
        Map<String, String> elsewhere = caller(STACKS_ONLY, pass, on(arn + "x", UPDATES));
        deploy("UpdateStack", elsewhere, template(NEW, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: bedrock-agentcore:UpdateGateway"));
        deploy("UpdateStack", caller(STACKS_ONLY, pass, on(arn, UPDATES)), template(NEW, ""), "UPDATE_COMPLETE");
        get("gateways/" + gateway + "/")
                .body("authorizerType", equalTo("NONE"))
                .body("wafConfiguration.failureMode", equalTo("FAIL_OPEN"))
                .body("$", not(hasKey("description")))
                .body("$", not(hasKey("authorizerConfiguration")));
        get("gateways/" + gateway + "/targets/" + target + "/")
                .body("name", equalTo("web"))
                .body("protocolType", equalTo("HTTP"))
                .body("targetConfiguration.http.agentcoreRuntime.qualifier", equalTo("DEFAULT"));
        get("gateways/" + gateway + "/rules/" + rule)
                .body("priority", equalTo(20))
                .body("actions[0].routeToTarget.staticRoute.targetName", equalTo("web"));

        cfn("DeleteStack", caller(STACKS_ONLY, on(arn + "x", DELETES))).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        deleteStack(caller(STACKS_ONLY, on(arn, DELETES)));
        get("gateways/").body("items", hasSize(0));
    }

    @Test
    void aGatewayOfTheNameIsNotTakenOver() {
        given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .contentType("application/json")
                .body("{\"name\": \"tools\", \"authorizerType\": \"NONE\", \"roleArn\": \"" + role + "\"}")
                .post("/gateways/").then().statusCode(202);
        deploy("CreateStack", root, template(OLD, ""), "ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("already exists"));
        get("gateways/").body("items", hasSize(1)).body("items[0].authorizerType", equalTo("NONE"));
    }

    // Catches: a stack that gives a gateway a key its role may not use, or whose rollback asks for the key the gateway
    // had, which may be disabled by then.
    @Test
    void aGatewaysKeyIsUsedAsItsRoleAndComesBackUnasked() {
        String key;
        String next;
        try (KmsClient kms = kms()) {
            key = kms.createKey().keyMetadata().arn();
            next = kms.createKey().keyMetadata().arn();
        }
        String using = gatewayRole(statement("Allow",
                List.of("kms:GenerateDataKey", "kms:DescribeKey", "kms:Decrypt", "kms:CreateGrant"), "*"));
        deploy("CreateStack", root, keyed(gatewayRole(), key, ""), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Failed to encrypt data with the Gateway encryption key, "));
        get("gateways/").body("items", hasSize(0));
        deleteStack(root);

        deploy("CreateStack", root, keyed(using, key, ""), "CREATE_COMPLETE");
        String gateway = get("gateways/").extract().path("items[0].gatewayId");
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        deploy("UpdateStack", root, keyed(using, next, failingResourceAfter("Gateway")), "UPDATE_ROLLBACK_COMPLETE");
        get("gateways/" + gateway + "/").body("kmsKeyArn", equalTo(key));
        deploy("UpdateStack", root, keyed(using, next, ""), "UPDATE_COMPLETE");
        get("gateways/" + gateway + "/").body("kmsKeyArn", equalTo(next));
        deleteStack(root);
    }

    private String gatewayRole(String... statements) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/",
                EnforcementFixtures.uniqueName("gateway-key-"), serviceTrust("bedrock-agentcore.amazonaws.com"),
                policyOf(String.join(",", statements)));
    }

    private static String keyed(String role, String key, String more) {
        return """
                {"Resources": {"Gateway": {"Type": "AWS::BedrockAgentCore::Gateway", "Properties": {"Name": "keyed",
                  "AuthorizerType": "NONE", "RoleArn": "%s", "KmsKeyArn": "%s"}}%s}}""".formatted(role, key, more);
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    private void assertOld(String gateway, String target, String rule) {
        get("gateways/" + gateway + "/")
                .body("name", equalTo("tools"))
                .body("description", equalTo("first"))
                .body("authorizerConfiguration.customJWTAuthorizer.advertisedScopeMapping.Read", equalTo("api/read"))
                .body("$", not(hasKey("wafConfiguration")));
        get("gateways/" + gateway + "/targets/" + target + "/")
                .body("name", equalTo("weather"))
                .body("$", not(hasKey("description")))
                .body("targetConfiguration.mcp.lambda.toolSchema.inlinePayload[0].inputSchema.properties.City.type",
                        equalTo("string"))
                .body("credentialProviderConfigurations[0].credentialProviderType", equalTo("GATEWAY_IAM_ROLE"));
        get("gateways/" + gateway + "/rules/" + rule)
                .body("priority", equalTo(10))
                .body("$", not(hasKey("description")))
                .body("conditions[0].matchPaths.anyOf[0]", equalTo("/weather/*"));
        given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .get("/tags/{arn}", "arn:aws:bedrock-agentcore:us-east-1:" + account + ":gateway/" + gateway)
                .then().statusCode(200)
                .body("tags.findAll { !it.key.startsWith('aws:') }", equalTo(Map.of("stage", "old")));
    }

    private String template(String[] properties, String more) {
        return """
                {"Resources": {
                  "Gateway": {"Type": "AWS::BedrockAgentCore::Gateway", "Properties": {"Name": "tools",
                    "RoleArn": "%s", %s}},
                  "Target": {"Type": "AWS::BedrockAgentCore::GatewayTarget", "Properties": {
                    "GatewayIdentifier": {"Ref": "Gateway"}, %s}},
                  "Rule": {"Type": "AWS::BedrockAgentCore::GatewayRule", "DependsOn": "Target", "Properties": {
                    "GatewayIdentifier": {"Ref": "Gateway"}, %s}}%s},
                 "Outputs": {
                  "Gateway": {"Value": {"Fn::Join": [" ", [{"Ref": "Gateway"},
                    {"Fn::GetAtt": ["Gateway", "GatewayArn"]}, {"Fn::GetAtt": ["Gateway", "Status"]}]]}},
                  "Target": {"Value": {"Fn::Join": [" ", [{"Ref": "Target"},
                    {"Fn::GetAtt": ["Target", "ProtocolType"]}, {"Fn::GetAtt": ["Target", "TargetId"]}]]}},
                  "Rule": {"Value": {"Fn::Join": [" ", [{"Ref": "Rule"}, {"Fn::GetAtt": ["Rule", "RuleId"]}]]}}}}
                """.formatted(role, properties[0], properties[1], properties[2], more);
    }

    private static String onAll(String... operations) {
        return on("*", operations);
    }

    private static String on(String resource, String... operations) {
        return "{\"Effect\": \"Allow\", \"Action\": [\"bedrock-agentcore:"
                + String.join("\", \"bedrock-agentcore:", operations) + "\"], \"Resource\": \"" + resource + "\"}";
    }

    private ValidatableResponse get(String path) {
        return given().port(port()).header("Authorization", auth(account, "bedrock-agentcore")).get("/" + path)
                .then().statusCode(200);
    }
}
