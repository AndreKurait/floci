package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationTransferUserSettingsIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-east-1/cloudformation/aws4_request";
    private static final String TRANSFER_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-east-1/transfer/aws4_request";
    private static final String STACK = "cfn-transfer-user-settings-integration";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Role": {
                  "Type": "AWS::IAM::Role",
                  "Properties": {
                    "AssumeRolePolicyDocument": {
                      "Version": "2012-10-17",
                      "Statement": [{"Effect": "Allow",
                        "Principal": {"Service": "transfer.amazonaws.com"}, "Action": "sts:AssumeRole"}]
                    }
                  }
                },
                "Server": {
                  "Type": "AWS::Transfer::Server",
                  "Properties": {"Protocols": ["SFTP"], "IdentityProviderType": "SERVICE_MANAGED",
                    "EndpointType": "PUBLIC"}
                },
                "User": {
                  "Type": "AWS::Transfer::User",
                  "Properties": {
                    "ServerId": {"Fn::GetAtt": ["Server", "ServerId"]},
                    "UserName": "settings-user",
                    "Role": {"Fn::GetAtt": ["Role", "Arn"]}%s
                  }
                }
              },
              "Outputs": {
                "ServerId": {"Value": {"Fn::GetAtt": ["Server", "ServerId"]}}
              }
            }
            """;

    private static final String FIRST = """
            ,
                    "Policy": "{\\"Version\\":\\"2012-10-17\\"}",
                    "PosixProfile": {"Uid": 1000, "Gid": 1001, "SecondaryGids": [2000, 2001]}""";

    private static final String SECOND = """
            ,
                    "Policy": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}",
                    "PosixProfile": {"Uid": 4294967295, "Gid": 0}""";

    private static final String BAD_GID = """
            ,
                    "PosixProfile": {"Uid": 5, "Gid": -1}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void policyAndPosixProfileAreStoredReplacedKeptWhenDroppedAndRefusedWhenInvalid() {
        cloudFormation("CreateStack", TEMPLATE.formatted(FIRST));
        String serverId = outputs("CREATE_COMPLETE").get("ServerId");
        describeUser(serverId)
                .statusCode(200)
                .body("User.Policy", equalTo("{\"Version\":\"2012-10-17\"}"))
                .body("User.PosixProfile.Uid", equalTo(1000))
                .body("User.PosixProfile.Gid", equalTo(1001))
                .body("User.PosixProfile.SecondaryGids", contains(2000, 2001));

        cloudFormation("UpdateStack", TEMPLATE.formatted(SECOND));
        outputs("UPDATE_COMPLETE");
        describeUser(serverId)
                .statusCode(200)
                .body("User.Policy", equalTo("{\"Version\":\"2012-10-17\",\"Statement\":[]}"))
                .body("User.PosixProfile.Uid", equalTo(4294967295L))
                .body("User.PosixProfile.Gid", equalTo(0))
                .body("User.PosixProfile", not(hasKey("SecondaryGids")));

        cloudFormation("UpdateStack", TEMPLATE.formatted(""));
        outputs("UPDATE_COMPLETE");
        describeUser(serverId)
                .statusCode(200)
                .body("User.Policy", equalTo("{\"Version\":\"2012-10-17\",\"Statement\":[]}"))
                .body("User.PosixProfile.Uid", equalTo(4294967295L));

        cloudFormation("UpdateStack", TEMPLATE.formatted(BAD_GID));
        CfnStackWaits.StackState failed = CfnStackWaits.awaitTerminal(STACK, CFN_AUTH);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", failed.status(), failed.reason());
        String reason = CfnStackWaits.failedResourceReason(STACK, CFN_AUTH);
        assertTrue(reason.contains("PosixProfile.Gid"), reason);
        describeUser(serverId)
                .statusCode(200)
                .body("User.PosixProfile.Uid", equalTo(4294967295L))
                .body("User.PosixProfile.Gid", equalTo(0));

        cloudFormation("DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(STACK);
    }

    @Test
    void createUserOverTheApiRefusesAPosixProfileWithoutAGid() {
        cloudFormation("CreateStack", TEMPLATE.formatted(""));
        String serverId = outputs("CREATE_COMPLETE").get("ServerId");

        given()
                .header("Authorization", TRANSFER_AUTH)
                .header("X-Amz-Target", "TransferService.CreateUser")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ServerId\":\"" + serverId + "\",\"UserName\":\"api-user\","
                        + "\"Role\":\"arn:aws:iam::000000000000:role/transfer\",\"PosixProfile\":{\"Uid\":1}}")
                .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", containsString("PosixProfile.Gid is required"));

        cloudFormation("DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(STACK);
    }

    private static void cloudFormation(String action, String template) {
        RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", STACK);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static Map<String, String> outputs(String expectedStatus) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(STACK, CFN_AUTH);
        assertEquals(expectedStatus, state.status(), state.reason());
        String xml = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", STACK)
                .when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
    }

    private static ValidatableResponse describeUser(String serverId) {
        return given()
                .header("Authorization", TRANSFER_AUTH)
                .header("X-Amz-Target", "TransferService.DescribeUser")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ServerId\":\"" + serverId + "\",\"UserName\":\"settings-user\"}")
                .when().post("/").then();
    }
}
