package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class CloudFormationApplicationAutoScalingPredictiveIntegrationTest {

    private static final String AAS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/application-autoscaling/aws4_request";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Target": {
                  "Type": "AWS::ApplicationAutoScaling::ScalableTarget",
                  "Properties": {
                    "ServiceNamespace": "ecs",
                    "ResourceId": "%s",
                    "ScalableDimension": "ecs:service:DesiredCount",
                    "MinCapacity": 1,
                    "MaxCapacity": 4
                  }
                },
                "Policy": {
                  "Type": "AWS::ApplicationAutoScaling::ScalingPolicy",
                  "Properties": {
                    "PolicyName": "%s",
                    "PolicyType": "PredictiveScaling",
                    "ScalingTargetId": {"Ref": "Target"},
                    "PredictiveScalingPolicyConfiguration": {
                      "Mode": "%s",
                      "SchedulingBufferTime": %d,
                      "MaxCapacityBreachBehavior": "%s",
                      %s
                      "MetricSpecifications": [{
                        "TargetValue": %d,
                        "PredefinedMetricPairSpecification": {
                          "PredefinedMetricType": "ECSServiceCPUUtilization"
                        }
                      }]
                    }
                  }
                }
              }
            }
            """;

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String template(String resourceId, String policyName, String mode, int buffer,
                                   boolean increase, int target) {
        String breach = increase ? "IncreaseMaxCapacity" : "HonorMaxCapacity";
        String capacityBuffer = increase ? "\"MaxCapacityBuffer\": 20," : "";
        return TEMPLATE.formatted(resourceId, policyName, mode, buffer, breach, capacityBuffer, target);
    }

    @Test
    void thePredictiveScalingConfigurationReachesThePolicyAndAnUpdateChangesItInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String resourceId = "service/cfn-predictive-" + suffix + "/svc";
        String policyName = "cfn-predictive-policy-" + suffix;
        String stackName = "cfn-predictive-stack-" + suffix;

        createStack(stackName, template(resourceId, policyName, "ForecastOnly", 300, false, 50));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        String policyArn = describePolicy(resourceId)
            .body("ScalingPolicies[0].PolicyType", equalTo("PredictiveScaling"))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.Mode", equalTo("ForecastOnly"))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.SchedulingBufferTime", equalTo(300))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MaxCapacityBreachBehavior",
                    equalTo("HonorMaxCapacity"))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MaxCapacityBuffer", nullValue())
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MetricSpecifications[0].TargetValue",
                    equalTo(50.0f))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MetricSpecifications[0]"
                    + ".PredefinedMetricPairSpecification.PredefinedMetricType",
                    equalTo("ECSServiceCPUUtilization"))
            .extract().path("ScalingPolicies[0].PolicyARN");

        updateStack(stackName, template(resourceId, policyName, "ForecastAndScale", 600, true, 65));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describePolicy(resourceId)
            .body("ScalingPolicies[0].PolicyARN", equalTo(policyArn))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.Mode", equalTo("ForecastAndScale"))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.SchedulingBufferTime", equalTo(600))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MaxCapacityBreachBehavior",
                    equalTo("IncreaseMaxCapacity"))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MaxCapacityBuffer", equalTo(20))
            .body("ScalingPolicies[0].PredictiveScalingPolicyConfiguration.MetricSpecifications[0].TargetValue",
                    equalTo(65.0f));

        deleteStack(stackName);
    }

    private static ValidatableResponse describePolicy(String resourceId) {
        return given()
            .header("Authorization", AAS_AUTH)
            .header("X-Amz-Target", "AnyScaleFrontendService.DescribeScalingPolicies")
            .contentType("application/x-amz-json-1.1")
            .body("{\"ServiceNamespace\":\"ecs\",\"ResourceId\":\"" + resourceId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ScalingPolicies", hasSize(1));
    }

    private static void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackId>"));
    }

    private static void updateStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static void deleteStack(String stackName) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStackDeleted(stackName);
    }
}
