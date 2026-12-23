package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class CloudFormationBatchJobQueueSettingsIntegrationTest {

    private static final String BATCH_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/batch/aws4_request";

    private static final String QUEUE_TEMPLATE = """
            {
              "Resources": {
                "Compute": {
                  "Type": "AWS::Batch::ComputeEnvironment",
                  "Properties": {
                    "ComputeEnvironmentName": "%s",
                    "Type": "MANAGED",
                    "ComputeResources": {
                      "Type": "FARGATE",
                      "MaxvCpus": 4,
                      "Subnets": ["subnet-local"],
                      "SecurityGroupIds": ["sg-local"]
                    }
                  }
                },
                "Queue": {
                  "Type": "AWS::Batch::JobQueue",
                  "Properties": {
                    "JobQueueName": "%s",
                    "Priority": 1,
                    "SchedulingPolicyArn": "%s",
                    "ComputeEnvironmentOrder": [{"Order": 1, "ComputeEnvironment": {"Ref": "Compute"}}],
                    "JobStateTimeLimitActions": [{
                      "Action": "%s",
                      "MaxTimeSeconds": %d,
                      "Reason": "%s",
                      "State": "RUNNABLE"
                    }]
                  }
                }%s
              }
            }
            """;

    private static final String NESTED_FAILURE = """
            ,
                "Nested": {
                  "Type": "AWS::CloudFormation::Stack",
                  "DependsOn": "Queue",
                  "Properties": {}
                }""";

    private static String queueTemplate(String computeName, String queueName, String policyArn,
                                        String action, int seconds, String reason, boolean failing) {
        return QUEUE_TEMPLATE.formatted(computeName, queueName, policyArn, action, seconds, reason,
                failing ? NESTED_FAILURE : "");
    }

    private static String trainingTemplate(String queueName, String serviceEnvironments) {
        return """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::Batch::JobQueue",
                      "Properties": {
                        "JobQueueName": "%s",
                        "JobQueueType": "SAGEMAKER_TRAINING",
                        "Priority": 1,
                        "ServiceEnvironmentOrder": %s
                      }
                    }
                  }
                }
                """.formatted(queueName, serviceEnvironments);
    }

    @Test
    void schedulingPolicyAndTimeLimitActionsReachTheQueueAndAnUpdateRewritesThem() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String computeName = "cfn-jq-ce-" + suffix;
        String queueName = "cfn-jq-queue-" + suffix;
        String stackName = "cfn-jq-stack-" + suffix;
        String policyArn = createSchedulingPolicy("cfn-jq-policy-" + suffix);

        createStack(stackName, queueTemplate(computeName, queueName, policyArn, "CANCEL", 900, "waited", false));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeQueue(queueName)
            .body("jobQueues[0].schedulingPolicyArn", equalTo(policyArn))
            .body("jobQueues[0].jobStateTimeLimitActions", hasSize(1))
            .body("jobQueues[0].jobStateTimeLimitActions[0].action", equalTo("CANCEL"))
            .body("jobQueues[0].jobStateTimeLimitActions[0].maxTimeSeconds", equalTo(900))
            .body("jobQueues[0].jobStateTimeLimitActions[0].reason", equalTo("waited"))
            .body("jobQueues[0].jobStateTimeLimitActions[0].state", equalTo("RUNNABLE"));

        updateStack(stackName, queueTemplate(computeName, queueName, policyArn, "TERMINATE", 1200, "stuck", false));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeQueue(queueName)
            .body("jobQueues[0].schedulingPolicyArn", equalTo(policyArn))
            .body("jobQueues[0].jobStateTimeLimitActions", hasSize(1))
            .body("jobQueues[0].jobStateTimeLimitActions[0].action", equalTo("TERMINATE"))
            .body("jobQueues[0].jobStateTimeLimitActions[0].maxTimeSeconds", equalTo(1200))
            .body("jobQueues[0].jobStateTimeLimitActions[0].reason", equalTo("stuck"));

        deleteStack(stackName);
    }

    @Test
    void aFailedUpdatePutsTheTimeLimitActionsBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String computeName = "cfn-jq-rb-ce-" + suffix;
        String queueName = "cfn-jq-rb-queue-" + suffix;
        String stackName = "cfn-jq-rb-stack-" + suffix;
        String policyArn = createSchedulingPolicy("cfn-jq-rb-policy-" + suffix);

        createStack(stackName, queueTemplate(computeName, queueName, policyArn, "CANCEL", 900, "waited", false));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        // The nested stack cannot provision and depends on the queue, so the queue's in-place update
        // commits first and the failure lands after it.
        updateStack(stackName, queueTemplate(computeName, queueName, policyArn, "TERMINATE", 1200, "stuck", true));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        describeQueue(queueName)
            .body("jobQueues[0].jobStateTimeLimitActions[0].action", equalTo("CANCEL"))
            .body("jobQueues[0].jobStateTimeLimitActions[0].maxTimeSeconds", equalTo(900))
            .body("jobQueues[0].jobStateTimeLimitActions[0].reason", equalTo("waited"));

        deleteStack(stackName);
    }

    @Test
    void serviceEnvironmentOrderReachesATrainingQueueAndAnUpdateRewritesIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String queueName = "cfn-jq-training-" + suffix;
        String stackName = "cfn-jq-training-stack-" + suffix;

        createStack(stackName, trainingTemplate(queueName, "[{\"Order\": 1, \"ServiceEnvironment\": \"se-one\"}]"));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeQueue(queueName)
            .body("jobQueues[0].jobQueueType", equalTo("SAGEMAKER_TRAINING"))
            .body("jobQueues[0].serviceEnvironmentOrder", hasSize(1))
            .body("jobQueues[0].serviceEnvironmentOrder[0].order", equalTo(1))
            .body("jobQueues[0].serviceEnvironmentOrder[0].serviceEnvironment", equalTo("se-one"));

        updateStack(stackName, trainingTemplate(queueName,
                "[{\"Order\": 1, \"ServiceEnvironment\": \"se-two\"}, {\"Order\": 2, \"ServiceEnvironment\": \"se-one\"}]"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeQueue(queueName)
            .body("jobQueues[0].serviceEnvironmentOrder", hasSize(2))
            .body("jobQueues[0].serviceEnvironmentOrder[0].serviceEnvironment", equalTo("se-two"))
            .body("jobQueues[0].serviceEnvironmentOrder[1].order", equalTo(2));

        deleteStack(stackName);
    }

    private static String createSchedulingPolicy(String name) {
        return givenBatchJson("{\"name\":\"%s\"}".formatted(name))
        .when()
            .post("/v1/createschedulingpolicy")
        .then()
            .statusCode(200)
            .body("arn", notNullValue())
            .extract().path("arn");
    }

    private static ValidatableResponse describeQueue(String queueName) {
        return givenBatchJson("{\"jobQueues\":[\"%s\"]}".formatted(queueName))
        .when()
            .post("/v1/describejobqueues")
        .then()
            .statusCode(200)
            .body("jobQueues", hasSize(1));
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

    private static RequestSpecification givenBatchJson(String body) {
        return given()
                .header("Authorization", BATCH_AUTH)
                .contentType("application/json")
                .body(body);
    }
}
