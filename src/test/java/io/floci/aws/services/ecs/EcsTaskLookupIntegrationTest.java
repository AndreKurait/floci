package io.floci.aws.services.ecs;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * A task is found by its id or its whole ARN in the cluster the request names, or the default one, and only there: the
 * same id sent from another account or Region, or with another cluster, names a task that does not exist.
 */
@QuarkusTest
class EcsTaskLookupIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "us-west-2";
    private static final String ACCOUNT = "000000000481";
    private static final String OTHER_ACCOUNT = "000000000482";

    private final Caller owner = new Caller(ACCOUNT, REGION);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theOwnersClusterFindsItByIdAndByArn() {
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);

        for (String reference : List.of(id(task), task)) {
            for (String named : List.of(cluster, clusterArn(owner, cluster))) {
                owner.call("DescribeTasks", Map.of("cluster", named, "tasks", List.of(reference))).statusCode(200)
                        .body("tasks.taskArn", contains(task)).body("failures", empty());
                owner.call("UpdateTaskProtection", Map.of("cluster", named, "tasks", List.of(reference),
                        "protectionEnabled", true)).statusCode(200)
                        .body("protectedTasks.taskArn", contains(task)).body("failures", empty());
                owner.call("GetTaskProtection", Map.of("cluster", named, "tasks", List.of(reference))).statusCode(200)
                        .body("protectedTasks.protectionEnabled", contains(true)).body("failures", empty());
            }
        }
        owner.call("ExecuteCommand", Map.of("cluster", cluster, "task", id(task), "command", "ls",
                "interactive", true)).statusCode(400)
                .body("message", containsString("execute command was not enabled"));
        owner.call("StopTask", Map.of("cluster", cluster, "task", id(task))).statusCode(200)
                .body("task.taskArn", equalTo(task)).body("task.desiredStatus", equalTo("STOPPED"));
    }

    @Test
    void anotherClusterOfTheAccountDoesNotFindIt() {
        String cluster = cluster(owner, unique());
        String other = cluster(owner, unique());
        String task = run(owner, cluster);

        for (String reference : List.of(id(task), task, cluster + "/" + id(task))) {
            missed(owner, other, reference);
        }
        missed(owner, cluster, cluster + "/" + id(task));
        // The format task ARNs had before they named their cluster, which Floci gives no task.
        missed(owner, cluster, task.replace("task/" + cluster + "/", "task/"));
        untouched(cluster, task);
    }

    /** The operations whose cluster the API requires refuse such a request instead. */
    @Test
    void aRequestWithoutAClusterMeansTheDefaultOne() {
        cluster(owner, "default");
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);
        String inDefault = run(owner, "default");

        missed(owner, null, id(task));
        missed(owner, null, task);
        for (String action : List.of("GetTaskProtection", "UpdateTaskProtection", "DescribeTaskSets", "CreateTaskSet",
                "UpdateTaskSet", "DeleteTaskSet", "UpdateServicePrimaryTaskSet")) {
            owner.call(action, Map.of("tasks", List.of(id(inDefault)), "service", "web")).statusCode(400)
                    .body("message", equalTo("cluster can not be blank."));
        }
        untouched(cluster, task);
        owner.call("ListTasks", Map.of()).statusCode(200)
                .body("taskArns", hasItem(inDefault)).body("taskArns", not(hasItem(task)));
        new Caller(OTHER_ACCOUNT, REGION).call("ListTasks", Map.of()).statusCode(200).body("taskArns", empty());
        owner.call("DescribeTasks", Map.of("tasks", List.of(id(inDefault)))).statusCode(200)
                .body("tasks.taskArn", contains(inDefault));
        owner.call("StopTask", Map.of("task", id(inDefault))).statusCode(200)
                .body("task.taskArn", equalTo(inDefault));
    }

    /** The other caller has a cluster of the same name, so only the account or the Region tells the tasks apart. */
    @Test
    void anotherAccountOrRegionDoesNotFindIt() {
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);

        for (Caller other : List.of(new Caller(OTHER_ACCOUNT, REGION), new Caller(ACCOUNT, OTHER_REGION))) {
            cluster(other, cluster);
            missed(other, cluster, id(task));
            missed(other, cluster, task);
            other.call("ListTasks", Map.of("cluster", cluster)).statusCode(200).body("taskArns", empty());
            for (String action : List.of("DescribeTasks", "GetTaskProtection")) {
                other.call(action, Map.of("cluster", clusterArn(owner, cluster), "tasks", List.of(id(task))))
                        .statusCode(400).body("__type", containsString("ClusterNotFoundException"));
            }
            other.call("StopTask", Map.of("cluster", clusterArn(owner, cluster), "task", id(task)))
                    .statusCode(400).body("__type", containsString("ClusterNotFoundException"));
        }
        untouched(cluster, task);
    }

    @Test
    void anotherAccountOrRegionReachesNoTagsByArn() {
        String cluster = cluster(owner, unique());
        String task = run(owner, cluster);
        String instance = owner.call("RegisterContainerInstance", Map.of("cluster", cluster)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> owner.call("DeregisterContainerInstance",
                Map.of("cluster", cluster, "containerInstance", instance, "force", true)));

        for (String arn : List.of(task, instance)) {
            owner.call("TagResource", Map.of("resourceArn", arn,
                    "tags", List.of(Map.of("key", "team", "value", "blue")))).statusCode(200);
            for (Caller other : List.of(new Caller(OTHER_ACCOUNT, REGION), new Caller(ACCOUNT, OTHER_REGION))) {
                other.call("ListTagsForResource", Map.of("resourceArn", arn)).statusCode(400);
                other.call("TagResource", Map.of("resourceArn", arn,
                        "tags", List.of(Map.of("key", "team", "value", "red")))).statusCode(400);
                other.call("UntagResource", Map.of("resourceArn", arn, "tagKeys", List.of("team"))).statusCode(400);
            }
            owner.call("ListTagsForResource", Map.of("resourceArn", arn)).statusCode(200)
                    .body("tags.value", contains("blue"));
        }
    }

    @Test
    void anotherAccountOrRegionReadsNoDeploymentOrRevisionByArn() {
        String cluster = cluster(owner, unique());
        define(owner);
        owner.call("CreateService", Map.of("cluster", cluster, "serviceName", "web", "taskDefinition", "lookup",
                "desiredCount", 0)).statusCode(200);
        cleanup.register(() -> owner.call("DeleteService", Map.of("cluster", cluster, "service", "web",
                "force", true)));
        String deployment = owner.call("ListServiceDeployments", Map.of("cluster", cluster, "service", "web"))
                .statusCode(200).extract().path("serviceDeployments[0].serviceDeploymentArn");
        String revision = owner.call("DescribeServiceDeployments",
                Map.of("serviceDeploymentArns", List.of(deployment))).statusCode(200)
                .extract().path("serviceDeployments[0].targetServiceRevision.arn");
        owner.call("DescribeServiceRevisions", Map.of("serviceRevisionArns", List.of(revision))).statusCode(200)
                .body("serviceRevisions.serviceRevisionArn", contains(revision));

        for (Caller other : List.of(new Caller(OTHER_ACCOUNT, REGION), new Caller(ACCOUNT, OTHER_REGION))) {
            other.call("DescribeServiceDeployments", Map.of("serviceDeploymentArns", List.of(deployment)))
                    .statusCode(200).body("serviceDeployments", empty())
                    .body("failures.arn", contains(deployment)).body("failures.reason", contains("MISSING"));
            other.call("DescribeServiceRevisions", Map.of("serviceRevisionArns", List.of(revision)))
                    .statusCode(200).body("serviceRevisions", empty())
                    .body("failures.arn", contains(revision)).body("failures.reason", contains("MISSING"));
        }
    }

    /** Every operation that names a task answers {@code reference} as one that does not exist. */
    private static void missed(Caller caller, String cluster, String reference) {
        String expected = reference.startsWith("arn:") ? reference
                : "arn:aws:ecs:" + caller.region + ":" + caller.account + ":task/"
                        + (cluster == null ? "default" : cluster) + "/" + reference;
        caller.call("DescribeTasks", in(cluster, Map.of("tasks", List.of(reference)))).statusCode(200)
                .body("tasks", empty())
                .body("failures.arn", contains(expected)).body("failures.reason", contains("MISSING"));
        if (cluster != null) {
            caller.call("UpdateTaskProtection", Map.of("cluster", cluster, "tasks", List.of(reference),
                    "protectionEnabled", true)).statusCode(200)
                    .body("protectedTasks", empty())
                    .body("failures.arn", contains(expected)).body("failures.reason", contains("MISSING"));
            caller.call("GetTaskProtection", Map.of("cluster", cluster, "tasks", List.of(reference))).statusCode(200)
                    .body("protectedTasks", empty())
                    .body("failures.arn", contains(expected)).body("failures.reason", contains("MISSING"));
        }
        caller.call("StopTask", in(cluster, Map.of("task", reference))).statusCode(400)
                .body("__type", containsString("InvalidParameterException"));
        caller.call("ExecuteCommand", in(cluster, Map.of("task", reference, "command", "ls", "interactive", true)))
                .statusCode(400).body("message", containsString("is not part of the cluster"));
    }

    private void untouched(String cluster, String task) {
        owner.call("DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(task))).statusCode(200)
                .body("tasks.desiredStatus", contains("RUNNING"));
        owner.call("GetTaskProtection", Map.of("cluster", cluster, "tasks", List.of(task))).statusCode(200)
                .body("protectedTasks.protectionEnabled", contains(false));
    }

    private static Map<String, Object> in(String cluster, Map<String, Object> request) {
        Map<String, Object> scoped = new HashMap<>(request);
        if (cluster != null) {
            scoped.put("cluster", cluster);
        }
        return scoped;
    }

    private String cluster(Caller caller, String name) {
        caller.call("CreateCluster", Map.of("clusterName", name)).statusCode(200);
        cleanup.register(() -> caller.call("DeleteCluster", Map.of("cluster", name)).statusCode(200));
        return name;
    }

    private String run(Caller caller, String cluster) {
        define(caller);
        String instance = caller.call("RegisterContainerInstance", Map.of("cluster", cluster)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> caller.call("DeregisterContainerInstance",
                Map.of("cluster", cluster, "containerInstance", instance, "force", true)));
        String task = caller.call("RunTask", Map.of("cluster", cluster, "taskDefinition", "lookup")).statusCode(200)
                .extract().path("tasks[0].taskArn");
        cleanup.register(() -> caller.call("StopTask", Map.of("cluster", cluster, "task", task)));
        return task;
    }

    private static void define(Caller caller) {
        caller.call("RegisterTaskDefinition", Map.of("family", "lookup", "containerDefinitions",
                List.of(Map.of("name", "runner", "image", "floci-test/runner:latest", "memory", 128))))
                .statusCode(200);
    }

    private static String unique() {
        return "lookup-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String id(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private static String clusterArn(Caller caller, String name) {
        return "arn:aws:ecs:" + caller.region + ":" + caller.account + ":cluster/" + name;
    }

    private record Caller(String account, String region) {

        private ValidatableResponse call(String action, Map<String, ?> body) {
            return given()
                    .header("X-Amz-Target", "AmazonEC2ContainerServiceV20141113." + action)
                    .header("Authorization", auth(account, region, "ecs"))
                    .contentType("application/x-amz-json-1.1")
                    .body(body)
                    .when().post("/")
                    .then();
        }
    }
}
