package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * End-to-end check that a template's AutoScalingGroup settings reach Auto Scaling on create and on update: the
 * placement group, scale-in protection, deletion protection, context, zone ids, impairment and lifecycle policies.
 * Metadata only, so the test is Docker-free.
 */
@QuarkusTest
class CloudFormationAutoScalingGroupSettingsIntegrationTest {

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
                    "InstanceType": "t3.micro"
                  }
                },
                "Asg": {
                  "Type": "AWS::AutoScaling::AutoScalingGroup",
                  "Properties": {
                    "AutoScalingGroupName": "%2$s",
                    "LaunchConfigurationName": {"Ref": "LaunchConfig"},
                    "MinSize": 0,
                    "MaxSize": 2,
                    "DesiredCapacity": 0,
                    "AvailabilityZoneIds": ["use1-az2"],
                    "PlacementGroup": "%3$s",
                    "NewInstancesProtectedFromScaleIn": true,
                    "DeletionProtection": "none",
                    "Context": "%4$s",
                    "AvailabilityZoneImpairmentPolicy": {
                      "ZonalShiftEnabled": true,
                      "ImpairedZoneHealthCheckBehavior": "IgnoreUnhealthy"
                    },
                    "InstanceLifecyclePolicy": {"RetentionTriggers": {"TerminateHookAbandon": "terminate"}}
                  }
                }
              }
            }
            """;

    @Test
    void settingsReachAutoScalingOnCreateAndFollowAnUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String asgName = "cfn-settings-asg-" + suffix;
        String stackName = "cfn-settings-stack-" + suffix;

        createStack(stackName, TEMPLATE.formatted("cfn-settings-lc-" + suffix, asgName, "spread-one", "context-one"));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeGroup(asgName)
            .body(containsString("<PlacementGroup>spread-one</PlacementGroup>"))
            .body(containsString("<NewInstancesProtectedFromScaleIn>true</NewInstancesProtectedFromScaleIn>"))
            .body(containsString("<DeletionProtection>none</DeletionProtection>"))
            .body(containsString("<Context>context-one</Context>"))
            .body(containsString("<AvailabilityZoneIds><member>use1-az2</member></AvailabilityZoneIds>"))
            .body(containsString("<member>us-east-1b</member>"))
            .body(containsString("<ZonalShiftEnabled>true</ZonalShiftEnabled>"))
            .body(containsString("<ImpairedZoneHealthCheckBehavior>IgnoreUnhealthy</ImpairedZoneHealthCheckBehavior>"))
            .body(containsString("<TerminateHookAbandon>terminate</TerminateHookAbandon>"));

        updateStack(stackName, TEMPLATE.formatted("cfn-settings-lc-" + suffix, asgName, "spread-two", "context-two"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeGroup(asgName)
            .body(containsString("<PlacementGroup>spread-two</PlacementGroup>"))
            .body(containsString("<Context>context-two</Context>"));

        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", ASG_AUTH)
            .formParam("Action", "DescribeAutoScalingGroups")
            .formParam("AutoScalingGroupNames.member.1", asgName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString(asgName)));
    }

    /**
     * The size that a group got outside the stack stays when an update of its limits is undone, unless it does not keep
     * the limits that are back: then it moves to the one that it does not keep, as with UpdateAutoScalingGroup.
     */
    @ParameterizedTest
    @CsvSource({
            "0, 2, 0, 10, 3, 2",
            "2, 4, 0, 4, 0, 2",
            "0, 4, 0, 5, 1, 1",
    })
    void theRollbackKeepsTheSizeWithinTheLimitsItPutsBack(int min, int max, int updatedMin, int updatedMax, int size,
                                                          int expected) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String asgName = "cfn-size-asg-" + suffix;
        String stackName = "cfn-size-stack-" + suffix;
        createStack(stackName, sized(asgName, min, max, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        try {
            CfnRequests.cfn("UpdateStack", stackName).formParam("DisableRollback", "true")
                    .formParam("TemplateBody", sized(asgName, updatedMin, updatedMax,
                            CfnStackWaits.failingResourceAfter("Asg")))
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            describeGroup(asgName)
                    .body(containsString("<MinSize>" + updatedMin + "</MinSize>"))
                    .body(containsString("<MaxSize>" + updatedMax + "</MaxSize>"));
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", ASG_AUTH)
                .formParam("Action", "SetDesiredCapacity")
                .formParam("AutoScalingGroupName", asgName)
                .formParam("DesiredCapacity", size)
            .when()
                .post("/")
            .then()
                .statusCode(200);

            CfnRequests.cfn("RollbackStack", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            describeGroup(asgName)
                    .body(containsString("<MinSize>" + min + "</MinSize>"))
                    .body(containsString("<MaxSize>" + max + "</MaxSize>"))
                    .body(containsString("<DesiredCapacity>" + expected + "</DesiredCapacity>"));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    private static String sized(String asgName, int min, int max, String further) {
        return """
                {"Resources": {
                  "LaunchConfig": {"Type": "AWS::AutoScaling::LaunchConfiguration",
                    "Properties": {"ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                  "Asg": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {
                    "AutoScalingGroupName": "%s", "LaunchConfigurationName": {"Ref": "LaunchConfig"},
                    "MinSize": "%d", "MaxSize": "%d", "AvailabilityZones": ["us-east-1a"]}}%s
                }}
                """.formatted(asgName, min, max, further);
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

    private static ValidatableResponse describeGroup(String asgName) {
        return autoScaling("DescribeAutoScalingGroups", "AutoScalingGroupNames.member.1", asgName);
    }

    private static ValidatableResponse autoScaling(String action, String nameParam, String asgName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", ASG_AUTH)
            .formParam("Action", action)
            .formParam(nameParam, asgName)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
