package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Log delivery, threat protection and both kinds of branding of a stack's user pool, read over the Cognito API. */
@QuarkusTest
class CognitoPoolAttachmentCfnIntegrationTest {

    private static final String POOL = """
            "Pool": {"Type": "AWS::Cognito::UserPool", "Properties": {"UserPoolTier": "PLUS",
              "UserPoolAddOns": {"AdvancedSecurityMode": "AUDIT"}}},
            "One": {"Type": "AWS::Cognito::UserPoolClient", "Properties": {"UserPoolId": {"Ref": "Pool"}}},
            "Two": {"Type": "AWS::Cognito::UserPoolClient", "Properties": {"UserPoolId": {"Ref": "Pool"}}},
            "Domain": {"Type": "AWS::Cognito::UserPoolDomain", "Properties": {"UserPoolId": {"Ref": "Pool"},
              "Domain": {"Ref": "AWS::StackName"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-pool-attachment");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theSettingsOfAPoolAndItsClientsFollowTheTemplate() throws Exception {
        Stack created = stack.create(template(attachments("One", "NO_ACTION", "#111111", "true", "one"), ""));
        String pool = output(created, "Pool");
        String login = output(created, "LoginId");
        assertEquals(pool + "|" + login, output(created, "Login"));
        assertEquals(pool, output(created, "Logs"));
        assertEquals(pool, output(created, "LogsId"));
        assertEquals(pool + "|ALL", output(created, "Risk"));
        assertEquals(pool + "|" + output(created, "One"), output(created, "Classic"));
        assertSettings(created, "One", "NO_ACTION", "#111111", true, "one");

        String changed = attachments("One", "BLOCK", "#222222", "false", "two");
        stack.update(template(changed, CfnStackWaits.failingResourceAfter("Classic")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertSettings(created, "One", "NO_ACTION", "#111111", true, "one");

        Stack updated = stack.update(template(changed, ""), "UPDATE_COMPLETE");
        assertEquals(created.outputs(), updated.outputs());
        assertSettings(updated, "One", "BLOCK", "#222222", false, "two");

        Stack moved = stack.update(template(attachments("Two", "BLOCK", "#222222", "false", "two"), ""),
                "UPDATE_COMPLETE");
        assertNotEquals(login, output(moved, "LoginId"));
        assertEquals(pool + "|" + output(moved, "Two"), output(moved, "Classic"));
        assertSettings(moved, "Two", "BLOCK", "#222222", false, "two");
        assertNoBranding(pool, output(moved, "One"), login);

        stack.update("{\"Resources\": {" + POOL + "}}", "UPDATE_COMPLETE");
        assertNoBranding(pool, output(moved, "Two"), output(moved, "LoginId"));
        assertEquals(0, logs(pool).size());
        assertFalse(risk(pool).has("RiskConfiguration"));
    }

    private static void assertSettings(Stack from, String client, String action, String color, boolean cognitoValues,
                                       String logGroup) throws Exception {
        String pool = output(from, "Pool");
        JsonNode risk = risk(pool).path("RiskConfiguration");
        assertEquals("ALL", risk.path("ClientId").asString());
        assertEquals(action, risk.at("/CompromisedCredentialsRiskConfiguration/Actions/EventAction").asString());
        assertEquals(css(color), classic(pool, output(from, client)).path("CSS").asString());
        JsonNode login = cognitoJson("DescribeManagedLoginBrandingByClient", of(pool, output(from, client)))
                .path("ManagedLoginBranding");
        assertEquals(output(from, "LoginId"), login.path("ManagedLoginBrandingId").asString());
        assertEquals(cognitoValues, login.path("UseCognitoProvidedValues").booleanValue());
        assertEquals(!cognitoValues, login.has("Settings"));
        assertEquals("arn:aws:logs:us-east-1:000000000000:log-group:" + logGroup,
                logs(pool).at("/0/CloudWatchLogsConfiguration/LogGroupArn").asString());
    }

    private static void assertNoBranding(String pool, String client, String login) throws Exception {
        assertFalse(classic(pool, client).has("CSS"));
        cognitoAction("DescribeManagedLoginBranding", "{\"UserPoolId\": \"" + pool
                + "\", \"ManagedLoginBrandingId\": \"" + login + "\"}").then().statusCode(400)
                .body("message", equalTo("ManagedLoginBranding does not exist."));
    }

    private static JsonNode risk(String pool) throws Exception {
        return cognitoJson("DescribeRiskConfiguration", of(pool, "ALL"));
    }

    private static JsonNode classic(String pool, String client) throws Exception {
        return cognitoJson("GetUICustomization", of(pool, client)).path("UICustomization");
    }

    private static JsonNode logs(String pool) throws Exception {
        return cognitoJson("GetLogDeliveryConfiguration", "{\"UserPoolId\": \"" + pool + "\"}")
                .at("/LogDeliveryConfiguration/LogConfigurations");
    }

    private static String of(String pool, String client) {
        return "{\"UserPoolId\": \"" + pool + "\", \"ClientId\": \"" + client + "\"}";
    }

    private static String css(String color) {
        return ".banner-customizable {background-color: " + color + ";}";
    }

    private static String attachments(String client, String action, String color, String cognitoValues,
                                      String logGroup) {
        return """
                "Login": {"Type": "AWS::Cognito::ManagedLoginBranding", "Properties": {"UserPoolId": {"Ref": "Pool"},
                  "ClientId": {"Ref": "%1$s"}, "UseCognitoProvidedValues": %4$s%6$s}},
                "Logs": {"Type": "AWS::Cognito::LogDeliveryConfiguration", "DependsOn": "Login", "Properties": {
                  "UserPoolId": {"Ref": "Pool"}, "LogConfigurations": [{"EventSource": "userNotification",
                    "LogLevel": "ERROR", "CloudWatchLogsConfiguration": {
                      "LogGroupArn": "arn:aws:logs:us-east-1:000000000000:log-group:%5$s"}}]}},
                "Risk": {"Type": "AWS::Cognito::UserPoolRiskConfigurationAttachment", "DependsOn": "Logs",
                  "Properties": {"UserPoolId": {"Ref": "Pool"}, "ClientId": "ALL",
                  "CompromisedCredentialsRiskConfiguration": {"Actions": {"EventAction": "%2$s"}}}},
                "Classic": {"Type": "AWS::Cognito::UserPoolUICustomizationAttachment",
                  "DependsOn": ["Domain", "Risk"], "Properties": {
                    "UserPoolId": {"Ref": "Pool"}, "ClientId": {"Ref": "%1$s"}, "CSS": "%3$s"}}"""
                .formatted(client, action, css(color), cognitoValues, logGroup,
                        "true".equals(cognitoValues) ? "" : ", \"Settings\": {\"components\": {}}");
    }

    private static String template(String attachments, String more) {
        return """
                {"Resources": {%s, %s%s},
                 "Outputs": {"Pool": {"Value": {"Ref": "Pool"}}, "One": {"Value": {"Ref": "One"}},
                   "Two": {"Value": {"Ref": "Two"}}, "Login": {"Value": {"Ref": "Login"}},
                   "LoginId": {"Value": {"Fn::GetAtt": ["Login", "ManagedLoginBrandingId"]}},
                   "Logs": {"Value": {"Ref": "Logs"}}, "LogsId": {"Value": {"Fn::GetAtt": ["Logs", "Id"]}},
                   "Risk": {"Value": {"Ref": "Risk"}}, "Classic": {"Value": {"Ref": "Classic"}}}}"""
                .formatted(POOL, attachments, more);
    }
}
