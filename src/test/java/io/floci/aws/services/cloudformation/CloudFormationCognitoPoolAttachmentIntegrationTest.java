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

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A user pool's and an app client's risk configuration and classic hosted UI branding in a stack. */
@QuarkusTest
class CloudFormationCognitoPoolAttachmentIntegrationTest {

    private static final String RED = ".banner-customizable { background-color: red; }";
    private static final String BLUE = ".banner-customizable { background-color: blue; }";
    /** The client's id is its name, which has the dash that separates the parts of the attachment's id. */
    private static final String POOL = """
            "Pool": {"Type": "AWS::Cognito::UserPool", "Properties": {"UserPoolName": "%1$s", "UserPoolTier": "PLUS",
              "UserPoolAddOns": {"AdvancedSecurityMode": "ENFORCED"},
              "UserPoolTags": {"floci:override-cognito-client-id": "use-name"}}},
            "Client": {"Type": "AWS::Cognito::UserPoolClient",
              "Properties": {"UserPoolId": {"Ref": "Pool"}, "ClientName": "%1$s-app"}},
            "Domain": {"Type": "AWS::Cognito::UserPoolDomain",
              "Properties": {"UserPoolId": {"Ref": "Pool"}, "Domain": "%1$s"}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-pool-attachment");

    private String pool;
    private String client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackSetsChangesAndRemovesBoth() throws Exception {
        Stack created = stack.create(template("ALL", takeover("NO_ACTION") + ", " + blocked("192.0.2.0/24"), RED, ""));
        pool = output(created, "Pool");
        client = output(created, "Client");
        assertEquals("UserPoolRiskConfigurationAttachment-" + pool + "-ALL", output(created, "Risk"));
        assertEquals("UserPoolUICustomizationAttachment-" + pool + "-" + client, output(created, "Branding"));
        assertBefore();

        String after = takeover("BLOCK");
        stack.update(template("ALL", after, BLUE, CfnStackWaits.failingResourceAfter("Branding")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBefore();

        Stack updated = stack.update(template("ALL", after, BLUE, ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Risk"), output(updated, "Risk"));
        assertEquals("BLOCK", action(risk(null)));
        assertTrue(risk(null).path("RiskExceptionConfiguration").isMissingNode(), "the update sets the whole");
        assertEquals(BLUE, branding(client).path("CSS").asString());
        assertEquals(0, branding("ALL").size());

        Stack moved = stack.update(template(client, after, BLUE, ""), "UPDATE_COMPLETE");
        assertEquals("UserPoolRiskConfigurationAttachment-" + pool + "-" + client, output(moved, "Risk"));
        assertEquals("BLOCK", action(risk(client)));
        assertTrue(risk(null).isMissingNode(), "the replacement's update takes the pool's away");

        stack.update("{\"Resources\": {" + pool() + "}}", "UPDATE_COMPLETE");
        assertTrue(risk(client).isMissingNode());
        assertEquals(0, branding(client).size());
    }

    private void assertBefore() throws Exception {
        assertEquals("NO_ACTION", action(risk(null)));
        assertEquals("192.0.2.0/24", risk(null).at("/RiskExceptionConfiguration/BlockedIPRangeList/0").asString());
        assertTrue(risk(client).isMissingNode());
        assertEquals(RED, branding(client).path("CSS").asString());
    }

    @Test
    void aStackLeavesWhatWasSetOutsideIt() throws Exception {
        Stack created = stack.create("{\"Resources\": {" + pool() + "}, \"Outputs\": {"
                + refs("Pool", "Client") + "}}");
        pool = output(created, "Pool");
        client = output(created, "Client");
        cognitoJson("SetRiskConfiguration", "{\"UserPoolId\": \"" + pool + "\", " + blocked("192.0.2.0/24") + "}");
        stack.update(template("ALL", takeover("BLOCK"), RED, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
        assertEquals("192.0.2.0/24", risk(null).at("/RiskExceptionConfiguration/BlockedIPRangeList/0").asString());
        assertEquals(0, branding(client).size());
    }

    private static String action(JsonNode risk) {
        return risk.at("/AccountTakeoverRiskConfiguration/Actions/HighAction/EventAction").asString();
    }

    private JsonNode risk(String app) throws Exception {
        return cognitoJson("DescribeRiskConfiguration", "{\"UserPoolId\": \"" + pool + "\""
                + (app == null ? "" : ", \"ClientId\": \"" + app + "\"") + "}").path("RiskConfiguration");
    }

    private JsonNode branding(String app) throws Exception {
        return cognitoJson("GetUICustomization", "{\"UserPoolId\": \"" + pool + "\", \"ClientId\": \"" + app + "\"}")
                .path("UICustomization");
    }

    private static String takeover(String action) {
        return "\"AccountTakeoverRiskConfiguration\": {\"Actions\": {\"HighAction\": {\"Notify\": false, "
                + "\"EventAction\": \"" + action + "\"}}}";
    }

    private static String blocked(String range) {
        return "\"RiskExceptionConfiguration\": {\"BlockedIPRangeList\": [\"" + range + "\"]}";
    }

    private String pool() {
        return POOL.formatted(stack.name());
    }

    private String template(String riskClient, String risk, String css, String more) {
        return """
                {"Resources": {%s,
                  "Risk": {"Type": "AWS::Cognito::UserPoolRiskConfigurationAttachment", "DependsOn": "Client",
                    "Properties": {"UserPoolId": {"Ref": "Pool"}, "ClientId": "%s", %s}},
                  "Branding": {"Type": "AWS::Cognito::UserPoolUICustomizationAttachment",
                    "DependsOn": ["Domain", "Risk"],
                    "Properties": {"UserPoolId": {"Ref": "Pool"}, "ClientId": {"Ref": "Client"}, "CSS": "%s"}}%s},
                 "Outputs": {%s}}""".formatted(pool(), riskClient, risk, css, more,
                refs("Pool", "Client", "Risk", "Branding"));
    }

    private static String refs(String... names) {
        StringBuilder outputs = new StringBuilder();
        for (String name : names) {
            outputs.append(outputs.isEmpty() ? "" : ", ").append("\"").append(name)
                    .append("\": {\"Value\": {\"Ref\": \"").append(name).append("\"}}");
        }
        return outputs.toString();
    }
}
