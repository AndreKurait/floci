package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ConsumableResourceRequirement;
import software.amazon.awssdk.services.batch.model.EksPodProperties;
import software.amazon.awssdk.services.batch.model.JobDefinition;
import software.amazon.awssdk.services.batch.model.NodeProperties;
import software.amazon.awssdk.services.batch.model.TaskContainerProperties;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class CloudFormationBatchJobDefinitionSettingsIntegrationTest {

    private static final String CONSUMABLE_ARN =
            "arn:aws:batch:us-east-1:000000000000:consumable-resource/licenses";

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

    /** Its job definition has its name. */
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-jd");

    @Test
    void ecsPropertiesConsumableResourcesPriorityAndTagPropagationReachTheDefinitionAndTheNextRevision() {
        stack.create(ecs(5, "public.ecr.aws/example/one:1"));
        assertEcs(definitions(1).getFirst(), 1, "ACTIVE", 5, "public.ecr.aws/example/one:1");
        stack.update(ecs(7, "public.ecr.aws/example/two:2"), "UPDATE_COMPLETE");
        List<JobDefinition> revisions = definitions(2);
        assertEcs(revisions.getFirst(), 1, "INACTIVE", 5, "public.ecr.aws/example/one:1");
        assertEcs(revisions.getLast(), 2, "ACTIVE", 7, "public.ecr.aws/example/two:2");
    }

    /** Read as JSON, since the SDK takes a number for a text. */
    @Test
    void theContainerAndTheRetryRulesReachTheDefinitionUnderTheNamesAndInTheTypesOfTheApi() {
        stack.create(CONTAINER_TEMPLATE.formatted(stack.name()));
        Map<String, Object> definition = given().header("Authorization", auth("test", "batch"))
                .contentType("application/json").body(Map.of("jobDefinitionName", stack.name()))
                .post("/v1/describejobdefinitions").then().statusCode(200).extract().path("jobDefinitions[0]");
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
    }

    @Test
    void eksPropertiesKeepTheNamesOfTheirLabelsAndLimits() {
        stack.create(template("container", """
                "EksProperties": {"PodProperties": {
                  "Containers": [{"Name": "main", "Image": "public.ecr.aws/example/pod:latest",
                    "Resources": {"Limits": {"cpu": "1", "memory": "1Gi"}}}],
                  "Metadata": {"Labels": {"Team": "ml", "cost-center": "42"}}}}"""));
        EksPodProperties pod = definitions(1).getFirst().eksProperties().podProperties();
        assertEquals("public.ecr.aws/example/pod:latest", pod.containers().getFirst().image());
        assertEquals(Map.of("cpu", "1", "memory", "1Gi"), pod.containers().getFirst().resources().limits());
        assertEquals(Map.of("Team", "ml", "cost-center", "42"), pod.metadata().labels());
    }

    @Test
    void nodePropertiesMakeAMultinodeDefinitionAndAnUpdateWidensIt() {
        stack.create(multinode(2));
        JobDefinition first = definitions(1).getFirst();
        assertEquals("multinode", first.type());
        assertEquals(NodeProperties.builder().numNodes(2).mainNode(0).nodeRangeProperties(range -> range
                .targetNodes("0:").container(container -> container.image("public.ecr.aws/example/mpi:latest")
                        .vcpus(1).memory(512))).build(), first.nodeProperties());
        stack.update(multinode(4), "UPDATE_COMPLETE");
        JobDefinition second = definitions(2).getLast();
        assertEquals(2, second.revision());
        assertEquals(4, second.nodeProperties().numNodes());
    }

    @ParameterizedTest
    @CsvSource({"false, INACTIVE", "true, ACTIVE"})
    void anUpdateRetiresThePriorRevisionUnlessItSkipsDeregister(boolean skips, String prior) {
        stack.create(retained(skips, "public.ecr.aws/example/a:1"));
        stack.update(retained(skips, "public.ecr.aws/example/a:2"), "UPDATE_COMPLETE");
        List<JobDefinition> revisions = definitions(2);
        assertEquals(List.of(1, 2), revisions.stream().map(JobDefinition::revision).toList());
        assertEquals(List.of(prior, "ACTIVE"), revisions.stream().map(JobDefinition::status).toList());
    }

    private List<JobDefinition> definitions(int count) {
        List<JobDefinition> found = stack.client(BatchClient.builder())
                .describeJobDefinitions(request -> request.jobDefinitionName(stack.name())).jobDefinitions();
        assertEquals(count, found.size());
        return found;
    }

    private static void assertEcs(JobDefinition definition, int revision, String status, int priority, String image) {
        assertEquals(revision, definition.revision());
        assertEquals(status, definition.status());
        assertEquals(priority, definition.schedulingPriority());
        assertEquals(true, definition.propagateTags());
        assertEquals(1, definition.ecsProperties().taskProperties().size());
        TaskContainerProperties container =
                definition.ecsProperties().taskProperties().getFirst().containers().getFirst();
        assertEquals("main", container.name());
        assertEquals(image, container.image());
        assertEquals(List.of(ConsumableResourceRequirement.builder().consumableResource(CONSUMABLE_ARN).quantity(2L)
                .build()), definition.consumableResourceProperties().consumableResourceList());
        assertNull(definition.containerProperties());
    }

    private String ecs(int priority, String image) {
        return template("container", """
                "SchedulingPriority": %d, "PropagateTags": true, "EcsProperties": {"TaskProperties": [
                  {"Containers": [{"Name": "main", "Image": "%s", "Essential": true}]}]},
                "ConsumableResourceProperties": {"ConsumableResourceList": [
                  {"ConsumableResource": "%s", "Quantity": 2}]}"""
                .formatted(priority, image, CONSUMABLE_ARN));
    }

    private String multinode(int nodes) {
        return template("multinode", """
                "NodeProperties": {"NumNodes": %d, "MainNode": 0, "NodeRangeProperties": [{"TargetNodes": "0:",
                  "Container": {"Image": "public.ecr.aws/example/mpi:latest", "Vcpus": 1, "Memory": 512}}]}"""
                .formatted(nodes));
    }

    private String retained(boolean skips, String image) {
        return template("container", """
                "ResourceRetentionPolicy": {"SkipDeregisterOnUpdate": %s},
                "ContainerProperties": {"Image": "%s", "ResourceRequirements": [
                  {"Type": "VCPU", "Value": "1"}, {"Type": "MEMORY", "Value": "512"}]}""".formatted(skips, image));
    }

    private String template(String type, String more) {
        return """
                {"Resources": {"Definition": {"Type": "AWS::Batch::JobDefinition", "Properties": {
                  "JobDefinitionName": "%s", "Type": "%s", %s}}}}""".formatted(stack.name(), type, more);
    }
}
