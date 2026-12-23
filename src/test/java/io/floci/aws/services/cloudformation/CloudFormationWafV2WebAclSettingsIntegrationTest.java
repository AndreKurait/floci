package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudFormationSettingsProfile;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.WafV2Requests.waf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(CloudFormationSettingsProfile.class)
class CloudFormationWafV2WebAclSettingsIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    private static final String SETTINGS_ONE = """
            "AnalyticsConfig": {"Mode": "DISABLED"},
            "ApplicationConfig": {"Attributes": [{"Name": "app", "Values": ["one"]}]},
            "MonetizationConfig": {"CurrencyMode": "TEST"},
            "OnSourceDDoSProtectionConfig": {"ALBLowReputationMode": "ACTIVE_UNDER_DDOS"},
            """;

    private static final String SETTINGS_TWO = """
            "AnalyticsConfig": {"Mode": "CROSS_REGION"},
            "ApplicationConfig": {"Attributes": [{"Name": "app", "Values": ["one"]}]},
            "MonetizationConfig": {"CurrencyMode": "REAL"},
            "OnSourceDDoSProtectionConfig": {"ALBLowReputationMode": "ALWAYS_ON"},
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void webAclSettingsAreStoredReturnedAndChangedOrDroppedByAnUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-acl-settings-" + suffix;
        String name = "cfn-wafv2-settings-" + suffix;

        cfn("CreateStack", stackName, template(name, SETTINGS_ONE));
        assertStatus(stackName, "CREATE_COMPLETE");
        String id = output(describeStack(stackName), "AclId");
        getWebAcl(name, id)
            .statusCode(200)
            .body("WebACL.AnalyticsConfig.Mode", equalTo("DISABLED"))
            .body("WebACL.ApplicationConfig.Attributes[0].Name", equalTo("app"))
            .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("one"))
            .body("WebACL.MonetizationConfig.CurrencyMode", equalTo("TEST"))
            .body("WebACL.OnSourceDDoSProtectionConfig.ALBLowReputationMode", equalTo("ACTIVE_UNDER_DDOS"));

        cfn("UpdateStack", stackName, template(name, SETTINGS_TWO));
        assertStatus(stackName, "UPDATE_COMPLETE");
        assertEquals(id, output(describeStack(stackName), "AclId"));
        getWebAcl(name, id)
            .statusCode(200)
            .body("WebACL.AnalyticsConfig.Mode", equalTo("CROSS_REGION"))
            .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("one"))
            .body("WebACL.MonetizationConfig.CurrencyMode", equalTo("REAL"))
            .body("WebACL.OnSourceDDoSProtectionConfig.ALBLowReputationMode", equalTo("ALWAYS_ON"));

        cfn("UpdateStack", stackName, template(name, ""));
        assertStatus(stackName, "UPDATE_COMPLETE");
        getWebAcl(name, id)
            .statusCode(200)
            .body("WebACL.AnalyticsConfig", nullValue())
            // UpdateWebACL keeps the entries of a request that leaves them out.
            .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("one"))
            .body("WebACL.MonetizationConfig", nullValue())
            .body("WebACL.OnSourceDDoSProtectionConfig", nullValue());

        cfn("DeleteStack", stackName, null);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);
    }

    /** "Any attempt to modify existing entries will result in an error", says the reference of UpdateWebACL. */
    @Test
    void anUpdateThatChangesTheApplicationEntriesIsRolledBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-acl-application-" + suffix;
        String name = "cfn-wafv2-application-" + suffix;
        cfn("CreateStack", stackName, template(name, SETTINGS_ONE));
        assertStatus(stackName, "CREATE_COMPLETE");
        String id = output(describeStack(stackName), "AclId");

        cfn("UpdateStack", stackName, template(name, SETTINGS_TWO.replace("[\"one\"]", "[\"two\"]")));

        assertStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        getWebAcl(name, id)
            .statusCode(200)
            .body("WebACL.AnalyticsConfig.Mode", equalTo("DISABLED"))
            .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("one"));

        cfn("DeleteStack", stackName, null);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);
    }

    @Test
    void webAclWithASettingWafRefusesFailsTheStack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-acl-refused-" + suffix;
        String name = "cfn-wafv2-refused-" + suffix;
        String refused = """
                "OnSourceDDoSProtectionConfig": {"ALBLowReputationMode": "NEVER"},
                """;

        cfn("CreateStack", stackName, template(name, refused));

        assertStatus(stackName, "ROLLBACK_COMPLETE");
        assertTrue(CfnStackWaits.failedResourceReason(stackName, CFN_AUTH).contains("ALBLowReputationMode"),
                () -> CfnStackWaits.failedResourceReason(stackName, CFN_AUTH));
    }

    @Test
    void theApiTakesTheSettingsAndRefusesWhatTheStackRefuses() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "api-wafv2-settings-" + suffix;

        waf("CreateWebACL", createBody(name, "{\"Mode\":\"SOMETIMES\"}"))
            .statusCode(400)
            .body("__type", equalTo("WAFInvalidParameterException"));
        waf("ListWebACLs", "{\"Scope\":\"REGIONAL\"}")
            .statusCode(200)
            .body("WebACLs.findAll { it.Name == '" + name + "' }.size()", equalTo(0));

        String id = waf("CreateWebACL", createBody(name, "{\"Mode\":\"DISABLED\"}"))
            .statusCode(200)
            .extract().path("Summary.Id");
        getWebAcl(name, id)
            .statusCode(200)
            .body("WebACL.AnalyticsConfig.Mode", equalTo("DISABLED"))
            .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("one"))
            .body("WebACL.MonetizationConfig.CurrencyMode", equalTo("TEST"))
            .body("WebACL.OnSourceDDoSProtectionConfig.ALBLowReputationMode", equalTo("ACTIVE_UNDER_DDOS"));
    }

    private static String createBody(String name, String analytics) {
        return """
                {"Name": "%1$s", "Scope": "REGIONAL", "DefaultAction": {"Allow": {}},
                 "VisibilityConfig": {"SampledRequestsEnabled": true, "CloudWatchMetricsEnabled": true,
                                      "MetricName": "m"},
                 "AnalyticsConfig": %2$s,
                 "ApplicationConfig": {"Attributes": [{"Name": "app", "Values": ["one"]}]},
                 "MonetizationConfig": {"CurrencyMode": "TEST"},
                 "OnSourceDDoSProtectionConfig": {"ALBLowReputationMode": "ACTIVE_UNDER_DDOS"}}
                """.formatted(name, analytics);
    }

    private static String template(String name, String settings) {
        return """
                {
                  "Resources": {
                    "Acl": {
                      "Type": "AWS::WAFv2::WebACL",
                      "Properties": {
                        "Name": "%1$s",
                        "Scope": "REGIONAL",
                        %2$s
                        "DefaultAction": {"Allow": {}},
                        "VisibilityConfig": {
                          "SampledRequestsEnabled": true,
                          "CloudWatchMetricsEnabled": true,
                          "MetricName": "m"
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "AclId": {"Value": {"Fn::GetAtt": ["Acl", "Id"]}}
                  }
                }
                """.formatted(name, settings);
    }

    private ValidatableResponse getWebAcl(String name, String id) {
        return waf("GetWebACL", "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id + "\"}");
    }

    private static String output(String describeXml, String key) {
        return XmlPath.from(describeXml).getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member"
                + ".Outputs.member.find { it.OutputKey == '" + key + "' }.OutputValue");
    }

    private void assertStatus(String stackName, String expected) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName, CFN_AUTH);
        assertEquals(expected, state.status(), state.reason());
    }

    private void cfn(String action, String stackName, String template) {
        RequestSpecification request = CfnRequests.cfn(action, stackName).header("Authorization", CFN_AUTH);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        request.when().post("/").then().statusCode(200);
    }

    private String describeStack(String stackName) {
        return CfnRequests.cfn("DescribeStacks", stackName)
            .header("Authorization", CFN_AUTH)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
    }
}
