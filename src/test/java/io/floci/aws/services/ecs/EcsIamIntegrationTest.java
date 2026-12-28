package io.floci.aws.services.ecs;

import io.floci.aws.testing.EcsRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * Under IAM enforcement an ECS request is checked on the resources it names, at the ARNs ECS mints for them: a
 * cluster by its name or ARN, a service or a task in the request's cluster or the default one, a task definition as
 * the revision its reference resolves to, and a capacity provider. A grant scoped to one reaches it and no other.
 * ECS runs in mock mode, with no container behind a task.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcsIamIntegrationTest {

    private static final String ACCOUNT = "000000000472";
    private static final String REGION = "us-east-1";

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aClusterScopedGrantReachesThatClusterByNameOrArnAndNoOther() {
        String mine = cluster();
        String other = cluster();
        String arn = arn("cluster/" + mine);
        String user = user(allow(List.of(arn), "ecs:DescribeClusters", "ecs:ListContainerInstances"));

        call(user, "DescribeClusters", Map.of("clusters", List.of(mine))).statusCode(200)
                .body("clusters[0].clusterArn", equalTo(arn));
        call(user, "DescribeClusters", Map.of("clusters", List.of(arn))).statusCode(200);
        call(user, "ListContainerInstances", Map.of("cluster", mine)).statusCode(200);
        denied(call(user, "DescribeClusters", Map.of("clusters", List.of(other))), "ecs:DescribeClusters");
        denied(call(user, "ListContainerInstances", Map.of("cluster", other)), "ecs:ListContainerInstances");
    }

    /** A service is in the cluster the request names, by name or ARN, or in the default cluster when it names none. */
    @Test
    void aServiceIsCheckedInTheClusterTheRequestNamesOrTheDefaultOne() {
        String family = family();
        String cluster = cluster();
        String name = "svc-" + UUID.randomUUID().toString().substring(0, 8);
        String inCluster = service(cluster, name, family);
        String inDefault = service(null, name, family);
        String user = user(allow(List.of(inCluster), "ecs:DescribeServices", "ecs:UpdateService"));

        call(user, "DescribeServices", Map.of("cluster", cluster, "services", List.of(name))).statusCode(200)
                .body("services[0].serviceArn", equalTo(inCluster));
        call(user, "DescribeServices", Map.of("cluster", arn("cluster/" + cluster), "services", List.of(inCluster)))
                .statusCode(200);
        call(user, "UpdateService", Map.of("cluster", cluster, "service", name, "desiredCount", 0)).statusCode(200);
        // The same name in the default cluster is another service.
        denied(call(user, "DescribeServices", Map.of("services", List.of(name))), "ecs:DescribeServices");
        denied(call(user, "UpdateService", Map.of("service", name, "desiredCount", 0)), "ecs:UpdateService");

        String inDefaultOnly = user(allow(List.of(inDefault), "ecs:DescribeServices"));
        call(inDefaultOnly, "DescribeServices", Map.of("services", List.of(name))).statusCode(200)
                .body("services[0].serviceArn", equalTo(inDefault));
        call(inDefaultOnly, "DescribeServices", Map.of("cluster", "default", "services", List.of(name))).statusCode(200);
        denied(call(inDefaultOnly, "DescribeServices", Map.of("cluster", cluster, "services", List.of(name))),
                "ecs:DescribeServices");
    }

    /** A task definition is the revision its reference resolves to, a family alone being its latest. */
    @Test
    void aTaskDefinitionIsTheRevisionItsReferenceResolvesTo() {
        String family = family();
        register(family);
        String cluster = cluster();
        String user = user(allow(List.of(arn("task-definition/" + family + ":2")), "ecs:RunTask"));

        for (String reference : List.of(family, family + ":2", arn("task-definition/" + family + ":2"))) {
            stopAfter(cluster, call(user, "RunTask", Map.of("cluster", cluster, "taskDefinition", reference))
                    .statusCode(200).extract().path("tasks[0].taskArn"));
        }
        denied(call(user, "RunTask", Map.of("cluster", cluster, "taskDefinition", family + ":1")), "ecs:RunTask");
    }

    /**
     * The tags of a task, or of a service, are checked on it in the cluster the request names, by name or ARN, or in
     * the default cluster when it names none, never on the task definition a RunTask is authorized on.
     */
    @Test
    void aNewTasksTagsAreCheckedInTheClusterTheRequestNamesOrTheDefaultOne() {
        String family = family();
        String cluster = cluster();
        Map<String, Object> tagged = Map.of("taskDefinition", family, "tags", List.of(Map.of("key", "team", "value", "blue")));
        String run = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"ecs:RunTask\","
                + "\"ecs:CreateService\"],\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":\"ecs:TagResource\",\"Resource\":\"";

        String inCluster = user(run + arn("task/" + cluster + "/*") + "\"}]}");
        for (String named : List.of(cluster, arn("cluster/" + cluster))) {
            stopAfter(cluster, call(inCluster, "RunTask", with(tagged, "cluster", named)).statusCode(200)
                    .extract().path("tasks[0].taskArn"));
        }
        denied(call(inCluster, "RunTask", tagged), "ecs:TagResource");
        denied(call(user(run + arn("task-definition/" + family + ":*") + "\"}]}"), "RunTask",
                with(tagged, "cluster", cluster)), "ecs:TagResource");

        String notInDefault = user(run + "*\"},{\"Effect\":\"Deny\",\"Action\":\"ecs:TagResource\",\"Resource\":[\""
                + arn("task/default/*") + "\",\"" + arn("service/default/*") + "\"]}]}");
        denied(call(notInDefault, "RunTask", tagged), "ecs:TagResource");
        denied(call(notInDefault, "CreateService", with(tagged, "serviceName", "blue")), "ecs:TagResource");
    }

    private static Map<String, Object> with(Map<String, Object> request, String member, Object value) {
        Map<String, Object> with = new HashMap<>(request);
        with.put(member, value);
        return with;
    }

    /**
     * A new revision a registration makes is checked on its family with the revision open, never on the revision
     * that happens to be the latest: a deny on an old revision does not refuse registering the next.
     */
    @Test
    void aRegistrationIsCheckedOnItsFamilyNotOnTheLatestRevision() {
        String family = family();
        String user = user("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\""
                + arn("task-definition/" + family + ":1") + "\"}]}");

        call(user, "RegisterTaskDefinition", Map.of("family", family, "containerDefinitions",
                List.of(Map.of("name", "runner", "image", "floci-test/runner:latest", "memory", 128))))
                .statusCode(200).body("taskDefinition.revision", equalTo(2));
    }

    /**
     * IAM gives a {@code privileged} that is no boolean no {@code ecs:privileged}, as AWS's deserializer refuses it
     * before authorizing anything; ECS refuses it too, so a deny on privileged containers is never passed by a 1.
     */
    @Test
    void aPrivilegedContainerDenyIsNotPassedByANumber() {
        String family = family();
        String user = user("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"ecs:privileged\":\"true\"}}}]}");

        denied(call(user, "RegisterTaskDefinition", privileged(family, true)), "ecs:RegisterTaskDefinition");
        call(user, "RegisterTaskDefinition", privileged(family, 1)).statusCode(400)
                .body("__type", containsString("InvalidParameterException"))
                .body("message", equalTo("NUMBER_VALUE cannot be converted to Boolean"));
        call(user, "RegisterTaskDefinition", privileged(family, false)).statusCode(200);
    }

    /**
     * {@code ecs:privileged} is a key AWS types as one value, so each container definition is checked with its own
     * {@code privileged}: a deny on privileged containers refuses a task definition whose privileged container is not
     * the first, and an allow limited to unprivileged containers does not let one through after another.
     */
    @Test
    void eachContainerIsCheckedWithItsOwnPrivileged() {
        String denying = user("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"ecs:privileged\":\"true\"}}}]}");
        denied(call(denying, "RegisterTaskDefinition", containers(family(), false, true)),
                "ecs:RegisterTaskDefinition");
        denied(call(denying, "RegisterTaskDefinition", containers(family(), true, false)),
                "ecs:RegisterTaskDefinition");
        call(denying, "RegisterTaskDefinition", containers(family(), false, false)).statusCode(200);

        String allowing = user("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"ecs:RegisterTaskDefinition\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"ecs:privileged\":\"false\"}}}]}");
        denied(call(allowing, "RegisterTaskDefinition", containers(family(), false, true)),
                "ecs:RegisterTaskDefinition");
        call(allowing, "RegisterTaskDefinition", containers(family(), false, false)).statusCode(200);
    }

    private static Map<String, Object> containers(String family, boolean first, boolean second) {
        return Map.of("family", family, "containerDefinitions", List.of(
                Map.of("name", "first", "image", "floci-test/runner:latest", "memory", 128, "privileged", first),
                Map.of("name", "second", "image", "floci-test/runner:latest", "memory", 128, "privileged", second)));
    }

    private static Map<String, Object> privileged(String family, Object privileged) {
        return Map.of("family", family, "containerDefinitions", List.of(Map.of("name", "runner",
                "image", "floci-test/runner:latest", "memory", 128, "privileged", privileged)));
    }

    /** A service's deployments are under its cluster and name, as AWS mints them, and checked on those ARNs. */
    @Test
    void aServiceDeploymentIsCheckedOnTheArnEcsMintsUnderItsService() {
        String family = family();
        String cluster = cluster();
        String name = "svc-" + UUID.randomUUID().toString().substring(0, 8);
        service(cluster, name, family);
        String deployment = call(ACCOUNT, "ListServiceDeployments", Map.of("cluster", cluster, "service", name))
                .statusCode(200).extract().path("serviceDeployments[0].serviceDeploymentArn");
        assertThat(deployment, startsWith(arn("service-deployment/" + cluster + "/" + name + "/")));

        String mine = user(allow(List.of(deployment), "ecs:DescribeServiceDeployments"));
        call(mine, "DescribeServiceDeployments", Map.of("serviceDeploymentArns", List.of(deployment))).statusCode(200)
                .body("serviceDeployments[0].serviceDeploymentArn", equalTo(deployment));
        String another = user(allow(List.of(arn("service-deployment/" + cluster + "/other/*")),
                "ecs:DescribeServiceDeployments"));
        denied(call(another, "DescribeServiceDeployments", Map.of("serviceDeploymentArns", List.of(deployment))),
                "ecs:DescribeServiceDeployments");
    }

    /**
     * A service's deployment and revision carry {@code ecs:cluster} and {@code ecs:service}, the ARNs their records
     * hold, so a grant conditioned on another cluster or service reaches neither.
     */
    @Test
    void aServiceDeploymentOrRevisionCarriesTheClusterAndServiceItsRecordHolds() {
        String family = family();
        String cluster = cluster();
        String name = "svc-" + UUID.randomUUID().toString().substring(0, 8);
        String service = service(cluster, name, family);
        String deployment = call(ACCOUNT, "ListServiceDeployments", Map.of("cluster", cluster, "service", name))
                .statusCode(200).extract().path("serviceDeployments[0].serviceDeploymentArn");
        String revision = call(ACCOUNT, "DescribeServiceDeployments",
                Map.of("serviceDeploymentArns", List.of(deployment))).statusCode(200)
                .extract().path("serviceDeployments[0].targetServiceRevision.arn");
        String[] actions = {"ecs:DescribeServiceDeployments", "ecs:DescribeServiceRevisions"};

        String mine = user(allowWhere("{\"ArnEquals\":{\"ecs:cluster\":\"" + arn("cluster/" + cluster)
                + "\",\"ecs:service\":\"" + service + "\"}}", actions));
        call(mine, "DescribeServiceDeployments", Map.of("serviceDeploymentArns", List.of(deployment))).statusCode(200)
                .body("serviceDeployments[0].serviceDeploymentArn", equalTo(deployment));
        call(mine, "DescribeServiceRevisions", Map.of("serviceRevisionArns", List.of(revision))).statusCode(200)
                .body("serviceRevisions[0].serviceRevisionArn", equalTo(revision));
        String otherCluster = user(allowWhere("{\"ArnEquals\":{\"ecs:cluster\":\"" + arn("cluster/other") + "\"}}",
                actions));
        denied(call(otherCluster, "DescribeServiceDeployments", Map.of("serviceDeploymentArns", List.of(deployment))),
                "ecs:DescribeServiceDeployments");
        denied(call(otherCluster, "DescribeServiceRevisions", Map.of("serviceRevisionArns", List.of(revision))),
                "ecs:DescribeServiceRevisions");
        String otherService = user(allowWhere("{\"ArnEquals\":{\"ecs:service\":\""
                + arn("service/" + cluster + "/other") + "\"}}", actions));
        denied(call(otherService, "DescribeServiceRevisions", Map.of("serviceRevisionArns", List.of(revision))),
                "ecs:DescribeServiceRevisions");
    }

    @Test
    void aTaskIsCheckedOnTheArnEcsMintsForIt() {
        String family = family();
        String cluster = cluster();
        String mine = run(cluster, family);
        String other = run(cluster, family);
        String user = user(allow(List.of(mine), "ecs:DescribeTasks", "ecs:StopTask"));

        call(user, "DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(mine.substring(mine.lastIndexOf('/') + 1))))
                .statusCode(200).body("tasks[0].taskArn", equalTo(mine));
        call(user, "DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(mine))).statusCode(200);
        denied(call(user, "DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(other))), "ecs:DescribeTasks");
        denied(call(user, "StopTask", Map.of("cluster", cluster, "task", other)), "ecs:StopTask");
    }

    /** The task the check read is the one the request reaches: no other spelling of it passes a Deny. */
    @Test
    void aDenyOnATaskHoldsForEverySpellingThatReachesIt() {
        String family = family();
        String cluster = cluster();
        String other = cluster();
        String task = run(cluster, family);
        String id = task.substring(task.lastIndexOf('/') + 1);
        String user = user(denyOne(task, "ecs:StopTask", "ecs:UpdateTaskProtection"));

        for (String reference : List.of(id, task)) {
            denied(call(user, "StopTask", Map.of("cluster", cluster, "task", reference)), "ecs:StopTask");
            denied(call(user, "UpdateTaskProtection", Map.of("cluster", cluster, "tasks", List.of(reference),
                    "protectionEnabled", true)), "ecs:UpdateTaskProtection");
        }
        call(user, "StopTask", Map.of("cluster", other, "task", id)).statusCode(400);
        call(user, "StopTask", Map.of("cluster", cluster, "task", cluster + "/" + id)).statusCode(400);
        call(user, "UpdateTaskProtection", Map.of("cluster", other, "tasks", List.of(id), "protectionEnabled", true))
                .statusCode(200).body("failures[0].reason", equalTo("MISSING"));

        call(ACCOUNT, "DescribeTasks", Map.of("cluster", cluster, "tasks", List.of(task))).statusCode(200)
                .body("tasks[0].desiredStatus", equalTo("RUNNING"));
        call(ACCOUNT, "GetTaskProtection", Map.of("cluster", cluster, "tasks", List.of(task))).statusCode(200)
                .body("protectedTasks[0].protectionEnabled", equalTo(false));
    }

    /** A request that names no cluster means a task of the default one, or is refused where ECS requires a cluster. */
    @Test
    void aDenyOnATaskOfTheDefaultClusterHoldsWithoutACluster() {
        String family = family();
        call(ACCOUNT, "CreateCluster", Map.of()).statusCode(200);
        String instance = call(ACCOUNT, "RegisterContainerInstance", Map.of()).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> call(ACCOUNT, "DeregisterContainerInstance",
                Map.of("containerInstance", instance, "force", true)));
        String task = run("default", family);
        String id = task.substring(task.lastIndexOf('/') + 1);
        String user = user(denyOne(task, "ecs:StopTask", "ecs:UpdateTaskProtection", "ecs:GetTaskProtection"));

        for (String reference : List.of(id, task)) {
            denied(call(user, "StopTask", Map.of("task", reference)), "ecs:StopTask");
            for (String cluster : List.of("\"\"", "null", "\"default\"", "\"" + arn("cluster/default") + "\"")) {
                denied(call(user, "StopTask", "{\"cluster\":" + cluster + ",\"task\":\"" + reference + "\"}"),
                        "ecs:StopTask");
            }
            // None of these names the default cluster.
            for (String cluster : List.of("\" \"", "[]", "[\"default\"]", "{}")) {
                call(user, "StopTask", "{\"cluster\":" + cluster + ",\"task\":\"" + reference + "\"}").statusCode(400);
            }
            // These two require a cluster; an ARN names the task without one, so the check answers first.
            for (String action : List.of("GetTaskProtection", "UpdateTaskProtection")) {
                call(user, action, Map.of("tasks", List.of(reference), "protectionEnabled", true)).statusCode(400)
                        .body("message", reference.equals(id) ? equalTo("cluster can not be blank.")
                                : containsString("not authorized to perform: ecs:" + action));
            }
        }

        call(ACCOUNT, "DescribeTasks", Map.of("tasks", List.of(task))).statusCode(200)
                .body("tasks[0].desiredStatus", equalTo("RUNNING"));
        call(ACCOUNT, "GetTaskProtection", Map.of("cluster", "default", "tasks", List.of(task))).statusCode(200)
                .body("protectedTasks[0].protectionEnabled", equalTo(false));
    }

    /** ECS reads a number where it takes a string, and so does the check. */
    @Test
    void aClusterNamedByANumberIsTheOneOfThatName() {
        String number = String.valueOf(System.nanoTime());
        call(ACCOUNT, "CreateCluster", Map.of("clusterName", number)).statusCode(200);
        cleanup.register(() -> call(ACCOUNT, "DeleteCluster", Map.of("cluster", number)));
        String instance = call(ACCOUNT, "RegisterContainerInstance", Map.of("cluster", number)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> call(ACCOUNT, "DeregisterContainerInstance",
                Map.of("cluster", number, "containerInstance", instance, "force", true)));
        String task = run(number, family());
        String user = user(denyOne(task, "ecs:StopTask"));

        denied(call(user, "StopTask", "{\"cluster\":" + number + ",\"task\":\""
                + task.substring(task.lastIndexOf('/') + 1) + "\"}"), "ecs:StopTask");
    }


    /** A deny on a service holds for its name and its ARN, and nothing else reaches the service. */
    @Test
    void aDenyOnAServiceHoldsForEverySpellingThatReachesIt() {
        String cluster = cluster();
        String name = "svc-" + UUID.randomUUID().toString().substring(0, 8);
        String service = service(cluster, name, family());
        String user = user(denyOne(service, "ecs:UpdateService", "ecs:DeleteService"));

        for (String reference : List.of(name, service)) {
            denied(call(user, "UpdateService", Map.of("cluster", cluster, "service", reference, "desiredCount", 3)),
                    "ecs:UpdateService");
            denied(call(user, "DeleteService", Map.of("cluster", cluster, "service", reference, "force", true)),
                    "ecs:DeleteService");
        }
        for (String reference : List.of("other/" + name, cluster + "/" + name, "service/" + cluster + "/" + name,
                arn("task/" + cluster + "/" + name))) {
            call(user, "UpdateService", Map.of("cluster", cluster, "service", reference, "desiredCount", 3))
                    .statusCode(400).body("__type", containsString("ServiceNotFoundException"));
            call(user, "DeleteService", Map.of("cluster", cluster, "service", reference, "force", true))
                    .statusCode(400).body("__type", containsString("ServiceNotFoundException"));
        }

        call(ACCOUNT, "DescribeServices", Map.of("cluster", cluster, "services", List.of(name))).statusCode(200)
                .body("services[0].status", equalTo("ACTIVE")).body("services[0].desiredCount", equalTo(0));
    }

    /** A deny on a container instance holds for its id and its ARN, and nothing else reaches the instance. */
    @Test
    void aDenyOnAContainerInstanceHoldsForEverySpellingThatReachesIt() {
        String cluster = cluster();
        String instance = call(ACCOUNT, "RegisterContainerInstance", Map.of("cluster", cluster)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> call(ACCOUNT, "DeregisterContainerInstance",
                Map.of("cluster", cluster, "containerInstance", instance, "force", true)));
        String id = instance.substring(instance.lastIndexOf('/') + 1);
        String user = user(denyOne(instance, "ecs:UpdateContainerInstancesState", "ecs:PutAttributes"));

        for (String reference : List.of(id, instance)) {
            denied(call(user, "UpdateContainerInstancesState", draining(cluster, reference)),
                    "ecs:UpdateContainerInstancesState");
            denied(call(user, "PutAttributes", attribute(cluster, reference)), "ecs:PutAttributes");
        }
        String unknown = cluster + "/" + id;
        call(user, "UpdateContainerInstancesState", draining(cluster, unknown)).statusCode(200)
                .body("containerInstances", empty()).body("failures[0].reason", equalTo("MISSING"));
        call(user, "PutAttributes", attribute(cluster, unknown)).statusCode(400)
                .body("__type", containsString("TargetNotFoundException"));
        call(ACCOUNT, "ListTasks", Map.of("cluster", cluster, "containerInstance", unknown)).statusCode(200)
                .body("taskArns", empty());
        call(ACCOUNT, "StartTask", Map.of("cluster", cluster, "containerInstances", List.of(unknown),
                "taskDefinition", family())).statusCode(400);

        call(ACCOUNT, "DescribeContainerInstances", Map.of("cluster", cluster, "containerInstances", List.of(id)))
                .statusCode(200).body("containerInstances[0].status", equalTo("ACTIVE"));
    }

    private static Map<String, ?> draining(String cluster, String instance) {
        return Map.of("cluster", cluster, "containerInstances", List.of(instance), "status", "DRAINING");
    }

    private static Map<String, ?> attribute(String cluster, String instance) {
        return Map.of("cluster", cluster, "attributes", List.of(Map.of("name", "stack", "value", "blue",
                "targetType", "container-instance", "targetId", instance)));
    }

    @Test
    void aCapacityProviderIsCheckedOnTheArnEcsMintsForIt() {
        String mine = capacityProvider();
        String other = capacityProvider();
        String arn = arn("capacity-provider/" + mine);
        String user = user(allow(List.of(arn), "ecs:DescribeCapacityProviders"));

        call(user, "DescribeCapacityProviders", Map.of("capacityProviders", List.of(mine))).statusCode(200)
                .body("capacityProviders[0].capacityProviderArn", equalTo(arn));
        denied(call(user, "DescribeCapacityProviders", Map.of("capacityProviders", List.of(other))),
                "ecs:DescribeCapacityProviders");
    }

    @Test
    void aTagScopedDescribeGrantStillMatchesTheRetainedProvider() {
        String name = capacityProvider();
        String arn = arn("capacity-provider/" + name);
        call(ACCOUNT, "TagResource", Map.of("resourceArn", arn,
                "tags", List.of(Map.of("key", "team", "value", "batch")))).statusCode(200);
        String user = user("""
                {
                  "Version": "2012-10-17",
                  "Statement": [{
                    "Effect": "Allow",
                    "Action": "ecs:DescribeCapacityProviders",
                    "Resource": "%s",
                    "Condition": {"StringEquals": {"aws:ResourceTag/team": "batch"}}
                  }]
                }
                """.formatted(arn));
        Map<String, ?> request = Map.of("capacityProviders", List.of(arn), "include", List.of("TAGS"));

        call(user, "DescribeCapacityProviders", request).statusCode(200)
                .body("capacityProviders[0].status", equalTo("ACTIVE"));
        call(ACCOUNT, "DeleteCapacityProvider", Map.of("capacityProvider", name)).statusCode(200);
        call(user, "DescribeCapacityProviders", request).statusCode(200)
                .body("capacityProviders[0].status", equalTo("INACTIVE"))
                .body("capacityProviders[0].tags[0].value", equalTo("batch"));
    }

    private String cluster() {
        String name = EcsRequests.cluster(cleanup, auth(ACCOUNT, "ecs"));
        String instance = call(ACCOUNT, "RegisterContainerInstance", Map.of("cluster", name)).statusCode(200)
                .extract().path("containerInstance.containerInstanceArn");
        cleanup.register(() -> call(ACCOUNT, "DeregisterContainerInstance",
                Map.of("cluster", name, "containerInstance", instance, "force", true)));
        return name;
    }

    private String family() {
        String family = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        register(family);
        return family;
    }

    private void register(String family) {
        EcsRequests.taskDefinition(cleanup, auth(ACCOUNT, "ecs"), family);
    }

    /** A service of no tasks in the cluster, or in the default one for none; its ARN as ECS mints it. */
    private String service(String cluster, String name, String family) {
        Map<String, Object> request = cluster == null
                ? Map.of("serviceName", name, "taskDefinition", family, "desiredCount", 0)
                : Map.of("cluster", cluster, "serviceName", name, "taskDefinition", family, "desiredCount", 0);
        String arn = call(ACCOUNT, "CreateService", request).statusCode(200).extract().path("service.serviceArn");
        cleanup.register(() -> call(ACCOUNT, "DeleteService", cluster == null
                ? Map.of("service", name, "force", true) : Map.of("cluster", cluster, "service", name, "force", true)));
        return arn;
    }

    private String run(String cluster, String family) {
        String task = call(ACCOUNT, "RunTask", Map.of("cluster", cluster, "taskDefinition", family)).statusCode(200)
                .extract().path("tasks[0].taskArn");
        stopAfter(cluster, task);
        return task;
    }

    private void stopAfter(String cluster, String task) {
        cleanup.register(() -> call(ACCOUNT, "StopTask", Map.of("cluster", cluster, "task", task)));
    }

    private String capacityProvider() {
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        call(ACCOUNT, "CreateCapacityProvider", Map.of("name", name, "autoScalingGroupProvider", Map.of(
                "autoScalingGroupArn", "arn:aws:autoscaling:" + REGION + ":" + ACCOUNT
                        + ":autoScalingGroup:00000000-0000-0000-0000-000000000000:autoScalingGroupName/" + name)))
                .statusCode(200);
        cleanup.register(() -> call(ACCOUNT, "DeleteCapacityProvider", Map.of("capacityProvider", name)));
        return name;
    }

    private static String arn(String resource) {
        return "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":" + resource;
    }

    private static String allow(List<String> resources, String... actions) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\""
                + String.join("\",\"", actions) + "\"],\"Resource\":[\"" + String.join("\",\"", resources) + "\"]}]}";
    }

    /** Every one of the actions on any resource but {@code resource}. */
    private static String denyOne(String resource, String... actions) {
        String named = "\"Action\":[\"" + String.join("\",\"", actions) + "\"]";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\"," + named + ",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\"," + named + ",\"Resource\":\"" + resource + "\"}]}";
    }

    /** An allow of {@code actions} on every resource, under {@code condition}, a policy's Condition block. */
    private static String allowWhere(String condition, String... actions) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\""
                + String.join("\",\"", actions) + "\"],\"Resource\":\"*\",\"Condition\":" + condition + "}]}";
    }

    private static void denied(ValidatableResponse response, String action) {
        response.statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString(action));
    }

    private String user(String policy) {
        String name = "ecs-" + UUID.randomUUID().toString().substring(0, 8);
        String authorization = auth(ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy);
        return accessKeyId;
    }

    private ValidatableResponse call(String accessKeyId, String action, Object body) {
        return EcsRequests.ecs(auth(accessKeyId, "ecs"), action, body);
    }
}
