package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::Cognito::ManagedLoginBranding}. */
@QuarkusTest
class CloudFormationManagedLoginBrandingIntegrationTest {

    private static final String DEFAULTS = "\"UseCognitoProvidedValues\": \"true\"";
    private static final String OWN = """
            "Settings": {"components": {"primaryButton": {"lightMode": {"color": "112233ff"}}}},
            "Assets": [{"Category": "FORM_LOGO", "ColorMode": "LIGHT", "Extension": "PNG", "Bytes": "AAAA"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-branding");

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBrandingChangesItsSourceInPlaceAndMovesToAnotherClient() {
        Stack created = stack.create(template(DEFAULTS, "One", ""));
        assertEquals(output(created, "Branding"), output(created, "BrandingId"));
        assertDefaults(branding(created));

        String failing = CfnStackWaits.failingResourceAfter("Branding");
        stack.update(template(OWN, "One", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertDefaults(branding(created));
        Stack changed = stack.update(template(OWN, "One", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Branding"), output(changed, "Branding"));
        assertOwn(branding(changed));
        stack.update(template(DEFAULTS, "One", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertOwn(branding(changed));
        stack.update(template(DEFAULTS, "One", ""), "UPDATE_COMPLETE");
        assertDefaults(branding(changed));

        Stack moved = stack.update(template(OWN, "Two", ""), "UPDATE_COMPLETE");
        assertNotEquals(output(changed, "Branding"), output(moved, "Branding"));
        assertOwn(branding(moved));
        assertEquals(400, describe(moved, output(changed, "Branding")).statusCode());

        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), second,
                "{\"Resources\": {\"Second\": " + resource('"' + output(moved, "Pool") + '"',
                        '"' + output(moved, "Two") + '"', DEFAULTS) + "}}", "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString("already exists"));
        CfnStackWaits.deleteStack(second);
        assertOwn(branding(moved));
    }

    private static void assertDefaults(JsonPath branding) {
        assertEquals(true, branding.getBoolean("UseCognitoProvidedValues"));
        assertNull(branding.get("Settings"));
        assertEquals(List.of(), branding.getList("Assets"));
    }

    private static void assertOwn(JsonPath branding) {
        assertEquals(false, branding.getBoolean("UseCognitoProvidedValues"));
        assertEquals("112233ff", branding.getString("Settings.components.primaryButton.lightMode.color"));
        assertEquals(List.of(Map.of("Category", "FORM_LOGO", "ColorMode", "LIGHT", "Extension", "PNG",
                "Bytes", "AAAA")), branding.getList("Assets"));
    }

    private static JsonPath branding(Stack from) {
        return describe(from, output(from, "Branding")).then().statusCode(200).extract().jsonPath()
                .setRootPath("ManagedLoginBranding");
    }

    private static Response describe(Stack from, String branding) {
        return cognitoAction("DescribeManagedLoginBranding", "{\"UserPoolId\": \"" + output(from, "Pool")
                + "\", \"ManagedLoginBrandingId\": \"" + branding + "\"}");
    }

    private static String resource(String pool, String client, String source) {
        return """
                {"Type": "AWS::Cognito::ManagedLoginBranding", "Properties": {"UserPoolId": %s, "ClientId": %s,
                  %s}}""".formatted(pool, client, source);
    }

    private static String template(String source, String client, String more) {
        return """
                {"Resources": {
                  "Pool": {"Type": "AWS::Cognito::UserPool", "Properties": {"UserPoolName": "branded"}},
                  "One": {"Type": "AWS::Cognito::UserPoolClient", "Properties": {"UserPoolId": {"Ref": "Pool"}}},
                  "Two": {"Type": "AWS::Cognito::UserPoolClient", "Properties": {"UserPoolId": {"Ref": "Pool"}}},
                  "Branding": %s%s},
                 "Outputs": {"Pool": {"Value": {"Ref": "Pool"}}, "Two": {"Value": {"Ref": "Two"}},
                  "Branding": {"Value": {"Ref": "Branding"}},
                  "BrandingId": {"Value": {"Fn::GetAtt": ["Branding", "ManagedLoginBrandingId"]}}}}"""
                .formatted(resource("{\"Ref\": \"Pool\"}", "{\"Ref\": \"" + client + "\"}", source), more);
    }
}
