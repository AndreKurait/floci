package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * End-to-end check that a template's step-scaling and predictive-scaling settings reach Auto Scaling: the steps, the
 * aggregation type and the minimum adjustment magnitude of a StepScaling policy, and the predictive configuration
 * of a PredictiveScaling one, on create and rewritten in place by an update. Metadata only, so the test is
 * Docker-free.
 */
@QuarkusTest
class CloudFormationAutoScalingScalingPolicySettingsIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String ASG_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/autoscaling/aws4_request";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Lc": {
                  "Type": "AWS::AutoScaling::LaunchConfiguration",
                  "Properties": {"ImageId": "ami-11111111", "InstanceType": "t3.micro"}
                },
                "Asg": {
                  "Type": "AWS::AutoScaling::AutoScalingGroup",
                  "Properties": {
                    "AutoScalingGroupName": "%1$s",
                    "LaunchConfigurationName": {"Ref": "Lc"},
                    "MinSize": "0", "MaxSize": "0", "DesiredCapacity": "0",
                    "AvailabilityZones": ["us-east-1a"]
                  }
                },
                "Steps": {
                  "Type": "AWS::AutoScaling::ScalingPolicy",
                  "Properties": {
                    "AutoScalingGroupName": {"Ref": "Asg"},
                    "PolicyType": "StepScaling",
                    "AdjustmentType": "%2$s",
                    "MetricAggregationType": "%3$s",
                    "MinAdjustmentMagnitude": %4$d,
                    "StepAdjustments": [
                      {"MetricIntervalLowerBound": 0, "MetricIntervalUpperBound": 20, "ScalingAdjustment": %5$d},
                      {"MetricIntervalLowerBound": 20, "ScalingAdjustment": 4}
                    ]
                  }
                },
                "Forecast": {
                  "Type": "AWS::AutoScaling::ScalingPolicy",
                  "Properties": {
                    "AutoScalingGroupName": {"Ref": "Asg"},
                    "PolicyType": "PredictiveScaling",
                    "PredictiveScalingConfiguration": {
                      "Mode": "%6$s",
                      "SchedulingBufferTime": %7$d,
                      "MaxCapacityBreachBehavior": "IncreaseMaxCapacity",
                      "MaxCapacityBuffer": 10,
                      "MetricSpecifications": [{
                        "TargetValue": 40,
                        "PredefinedMetricPairSpecification": {"PredefinedMetricType": "ASGCPUUtilization"}
                      }]
                    }
                  }
                }
              }
            }
            """;

    @Test
    void stepAndPredictiveSettingsReachThePoliciesAndAnUpdateRewritesThem() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-policy-settings-stack-" + suffix;
        String group = "cfn-policy-settings-group-" + suffix;

        createStack(stackName, TEMPLATE.formatted(group, "ChangeInCapacity", "Maximum", 2, 1, "ForecastAndScale", 300));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describePolicies(group)
            .body(containsString("<AdjustmentType>ChangeInCapacity</AdjustmentType>"))
            .body(containsString("<MetricAggregationType>Maximum</MetricAggregationType>"))
            .body(containsString("<MinAdjustmentMagnitude>2</MinAdjustmentMagnitude>"))
            .body(containsString("<StepAdjustments><member>"
                    + "<MetricIntervalLowerBound>0.0</MetricIntervalLowerBound>"
                    + "<MetricIntervalUpperBound>20.0</MetricIntervalUpperBound>"
                    + "<ScalingAdjustment>1</ScalingAdjustment></member>"
                    + "<member><MetricIntervalLowerBound>20.0</MetricIntervalLowerBound>"
                    + "<ScalingAdjustment>4</ScalingAdjustment></member></StepAdjustments>"))
            .body(containsString("<PredictiveScalingConfiguration><MetricSpecifications><member>"
                    + "<TargetValue>40.0</TargetValue>"
                    + "<PredefinedMetricPairSpecification>"
                    + "<PredefinedMetricType>ASGCPUUtilization</PredefinedMetricType>"
                    + "</PredefinedMetricPairSpecification></member></MetricSpecifications>"
                    + "<Mode>ForecastAndScale</Mode><SchedulingBufferTime>300</SchedulingBufferTime>"
                    + "<MaxCapacityBreachBehavior>IncreaseMaxCapacity</MaxCapacityBreachBehavior>"
                    + "<MaxCapacityBuffer>10</MaxCapacityBuffer></PredictiveScalingConfiguration>"));

        updateStack(stackName,
                TEMPLATE.formatted(group, "PercentChangeInCapacity", "Minimum", 5, 9, "ForecastOnly", 600));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describePolicies(group)
            .body(containsString("<AdjustmentType>PercentChangeInCapacity</AdjustmentType>"))
            .body(containsString("<MetricAggregationType>Minimum</MetricAggregationType>"))
            .body(containsString("<MinAdjustmentMagnitude>5</MinAdjustmentMagnitude>"))
            .body(containsString("<ScalingAdjustment>9</ScalingAdjustment>"))
            .body(containsString("<Mode>ForecastOnly</Mode>"))
            .body(containsString("<SchedulingBufferTime>600</SchedulingBufferTime>"))
            .body(not(containsString("<Mode>ForecastAndScale</Mode>")))
            .body(not(containsString("<MetricAggregationType>Maximum</MetricAggregationType>")));

        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        describePolicies(group).body(not(containsString("<PolicyType>")));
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

    private static ValidatableResponse describePolicies(String group) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", ASG_AUTH)
            .formParam("Action", "DescribePolicies")
            .formParam("AutoScalingGroupName", group)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
