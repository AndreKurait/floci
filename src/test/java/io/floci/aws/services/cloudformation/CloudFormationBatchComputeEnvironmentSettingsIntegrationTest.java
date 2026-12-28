package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@QuarkusTest
class CloudFormationBatchComputeEnvironmentSettingsIntegrationTest {

    private static final String BATCH_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/batch/aws4_request";

    private static final String ENVIRONMENT_TEMPLATE = """
            {
              "Resources": {
                "Environment": {
                  "Type": "AWS::Batch::ComputeEnvironment",
                  "Properties": {
                    "ComputeEnvironmentName": "%s",
                    "Type": "UNMANAGED",
                    "Context": "%s",
                    "UnmanagedvCpus": %d,
                    "EcsSettings": {"ContainerInsights": "%s"},
                    "UpdatePolicy": {"TerminateJobsOnUpdate": %s, "JobExecutionTimeoutMinutes": %d}
                  }
                }%s
              }
            }
            """;

    private static final String EKS_TEMPLATE = """
            {
              "Resources": {
                "Environment": {
                  "Type": "AWS::Batch::ComputeEnvironment",
                  "Properties": {
                    "ComputeEnvironmentName": "%s",
                    "Type": "MANAGED",
                    "ComputeResources": {
                      "Type": "EC2",
                      "MinvCpus": 0,
                      "MaxvCpus": 4,
                      "InstanceTypes": ["m5.large"],
                      "Subnets": ["subnet-local"],
                      "SecurityGroupIds": ["sg-local"],
                      "InstanceRole": "arn:aws:iam::000000000000:instance-profile/batch"
                    },
                    "EksConfiguration": {
                      "EksClusterArn": "arn:aws:eks:us-east-1:000000000000:cluster/batch-cluster",
                      "KubernetesNamespace": "batch",
                      "AccessEntry": {"DesiredState": "%s"}
                    }
                  }
                }
              }
            }
            """;

    /** An environment that CloudFormation names, and a job queue that uses it. */
    private static final String INSTANCES_TEMPLATE = """
            {
              "Parameters": {"Cpus": {"Type": "Number", "Default": 4}},
              "Resources": {
                "Environment": {
                  "Type": "AWS::Batch::ComputeEnvironment",
                  "Properties": {
                    "Type": "MANAGED",
                    "ReplaceComputeEnvironment": %s,
                    "ComputeResources": {
                      "Type": "EC2",
                      "MaxvCpus": {"Ref": "Cpus"},
                      "InstanceTypes": ["m5.large"],
                      "Subnets": ["%s"],
                      "SecurityGroupIds": ["sg-local"],
                      "InstanceRole": "arn:aws:iam::000000000000:instance-profile/batch",
                      "LaunchTemplate": {"LaunchTemplateName": "batch", "Version": "$Latest"},
                      "Tags": {"Team": "Red"}
                    }
                  }
                },
                "Queue": {
                  "Type": "AWS::Batch::JobQueue",
                  "Properties": {
                    "JobQueueName": "%s",
                    "Priority": 1,
                    "ComputeEnvironmentOrder": [{"Order": 1, "ComputeEnvironment": {"Ref": "Environment"}}]
                  }
                }%s
              }
            }
            """;

    private static final String NESTED_FAILURE = """
            ,
                "Nested": {
                  "Type": "AWS::CloudFormation::Stack",
                  "DependsOn": "Environment",
                  "Properties": {}
                }""";

    private static String environmentTemplate(String name, String context, int cpus, String insights,
                                              boolean terminate, int timeout, boolean failing) {
        return ENVIRONMENT_TEMPLATE.formatted(name, context, cpus, insights, terminate, timeout,
                failing ? NESTED_FAILURE : "");
    }

    @Test
    void theContextCpusEcsSettingsAndUpdatePolicyReachTheEnvironmentAndAnUpdateChangesThemInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-ce-" + suffix;
        String stackName = "cfn-ce-stack-" + suffix;

        createStack(stackName, environmentTemplate(name, "team-a", 8, "ENHANCED", true, 60, false));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        String arn = describeEnvironment(name)
            .body("computeEnvironments[0].context", equalTo("team-a"))
            .body("computeEnvironments[0].unmanagedvCpus", equalTo(8))
            .body("computeEnvironments[0].ecsSettings.containerInsights", equalTo("ENHANCED"))
            .body("computeEnvironments[0].updatePolicy.terminateJobsOnUpdate", equalTo(true))
            .body("computeEnvironments[0].updatePolicy.jobExecutionTimeoutMinutes", equalTo(60))
            .extract().path("computeEnvironments[0].computeEnvironmentArn");

        updateStack(stackName, environmentTemplate(name, "team-b", 16, "DISABLED", false, 120, false));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeEnvironment(name)
            .body("computeEnvironments[0].computeEnvironmentArn", equalTo(arn))
            .body("computeEnvironments[0].context", equalTo("team-b"))
            .body("computeEnvironments[0].unmanagedvCpus", equalTo(16))
            .body("computeEnvironments[0].ecsSettings.containerInsights", equalTo("DISABLED"))
            .body("computeEnvironments[0].updatePolicy.terminateJobsOnUpdate", equalTo(false))
            .body("computeEnvironments[0].updatePolicy.jobExecutionTimeoutMinutes", equalTo(120));

        deleteStack(stackName);
    }

    @Test
    void aFailedUpdatePutsTheSettingsBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-ce-rb-" + suffix;
        String stackName = "cfn-ce-rb-stack-" + suffix;

        createStack(stackName, environmentTemplate(name, "team-a", 8, "ENHANCED", true, 60, false));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        // The nested stack cannot provision and depends on the environment, so the environment's
        // in-place update commits first and the failure lands after it.
        updateStack(stackName, environmentTemplate(name, "team-b", 16, "DISABLED", false, 120, true));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        describeEnvironment(name)
            .body("computeEnvironments[0].context", equalTo("team-a"))
            .body("computeEnvironments[0].unmanagedvCpus", equalTo(8))
            .body("computeEnvironments[0].ecsSettings.containerInsights", equalTo("ENHANCED"))
            .body("computeEnvironments[0].updatePolicy.terminateJobsOnUpdate", equalTo(true))
            .body("computeEnvironments[0].updatePolicy.jobExecutionTimeoutMinutes", equalTo(60));

        deleteStack(stackName);
    }

    @Test
    void anEksConfigurationIsStoredAndAnUpdateChangesItsAccessEntry() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-ce-eks-" + suffix;
        String stackName = "cfn-ce-eks-stack-" + suffix;

        createStack(stackName, EKS_TEMPLATE.formatted(name, "ENABLED"));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeEnvironment(name)
            .body("computeEnvironments[0].eksConfiguration.eksClusterArn",
                    equalTo("arn:aws:eks:us-east-1:000000000000:cluster/batch-cluster"))
            .body("computeEnvironments[0].eksConfiguration.kubernetesNamespace", equalTo("batch"))
            .body("computeEnvironments[0].eksConfiguration.accessEntry.desiredState", equalTo("ENABLED"));

        updateStack(stackName, EKS_TEMPLATE.formatted(name, "DISABLED"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeEnvironment(name)
            .body("computeEnvironments[0].eksConfiguration.kubernetesNamespace", equalTo("batch"))
            .body("computeEnvironments[0].eksConfiguration.accessEntry.desiredState", equalTo("DISABLED"));

        deleteStack(stackName);
    }

    @Test
    void otherSubnetsReplaceTheEnvironmentThatTheQueueUses() {
        String queue = "cfn-ce-queue-" + Long.toString(System.nanoTime(), 36);
        String stackName = "stack-" + queue;
        createStack(stackName, INSTANCES_TEMPLATE.formatted("true", "subnet-a", queue, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String first = environmentOf(queue);
        describeEnvironment(first)
            .body("computeEnvironments[0].computeResources.type", equalTo("EC2"))
            .body("computeEnvironments[0].computeResources.maxvCpus", equalTo(4))
            .body("computeEnvironments[0].computeResources.subnets", equalTo(List.of("subnet-a")))
            .body("computeEnvironments[0].computeResources.launchTemplate.launchTemplateName", equalTo("batch"))
            .body("computeEnvironments[0].computeResources.tags", equalTo(Map.of("Team", "Red")));

        updateStack(stackName, INSTANCES_TEMPLATE.formatted("true", "subnet-b", queue, NESTED_FAILURE));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, environmentOf(queue));

        updateStack(stackName, INSTANCES_TEMPLATE.formatted("true", "subnet-b", queue, ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        String second = environmentOf(queue);
        assertNotEquals(first, second);
        describeEnvironment(second)
            .body("computeEnvironments[0].computeResources.subnets", equalTo(List.of("subnet-b")));
        describeEnvironments(first).body("computeEnvironments", hasSize(0));
        deleteStack(stackName);
        describeEnvironments(second).body("computeEnvironments", hasSize(0));
    }

    @Test
    void otherSubnetsChangeAnEnvironmentThatIsNotToBeReplaced() {
        String queue = "cfn-ce-kept-" + Long.toString(System.nanoTime(), 36);
        String stackName = "stack-" + queue;
        createStack(stackName, INSTANCES_TEMPLATE.formatted("false", "subnet-a", queue, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String environment = environmentOf(queue);

        updateStack(stackName, INSTANCES_TEMPLATE.formatted("false", "subnet-b", queue, NESTED_FAILURE));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        describeEnvironment(environment)
            .body("computeEnvironments[0].computeResources.subnets", equalTo(List.of("subnet-a")));

        updateStack(stackName, INSTANCES_TEMPLATE.formatted("false", "subnet-b", queue, ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        assertEquals(environment, environmentOf(queue));
        describeEnvironment(environment)
            .body("computeEnvironments[0].computeResources.subnets", equalTo(List.of("subnet-b")))
            .body("computeEnvironments[0].computeResources.size()", equalTo(8));
        deleteStack(stackName);
    }

    private static String environmentOf(String queue) {
        return givenBatchJson("{\"jobQueues\":[\"%s\"]}".formatted(queue)).post("/v1/describejobqueues")
                .then().statusCode(200).extract().path("jobQueues[0].computeEnvironmentOrder[0].computeEnvironment");
    }

    private static ValidatableResponse describeEnvironment(String name) {
        return describeEnvironments(name).body("computeEnvironments", hasSize(1));
    }

    private static ValidatableResponse describeEnvironments(String name) {
        return givenBatchJson("{\"computeEnvironments\":[\"%s\"]}".formatted(name))
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200);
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
