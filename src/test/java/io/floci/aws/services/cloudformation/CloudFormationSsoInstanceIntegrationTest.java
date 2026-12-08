package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AWS::SSO::Instance creates a real account instance of IAM Identity Center in the stack's account, and
 * deleting the stack removes it. Before the provisioner the type was stubbed, so the stack reported
 * CREATE_COMPLETE while ListInstances stayed empty.
 */
@QuarkusTest
class CloudFormationSsoInstanceIntegrationTest {

    /** An account of its own: the default account already holds Floci's bootstrap instance. */
    private static final String ACCOUNT = "444455556666";
    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/us-east-1/cloudformation/aws4_request";
    private static final String SSO_AUTH =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/us-east-1/sso/aws4_request";
    private static final String SSO_CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String template(String name, String tagValue) {
        return """
                {
                  "Resources": {
                    "Instance": {
                      "Type": "AWS::SSO::Instance",
                      "Properties": {"Name": "%s", "Tags": [{"Key": "team", "Value": "%s"}]}
                    }
                  },
                  "Outputs": {
                    "Ref": {"Value": {"Ref": "Instance"}},
                    "Arn": {"Value": {"Fn::GetAtt": ["Instance", "InstanceArn"]}},
                    "Store": {"Value": {"Fn::GetAtt": ["Instance", "IdentityStoreId"]}},
                    "Owner": {"Value": {"Fn::GetAtt": ["Instance", "OwnerAccountId"]}},
                    "Status": {"Value": {"Fn::GetAtt": ["Instance", "Status"]}}
                  }
                }
                """.formatted(name, tagValue);
    }

    private static ValidatableResponse sso(String action, String body) {
        return given()
                .contentType(SSO_CONTENT_TYPE)
                .header("Authorization", SSO_AUTH)
                .header("X-Amz-Target", "SWBExternalService." + action)
                .body(body)
            .when().post("/")
            .then();
    }

    private static void stack(String action, String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when().post("/")
        .then().statusCode(200);
    }

    private static String describe(String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when().post("/")
        .then().statusCode(200).extract().asString();
    }

    @Test
    void aStackCreatesUpdatesAndDeletesTheAccountInstance() {
        String stackName = "cfn-sso-instance-" + Long.toString(System.nanoTime(), 36);
        sso("ListInstances", "{}").statusCode(200).body("Instances.size()", equalTo(0));

        stack("CreateStack", stackName, template("first", "aos"));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName, CFN_AUTH).status());

        String arn = sso("ListInstances", "{}").statusCode(200)
                .body("Instances.size()", equalTo(1))
                .body("Instances[0].Status", equalTo("ACTIVE"))
                .body("Instances[0].OwnerAccountId", equalTo(ACCOUNT))
                .body("Instances[0].Name", equalTo("first"))
                .extract().path("Instances[0].InstanceArn");
        String store = sso("ListInstances", "{}").extract().path("Instances[0].IdentityStoreId");
        String outputs = describe(stackName);
        for (String key : new String[] {"Ref", "Arn"}) {
            assertOutput(outputs, key, arn);
        }
        assertOutput(outputs, "Store", store);
        assertOutput(outputs, "Owner", ACCOUNT);
        assertOutput(outputs, "Status", "ACTIVE");
        sso("ListTagsForResource", "{\"InstanceArn\":\"" + arn + "\",\"ResourceArn\":\"" + arn + "\"}")
                .statusCode(200).body("Tags.Value", hasItem("aos"));

        stack("UpdateStack", stackName, template("second", "search"));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName, CFN_AUTH).status());
        sso("DescribeInstance", "{\"InstanceArn\":\"" + arn + "\"}").statusCode(200)
                .body("Name", equalTo("second"));
        sso("ListInstances", "{}").body("Instances.size()", equalTo(1))
                .body("Instances[0].InstanceArn", equalTo(arn));
        sso("ListTagsForResource", "{\"InstanceArn\":\"" + arn + "\",\"ResourceArn\":\"" + arn + "\"}")
                .statusCode(200).body("Tags.Value", hasItem("search"));

        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);
        sso("ListInstances", "{}").statusCode(200).body("Instances.size()", equalTo(0));
    }

    private static void assertOutput(String describeStacks, String key, String value) {
        assertThat(describeStacks, containsString("<OutputKey>" + key + "</OutputKey>"));
        assertThat(describeStacks, containsString("<OutputValue>" + value + "</OutputValue>"));
    }
}
