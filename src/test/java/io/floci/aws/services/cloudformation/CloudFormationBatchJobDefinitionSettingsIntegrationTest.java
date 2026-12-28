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
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudFormationBatchJobDefinitionSettingsIntegrationTest {

    private static final String BATCH_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/batch/aws4_request";

    private static final String CONSUMABLE_ARN =
            "arn:aws:batch:us-east-1:000000000000:consumable-resource/licenses";

    private static final String ECS_TEMPLATE = """
            {
              "Resources": {
                "Definition": {
                  "Type": "AWS::Batch::JobDefinition",
                  "Properties": {
                    "JobDefinitionName": "%s",
                    "Type": "container",
                    "SchedulingPriority": %d,
                    "PropagateTags": true,
                    "EcsProperties": {
                      "TaskProperties": [{
                        "Containers": [{
                          "Name": "main",
                          "Image": "%s",
                          "Essential": true
                        }]
                      }]
                    },
                    "ConsumableResourceProperties": {
                      "ConsumableResourceList": [{"ConsumableResource": "%s", "Quantity": 2}]
                    }
                  }
                }
              }
            }
            """;

    private static final String EKS_TEMPLATE = """
            {
              "Resources": {
                "Definition": {
                  "Type": "AWS::Batch::JobDefinition",
                  "Properties": {
                    "JobDefinitionName": "%s",
                    "Type": "container",
                    "EksProperties": {
                      "PodProperties": {
                        "Containers": [{
                          "Name": "main",
                          "Image": "public.ecr.aws/example/pod:latest",
                          "Resources": {"Limits": {"cpu": "1", "memory": "1Gi"}}
                        }],
                        "Metadata": {"Labels": {"Team": "ml", "cost-center": "42"}}
                      }
                    }
                  }
                }
              }
            }
            """;

    private static final String MULTINODE_TEMPLATE = """
            {
              "Resources": {
                "Definition": {
                  "Type": "AWS::Batch::JobDefinition",
                  "Properties": {
                    "JobDefinitionName": "%s",
                    "Type": "multinode",
                    "NodeProperties": {
                      "NumNodes": %d,
                      "MainNode": 0,
                      "NodeRangeProperties": [{
                        "TargetNodes": "0:",
                        "Container": {
                          "Image": "public.ecr.aws/example/mpi:latest",
                          "Vcpus": 1,
                          "Memory": 512
                        }
                      }]
                    }
                  }
                }
              }
            }
            """;

    private static final String RETENTION_TEMPLATE = """
            {
              "Resources": {
                "Definition": {
                  "Type": "AWS::Batch::JobDefinition",
                  "Properties": {
                    "JobDefinitionName": "%s",
                    "Type": "container",
                    "ResourceRetentionPolicy": {"SkipDeregisterOnUpdate": %s},
                    "ContainerProperties": {
                      "Image": "%s",
                      "ResourceRequirements": [
                        {"Type": "VCPU", "Value": "1"},
                        {"Type": "MEMORY", "Value": "512"}
                      ]
                    }
                  }
                }
              }
            }
            """;

    private static final String CONTAINER_TEMPLATE = """
            {
              "Parameters": {
                "Soft": {"Type": "Number", "Default": "1024"},
                "Locked": {"Type": "String", "Default": "true"}
              },
              "Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
              "Resources": {
                "Definition": {
                  "Type": "AWS::Batch::JobDefinition",
                  "Properties": {
                    "JobDefinitionName": "%s",
                    "Type": "container",
                    "RetryStrategy": {
                      "Attempts": "3",
                      "EvaluateOnExit": [{"OnStatusReason": "Host EC2*", "Action": "RETRY"}]
                    },
                    "Timeout": {"AttemptDurationSeconds": "120"},
                    "ContainerProperties": {
                      "Image": "public.ecr.aws/example/job:1",
                      "Command": ["run", 3],
                      "User": "1000",
                      "Privileged": false,
                      "ReadonlyRootFilesystem": {"Ref": "Locked"},
                      "JobRoleArn": {"Fn::If": ["Never", "arn:aws:iam::000000000000:role/job",
                          {"Ref": "AWS::NoValue"}]},
                      "ResourceRequirements": [
                        {"Type": "VCPU", "Value": 1},
                        {"Type": "MEMORY", "Value": "512"}
                      ],
                      "Environment": [{"Name": "RETRIES", "Value": 3}, {"Name": "DRY_RUN", "Value": true}],
                      "Volumes": [{"Name": "data", "Host": {"SourcePath": "/srv/data"}}],
                      "MountPoints": [{"SourceVolume": "data", "ContainerPath": "/data", "ReadOnly": "true"}],
                      "Ulimits": [{"Name": "nofile", "SoftLimit": {"Ref": "Soft"}, "HardLimit": 4096}],
                      "Secrets": [{"Name": "TOKEN", "ValueFrom": "token"}],
                      "LinuxParameters": {
                        "InitProcessEnabled": "true",
                        "Tmpfs": [{"ContainerPath": "/scratch", "Size": "32", "MountOptions": ["noexec"]}]
                      },
                      "LogConfiguration": {
                        "LogDriver": "awslogs",
                        "Options": {"awslogs-group": "jobs", "awslogs-stream-prefix": "Nightly"}
                      },
                      "RuntimePlatform": {"CpuArchitecture": "ARM64"}
                    }
                  }
                }
              }
            }
            """;

    @Test
    void ecsPropertiesConsumableResourcesPriorityAndTagPropagationReachTheDefinitionAndTheNextRevision() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-jd-ecs-" + suffix;
        String stackName = "cfn-jd-ecs-stack-" + suffix;

        createStack(stackName, ECS_TEMPLATE.formatted(name, 5, "public.ecr.aws/example/one:1", CONSUMABLE_ARN));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeDefinitions(name, 1)
            .body("jobDefinitions[0].revision", equalTo(1))
            .body("jobDefinitions[0].schedulingPriority", equalTo(5))
            .body("jobDefinitions[0].propagateTags", equalTo(true))
            .body("jobDefinitions[0].ecsProperties.taskProperties", hasSize(1))
            .body("jobDefinitions[0].ecsProperties.taskProperties[0].containers[0].image",
                    equalTo("public.ecr.aws/example/one:1"))
            .body("jobDefinitions[0].ecsProperties.taskProperties[0].containers[0].name", equalTo("main"))
            .body("jobDefinitions[0].consumableResourceProperties.consumableResourceList[0].consumableResource",
                    equalTo(CONSUMABLE_ARN))
            .body("jobDefinitions[0].consumableResourceProperties.consumableResourceList[0].quantity", equalTo(2))
            .body("jobDefinitions[0].containerProperties", nullValue());

        updateStack(stackName, ECS_TEMPLATE.formatted(name, 7, "public.ecr.aws/example/two:2", CONSUMABLE_ARN));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeDefinitions(name, 2)
            .body("jobDefinitions[0].schedulingPriority", equalTo(5))
            .body("jobDefinitions[0].status", equalTo("INACTIVE"))
            .body("jobDefinitions[1].revision", equalTo(2))
            .body("jobDefinitions[1].status", equalTo("ACTIVE"))
            .body("jobDefinitions[1].schedulingPriority", equalTo(7))
            .body("jobDefinitions[1].propagateTags", equalTo(true))
            .body("jobDefinitions[1].ecsProperties.taskProperties[0].containers[0].image",
                    equalTo("public.ecr.aws/example/two:2"))
            .body("jobDefinitions[1].consumableResourceProperties.consumableResourceList[0].quantity",
                    equalTo(2));

        deleteStack(stackName);
    }

    @Test
    void theContainerAndTheRetryRulesReachTheDefinitionUnderTheNamesAndInTheTypesOfTheApi() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-jd-container-" + suffix;
        String stackName = "cfn-jd-container-stack-" + suffix;

        createStack(stackName, CONTAINER_TEMPLATE.formatted(name));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        Map<String, Object> definition = describeDefinitions(name, 1).extract().path("jobDefinitions[0]");
        assertEquals(Map.ofEntries(
                Map.entry("image", "public.ecr.aws/example/job:1"),
                Map.entry("command", List.of("run", "3")),
                Map.entry("user", "1000"),
                Map.entry("privileged", false),
                Map.entry("readonlyRootFilesystem", true),
                Map.entry("resourceRequirements", List.of(Map.of("type", "VCPU", "value", "1"),
                        Map.of("type", "MEMORY", "value", "512"))),
                Map.entry("environment", List.of(Map.of("name", "RETRIES", "value", "3"),
                        Map.of("name", "DRY_RUN", "value", "true"))),
                Map.entry("volumes", List.of(Map.of("name", "data", "host", Map.of("sourcePath", "/srv/data")))),
                Map.entry("mountPoints", List.of(Map.of("sourceVolume", "data", "containerPath", "/data",
                        "readOnly", true))),
                Map.entry("ulimits", List.of(Map.of("name", "nofile", "softLimit", 1024, "hardLimit", 4096))),
                Map.entry("secrets", List.of(Map.of("name", "TOKEN", "valueFrom", "token"))),
                Map.entry("linuxParameters", Map.of("initProcessEnabled", true,
                        "tmpfs", List.of(Map.of("containerPath", "/scratch", "size", 32,
                                "mountOptions", List.of("noexec"))))),
                Map.entry("logConfiguration", Map.of("logDriver", "awslogs",
                        "options", Map.of("awslogs-group", "jobs", "awslogs-stream-prefix", "Nightly"))),
                Map.entry("runtimePlatform", Map.of("cpuArchitecture", "ARM64"))),
                definition.get("containerProperties"));
        assertEquals(Map.of("attempts", 3, "evaluateOnExit",
                        List.of(Map.of("onStatusReason", "Host EC2*", "action", "RETRY"))),
                definition.get("retryStrategy"));
        assertEquals(Map.of("attemptDurationSeconds", 120), definition.get("timeout"));

        deleteStack(stackName);
    }

    @Test
    void eksPropertiesKeepTheNamesOfTheirLabelsAndLimits() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-jd-eks-" + suffix;
        String stackName = "cfn-jd-eks-stack-" + suffix;

        createStack(stackName, EKS_TEMPLATE.formatted(name));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeDefinitions(name, 1)
            .body("jobDefinitions[0].eksProperties.podProperties.containers[0].image",
                    equalTo("public.ecr.aws/example/pod:latest"))
            .body("jobDefinitions[0].eksProperties.podProperties.containers[0].resources.limits.cpu",
                    equalTo("1"))
            .body("jobDefinitions[0].eksProperties.podProperties.containers[0].resources.limits.memory",
                    equalTo("1Gi"))
            .body("jobDefinitions[0].eksProperties.podProperties.metadata.labels.Team", equalTo("ml"))
            .body("jobDefinitions[0].eksProperties.podProperties.metadata.labels.'cost-center'", equalTo("42"));

        deleteStack(stackName);
    }

    @Test
    void nodePropertiesMakeAMultinodeDefinitionAndAnUpdateWidensIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-jd-mn-" + suffix;
        String stackName = "cfn-jd-mn-stack-" + suffix;

        createStack(stackName, MULTINODE_TEMPLATE.formatted(name, 2));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        describeDefinitions(name, 1)
            .body("jobDefinitions[0].type", equalTo("multinode"))
            .body("jobDefinitions[0].nodeProperties.numNodes", equalTo(2))
            .body("jobDefinitions[0].nodeProperties.mainNode", equalTo(0))
            .body("jobDefinitions[0].nodeProperties.nodeRangeProperties[0].targetNodes", equalTo("0:"))
            .body("jobDefinitions[0].nodeProperties.nodeRangeProperties[0].container.image",
                    equalTo("public.ecr.aws/example/mpi:latest"))
            .body("jobDefinitions[0].nodeProperties.nodeRangeProperties[0].container.vcpus", equalTo(1))
            .body("jobDefinitions[0].nodeProperties.nodeRangeProperties[0].container.memory", equalTo(512));

        updateStack(stackName, MULTINODE_TEMPLATE.formatted(name, 4));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        describeDefinitions(name, 2)
            .body("jobDefinitions[1].revision", equalTo(2))
            .body("jobDefinitions[1].nodeProperties.numNodes", equalTo(4));

        deleteStack(stackName);
    }

    @Test
    void anUpdateThatDoesNotSkipDeregisterRetiresThePriorRevisionAndOneThatSkipsKeepsIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String retiredName = "cfn-jd-retire-" + suffix;
        String keptName = "cfn-jd-keep-" + suffix;
        String retiredStack = "cfn-jd-retire-stack-" + suffix;
        String keptStack = "cfn-jd-keep-stack-" + suffix;

        createStack(retiredStack, RETENTION_TEMPLATE.formatted(retiredName, "false", "public.ecr.aws/example/a:1"));
        createStack(keptStack, RETENTION_TEMPLATE.formatted(keptName, "true", "public.ecr.aws/example/b:1"));
        CfnStackWaits.awaitStatus(retiredStack, "CREATE_COMPLETE");
        CfnStackWaits.awaitStatus(keptStack, "CREATE_COMPLETE");

        updateStack(retiredStack, RETENTION_TEMPLATE.formatted(retiredName, "false", "public.ecr.aws/example/a:2"));
        updateStack(keptStack, RETENTION_TEMPLATE.formatted(keptName, "true", "public.ecr.aws/example/b:2"));
        CfnStackWaits.awaitStatus(retiredStack, "UPDATE_COMPLETE");
        CfnStackWaits.awaitStatus(keptStack, "UPDATE_COMPLETE");

        describeDefinitions(retiredName, 2)
            .body("jobDefinitions[0].revision", equalTo(1))
            .body("jobDefinitions[0].status", equalTo("INACTIVE"))
            .body("jobDefinitions[1].revision", equalTo(2))
            .body("jobDefinitions[1].status", equalTo("ACTIVE"));
        describeDefinitions(keptName, 2)
            .body("jobDefinitions[0].status", equalTo("ACTIVE"))
            .body("jobDefinitions[1].status", equalTo("ACTIVE"));

        deleteStack(retiredStack);
        deleteStack(keptStack);
    }

    private static ValidatableResponse describeDefinitions(String name, int count) {
        return givenBatchJson("{\"jobDefinitionName\":\"%s\"}".formatted(name))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions", hasSize(count));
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
