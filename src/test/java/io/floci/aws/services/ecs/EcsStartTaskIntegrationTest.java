package io.floci.aws.services.ecs;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/** StartTask starts a task on each container instance that can take one and reports every other as a failure. */
@QuarkusTest
class EcsStartTaskIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000485";
    private static final String INSTANCES = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":container-instance/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anInstanceTheClusterDoesNotHaveIsMissingBesideTheTasksThatStart() {
        String cluster = cluster();
        String instance = instance(cluster);
        String other = instance(cluster());
        String unknown = UUID.randomUUID().toString();
        String unknownByArn = UUID.randomUUID().toString();

        startTask(cluster, unknown, instance, INSTANCES + cluster + "/" + unknownByArn, id(other)).statusCode(200)
                .body("tasks.containerInstanceArn", contains(instance))
                .body("failures.arn",
                        contains(INSTANCES + unknown, INSTANCES + unknownByArn, INSTANCES + id(other)))
                .body("failures.reason", contains("MISSING", "MISSING", "MISSING"));
        call("ListTasks", Map.of("cluster", cluster)).statusCode(200).body("taskArns.size()", equalTo(1));
    }

    @Test
    void anInstanceThatTakesNoTasksIsReportedWithItsStatus() {
        String cluster = cluster();
        String draining = instance(cluster);
        String inactive = instance(cluster);
        setStatus(cluster, draining, "DRAINING");
        call("DeregisterContainerInstance", Map.of("cluster", cluster, "containerInstance", inactive)).statusCode(200);

        startTask(cluster, draining, inactive).statusCode(200)
                .body("tasks", empty())
                .body("failures.arn", contains(INSTANCES + id(draining), INSTANCES + id(inactive)))
                .body("failures.reason", contains("DRAINING", "INACTIVE"));

        setStatus(cluster, draining, "ACTIVE");
        startTask(cluster, draining).statusCode(200)
                .body("tasks.containerInstanceArn", contains(draining)).body("failures", empty());
    }

    @Test
    void aReferenceThatIsRefusedStartsNoTaskOnTheOthers() {
        String cluster = cluster();
        String instance = instance(cluster);

        startTask(cluster, instance, instance(cluster())).statusCode(400)
                .body("__type", containsString("InvalidParameterException"))
                .body("message", equalTo("Invalid identifier: cluster identifiers mismatch"));
        startTask(cluster, instance, INSTANCES + "web").statusCode(400)
                .body("__type", containsString("InvalidParameterException"))
                .body("message", equalTo("instanceId length should be one of [32,36]"));

        call("ListTasks", Map.of("cluster", cluster)).statusCode(200).body("taskArns", empty());
    }

    @Test
    void aMissingInstanceIsNamedWithoutItsClusterWhenItsStatusIsReadOrChanged() {
        String cluster = cluster();
        String unknown = UUID.randomUUID().toString();
        Map<String, ?> request = Map.of("cluster", cluster, "containerInstances", List.of(unknown), "status", "ACTIVE");

        for (String action : List.of("DescribeContainerInstances", "UpdateContainerInstancesState")) {
            call(action, request).statusCode(200).body("containerInstances", empty())
                    .body("failures.arn", contains(INSTANCES + unknown)).body("failures.reason", contains("MISSING"));
        }
    }

    private ValidatableResponse startTask(String cluster, String... instances) {
        call("RegisterTaskDefinition", Map.of("family", "start-task", "containerDefinitions",
                List.of(Map.of("name", "runner", "image", "floci-test/runner:latest", "memory", 128))))
                .statusCode(200);
        ValidatableResponse started = call("StartTask", Map.of("cluster", cluster, "taskDefinition", "start-task",
                "containerInstances", List.of(instances)));
        List<String> tasks = started.extract().path("tasks.taskArn");
        if (tasks != null) {
            tasks.forEach(task -> cleanup.register(() -> call("StopTask", Map.of("cluster", cluster, "task", task))));
        }
        return started;
    }

    private String cluster() {
        String name = "start-task-" + UUID.randomUUID().toString().substring(0, 8);
        call("CreateCluster", Map.of("clusterName", name)).statusCode(200);
        cleanup.register(() -> call("DeleteCluster", Map.of("cluster", name)));
        return name;
    }

    private String instance(String cluster) {
        String arn = call("RegisterContainerInstance", Map.of("cluster", cluster)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> call("DeregisterContainerInstance",
                Map.of("cluster", cluster, "containerInstance", arn, "force", true)));
        return arn;
    }

    private static void setStatus(String cluster, String instance, String status) {
        call("UpdateContainerInstancesState",
                Map.of("cluster", cluster, "containerInstances", List.of(instance), "status", status)).statusCode(200);
    }

    private static String id(String instanceArn) {
        return instanceArn.substring(instanceArn.lastIndexOf('/') + 1);
    }

    private static ValidatableResponse call(String action, Map<String, ?> body) {
        return given()
                .header("X-Amz-Target", "AmazonEC2ContainerServiceV20141113." + action)
                .header("Authorization", auth(ACCOUNT, REGION, "ecs"))
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/")
                .then();
    }
}
