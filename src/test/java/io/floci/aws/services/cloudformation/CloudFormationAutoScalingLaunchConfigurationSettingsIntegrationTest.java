package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * End-to-end check that a template's LaunchConfiguration settings reach Auto Scaling on create and that a changed
 * setting replaces the configuration: ClassicLinkVPCId and its security groups, EbsOptimized, InstanceMonitoring,
 * KernelId, RamDiskId, PlacementTenancy and SpotPrice. Metadata only, so the test is Docker-free.
 */
@QuarkusTest
class CloudFormationAutoScalingLaunchConfigurationSettingsIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String ASG_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/autoscaling/aws4_request";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "LaunchConfig": {
                  "Type": "AWS::AutoScaling::LaunchConfiguration",
                  "Properties": {
                    "LaunchConfigurationName": "%1$s",
                    "ImageId": "ami-12345678",
                    "InstanceType": "m5.large",
                    "ClassicLinkVPCId": "vpc-0abc1234",
                    "ClassicLinkVPCSecurityGroups": ["sg-0abc1234", "sg-0def5678"],
                    "EbsOptimized": true,
                    "InstanceMonitoring": false,
                    "KernelId": "aki-0abc1234",
                    "RamDiskId": "ari-0abc1234",
                    "PlacementTenancy": "dedicated",
                    "SpotPrice": "%2$s"
                  }
                }
              }
            }
            """;

    @Test
    void settingsReachAutoScalingAndAChangedSettingReplacesTheConfiguration() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-lc-settings-stack-" + suffix;
        String first = "cfn-lc-settings-one-" + suffix;
        String second = "cfn-lc-settings-two-" + suffix;

        createStack(stackName, TEMPLATE.formatted(first, "0.05"));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeConfiguration(first)
            .body(containsString("<LaunchConfigurationName>" + first + "</LaunchConfigurationName>"))
            .body(containsString("<ClassicLinkVPCId>vpc-0abc1234</ClassicLinkVPCId>"))
            .body(containsString("<ClassicLinkVPCSecurityGroups><member>sg-0abc1234</member>"
                    + "<member>sg-0def5678</member></ClassicLinkVPCSecurityGroups>"))
            .body(containsString("<EbsOptimized>true</EbsOptimized>"))
            .body(containsString("<InstanceMonitoring><Enabled>false</Enabled></InstanceMonitoring>"))
            .body(containsString("<KernelId>aki-0abc1234</KernelId>"))
            .body(containsString("<RamdiskId>ari-0abc1234</RamdiskId>"))
            .body(containsString("<PlacementTenancy>dedicated</PlacementTenancy>"))
            .body(containsString("<SpotPrice>0.05</SpotPrice>"));

        updateStack(stackName, TEMPLATE.formatted(second, "0.10"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeConfiguration(second)
            .body(containsString("<LaunchConfigurationName>" + second + "</LaunchConfigurationName>"))
            .body(containsString("<SpotPrice>0.10</SpotPrice>"));
        describeConfiguration(first)
            .body(not(containsString("<LaunchConfigurationName>" + first + "</LaunchConfigurationName>")));

        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        describeConfiguration(second)
            .body(not(containsString("<LaunchConfigurationName>" + second + "</LaunchConfigurationName>")));
    }

    private static void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static void updateStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static ValidatableResponse describeConfiguration(String name) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", ASG_AUTH)
            .formParam("Action", "DescribeLaunchConfigurations")
            .formParam("LaunchConfigurationNames.member.1", name)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
