package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ContainerProperties;
import software.amazon.awssdk.services.batch.model.EksContainer;
import software.amazon.awssdk.services.batch.model.LogDriver;
import software.amazon.awssdk.services.batch.model.NodeRangeProperty;
import software.amazon.awssdk.services.batch.model.TaskContainerProperties;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a policy says of the containers of a job definition holds for each of them, by the API as by a stack. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationBatchJobDefinitionConditionKeysIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGISTER = "batch:RegisterJobDefinition";
    private static final String GOOD = "good:1";
    private static final Consumer<ContainerProperties.Builder> SAFE =
            container -> container.image(GOOD).user("nobody").privileged(false);

    private BatchClient batch;

    @BeforeEach
    void open() {
        batch = AwsTestClients.create(BatchClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        batch.close();
    }

    @Test
    void aDenyOnPrivilegedContainersRefusesOneWhereverTheDefinitionHasIt() {
        try (BatchClient client = client(caller(allow(REGISTER),
                on("Deny", REGISTER, "Bool", "batch:Privileged", "true"),
                on("Deny", REGISTER, "Bool", "batch:EKSPrivileged", "true")))) {
            Consumer<ContainerProperties.Builder> privileged = SAFE.andThen(container -> container.privileged(true));
            container(client, SAFE);
            assertRefused(REGISTER, () -> container(client, privileged));
            nodes(client, SAFE, SAFE);
            assertRefused(REGISTER, () -> nodes(client, privileged, SAFE));
            assertRefused(REGISTER, () -> nodes(client, SAFE, privileged));
            tasks(client, task(GOOD, "nobody", false), task(GOOD, "nobody", null));
            assertRefused(REGISTER, () -> tasks(client, task(GOOD, "nobody", false), task(GOOD, "nobody", true)));
            pod(client, "default", pods(false), pods(false));
            assertRefused(REGISTER, () -> pod(client, "default", pods(false), pods(true)));
            assertRefused(REGISTER, () -> pod(client, "default", pods(true), pods(false)));
        }
    }

    /** One container more, with another image or as the image's own user, isn't let through beside one that may be. */
    @Test
    void anAllowBoundToAnImageAndAUserHoldsForEveryContainer() {
        try (BatchClient client = client(caller("{\"Effect\":\"Allow\",\"Resource\":\"*\",\"Action\":\"" + REGISTER
                + "\",\"Condition\":{\"StringEquals\":{\"batch:Image\":\"" + GOOD + "\",\"batch:User\":\"nobody\"},"
                + "\"Bool\":{\"batch:Privileged\":\"false\"}}}"))) {
            container(client, SAFE);
            nodes(client, SAFE, SAFE);
            tasks(client, task(GOOD, "nobody", false), task(GOOD, "nobody", false));
            assertRefused(REGISTER, () -> container(client, SAFE.andThen(container -> container.image("other:1"))));
            assertRefused(REGISTER, () -> container(client, SAFE.andThen(container -> container.user("root"))));
            assertRefused(REGISTER, () -> nodes(client, SAFE, container -> container.image(GOOD).privileged(false)));
            assertRefused(REGISTER, () -> tasks(client, task(GOOD, "nobody", false), task("other:1", "nobody", false)));
            assertRefused(REGISTER, () -> tasks(client, task(GOOD, null, false), task(GOOD, "nobody", false)));
            assertRefused(REGISTER, () -> pod(client, "default", pods(false), pods(false)));
            assertRefused(REGISTER, () -> client.registerJobDefinition(both -> both.jobDefinitionName("b")
                    .type("container").containerProperties(container -> container.image(GOOD).privileged(false))
                    .nodeProperties(nodes -> nodes.numNodes(1).mainNode(0).nodeRangeProperties(range ->
                            range.targetNodes("0").container(SAFE)))));
            assertRefused(REGISTER, () -> client.registerJobDefinition(both -> both.jobDefinitionName("b")
                    .type("multinode").nodeProperties(nodes -> nodes.numNodes(1).mainNode(0)
                            .nodeRangeProperties(range -> range.targetNodes("0")
                                    .container(container -> container.image(GOOD).privileged(false))
                                    .ecsProperties(ecs -> ecs.taskProperties(task -> task.containers(
                                            task(GOOD, "nobody", false))))))));
        }
    }

    @Test
    void theLogDriverAndItsOptionsAreReadFromTheRequest() {
        try (BatchClient client = client(caller(allow(REGISTER),
                on("Deny", REGISTER, "StringEquals", "batch:LogDriver", "json-file"),
                on("Deny", REGISTER, "StringLike", "batch:AWSLogsGroup", "/secure/*"),
                on("Deny", REGISTER, "StringEquals", "batch:AWSLogsRegion", "eu-west-1"),
                on("Deny", REGISTER, "StringEquals", "batch:AWSLogsStreamPrefix", "audit"),
                on("Deny", REGISTER, "Bool", "batch:AWSLogsCreateGroup", "true")))) {
            container(client, SAFE);
            container(client, logs(LogDriver.AWSLOGS, Map.of("awslogs-group", "/open/jobs", "awslogs-region",
                    "us-east-1", "awslogs-stream-prefix", "jobs", "awslogs-create-group", "false")));
            assertRefused(REGISTER, () -> container(client, logs(LogDriver.JSON_FILE, Map.of())));
            Stream.of(Map.of("awslogs-group", "/secure/jobs"), Map.of("awslogs-region", "eu-west-1"),
                    Map.of("awslogs-stream-prefix", "audit"), Map.of("awslogs-create-group", "true"),
                    Map.of("awslogs-create-group", "TRUE")).forEach(options ->
                    assertRefused(REGISTER, () -> container(client, logs(LogDriver.AWSLOGS, options))));
        }
    }

    @Test
    void aPodIsCheckedWithItsNamespaceItsAccountAndTheUsersOfItsContainers() {
        try (BatchClient client = client(caller("{\"Effect\":\"Allow\",\"Resource\":\"*\",\"Action\":\"" + REGISTER
                + "\",\"Condition\":{\"StringEquals\":{\"batch:EKSNamespace\":\"jobs\",\"batch:EKSImage\":\"" + GOOD
                + "\",\"batch:EKSServiceAccountName\":\"runner\"},\"NumericGreaterThan\":{\"batch:EKSRunAsUser\":\"0\","
                + "\"batch:EKSRunAsGroup\":\"0\"}}}"))) {
            pod(client, "jobs", pods(false), pods(false));
            assertRefused(REGISTER, () -> pod(client, "kube-system", pods(false), pods(false)));
            assertRefused(REGISTER, () -> pod(client, "jobs", pods(false), pods(false).toBuilder()
                    .image("other:1").build()));
            assertRefused(REGISTER, () -> pod(client, "jobs", pods(false).toBuilder().securityContext(context ->
                    context.runAsUser(0L).runAsGroup(7L)).build(), pods(false)));
            assertRefused(REGISTER, () -> pod(client, "jobs", pods(false).toBuilder().securityContext(context ->
                    context.runAsUser(7L)).build(), pods(false)));
        }
    }

    /** The user guide's policy: the two resources a submission names, under one condition on its share. */
    @Test
    void aJobIsCheckedWithItsShareOnItsQueueAndItsDefinition() {
        String policy = batch.createSchedulingPolicy(request -> request.name("fair").fairsharePolicy(fair ->
                fair.shareDecaySeconds(60))).arn();
        String environment = batch.createComputeEnvironment(request -> request.computeEnvironmentName("e")
                .type("UNMANAGED")).computeEnvironmentArn();
        batch.createJobQueue(request -> request.jobQueueName("q").priority(1).schedulingPolicyArn(policy)
                .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(environment)));
        container(batch, SAFE);
        String here = "arn:aws:batch:us-east-1:" + account + ":";
        String queue = here + "job-queue/q";
        String definitions = here + "job-definition/*";
        try (BatchClient client = client(caller(submitsMine(queue), submitsMine(definitions)))) {
            submit(client, "mine");
            assertRefused("batch:SubmitJob", () -> submit(client, "theirs"));
            assertRefused("batch:SubmitJob", () -> submit(client, null));
        }
        // The condition holds for each of the two by itself.
        for (String[] either : List.of(new String[]{queue, definitions}, new String[]{definitions, queue})) {
            try (BatchClient client = client(caller(submitsMine(either[0]),
                    statement("Allow", "batch:SubmitJob", either[1])))) {
                submit(client, "mine");
                assertRefused("batch:SubmitJob", () -> submit(client, "theirs"));
            }
        }
        try (BatchClient client = client(caller(allow("batch:SubmitJob"),
                on("Deny", "batch:SubmitJob", "StringEquals", "batch:ShareIdentifier", "theirs")))) {
            submit(client, "mine");
            assertRefused("batch:SubmitJob", () -> submit(client, "theirs"));
        }
    }

    /** What IAM reads no boolean from makes no container privileged. */
    @Test
    void aPrivilegedThatIsNoBooleanIsRefused() {
        String[] deny = {allow(REGISTER), on("Deny", REGISTER, "Bool", "batch:Privileged", "true")};
        String body = "{\"jobDefinitionName\":\"d\",\"type\":\"container\",\"containerProperties\":"
                + "{\"image\":\"good:1\",\"privileged\":%s}}";
        assertThat(register(caller(deny), body.formatted("1"), 400), containsString("NUMBER_VALUE"));
        register(caller(deny), body.formatted("\"True\""), 403);
        register(caller(deny), body.formatted("\"yes\""), 403);
        register(caller(deny), body.formatted("\"false\""), 200);
        assertEquals(List.of(false), batch.describeJobDefinitions(all -> { }).jobDefinitions().stream()
                .map(definition -> definition.containerProperties().privileged()).toList());
    }

    @Test
    void aStacksJobDefinitionIsCheckedAsTheRequestItMakes() {
        String[] deny = {STACKS_ONLY, allow(REGISTER, "batch:DeregisterJobDefinition"),
                on("Deny", REGISTER, "Bool", "batch:Privileged", "true"),
                on("Deny", REGISTER, "StringLike", "batch:AWSLogsGroup", "/secure/*")};
        String privileged = "\"Image\":\"good:1\",\"Privileged\":%s";
        assertCreateRefused(caller(deny), stackNodes("\"Image\":\"good:1\"", privileged.formatted("true")), REGISTER,
                ":job-definition/");
        deleteStack(root);
        assertCreateRefused(caller(deny), stackNodes("\"Image\":\"good:1\"", "\"Image\":\"good:1\","
                + "\"LogConfiguration\":{\"LogDriver\":\"awslogs\",\"Options\":{\"awslogs-group\":\"/secure/jobs\"}}"),
                REGISTER, ":job-definition/");
        deleteStack(root);
        deploy("CreateStack", caller(deny), stackNodes("\"Image\":\"good:1\"", privileged.formatted("false")),
                "CREATE_COMPLETE");
        deploy("UpdateStack", caller(deny), stackNodes("\"Image\":\"good:1\"", privileged.formatted("true")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + REGISTER));
    }

    /** A new revision takes what the update leaves as it is too. */
    @Test
    void anUpdateOfAStacksJobDefinitionIsCheckedWithWhatItLeaves() {
        String template = resource("AWS::Batch::JobDefinition", "\"Type\":\"container\",\"Timeout\":"
                + "{\"AttemptDurationSeconds\":%s},\"ContainerProperties\":{\"Image\":\"good:1\",\"Privileged\":true}");
        String[] may = {STACKS_ONLY, allow(REGISTER, "batch:DeregisterJobDefinition")};
        deploy("CreateStack", caller(may), template.formatted("60"), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(may[0], may[1], on("Deny", REGISTER, "Bool", "batch:Privileged", "true")),
                template.formatted("70"), "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", caller(may), template.formatted("70"), "UPDATE_COMPLETE");
    }

    private static String stackNodes(String first, String second) {
        return resource("AWS::Batch::JobDefinition", "\"Type\":\"multinode\",\"NodeProperties\":{\"NumNodes\":2,"
                + "\"MainNode\":0,\"NodeRangeProperties\":[{\"TargetNodes\":\"0\",\"Container\":{" + first
                + "}},{\"TargetNodes\":\"1\",\"Container\":{" + second + "}}]}");
    }

    private static String on(String effect, String action, String operator, String key, String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\""
                + operator + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    private static String submitsMine(String resource) {
        return on("Allow", "batch:SubmitJob", "StringEquals", "batch:ShareIdentifier", "mine")
                .replace("\"Resource\":\"*\"", "\"Resource\":\"" + resource + "\"");
    }

    private static void container(BatchClient client, Consumer<ContainerProperties.Builder> settings) {
        client.registerJobDefinition(request -> request.jobDefinitionName("d").type("container")
                .containerProperties(settings));
    }

    @SafeVarargs
    private static void nodes(BatchClient client, Consumer<ContainerProperties.Builder>... settings) {
        List<NodeRangeProperty> ranges = IntStream.range(0, settings.length).mapToObj(node -> NodeRangeProperty
                .builder().targetNodes(String.valueOf(node)).container(settings[node]).build()).toList();
        client.registerJobDefinition(request -> request.jobDefinitionName("n").type("multinode")
                .nodeProperties(nodes -> nodes.numNodes(settings.length).mainNode(0).nodeRangeProperties(ranges)));
    }

    private static void tasks(BatchClient client, TaskContainerProperties... containers) {
        client.registerJobDefinition(request -> request.jobDefinitionName("t").type("container")
                .ecsProperties(ecs -> ecs.taskProperties(task -> task.containers(containers))));
    }

    private static TaskContainerProperties task(String image, String user, Boolean privileged) {
        return TaskContainerProperties.builder().image(image).user(user).privileged(privileged).build();
    }

    private static void pod(BatchClient client, String namespace, EksContainer container, EksContainer init) {
        client.registerJobDefinition(request -> request.jobDefinitionName("p").type("container")
                .eksProperties(eks -> eks.podProperties(pod -> pod.serviceAccountName("runner")
                        .metadata(metadata -> metadata.namespace(namespace)).containers(container)
                        .initContainers(init))));
    }

    private static EksContainer pods(boolean privileged) {
        return EksContainer.builder().image(GOOD).securityContext(context -> context.privileged(privileged)
                .runAsUser(7L).runAsGroup(7L)).build();
    }

    private static Consumer<ContainerProperties.Builder> logs(LogDriver driver, Map<String, String> options) {
        return SAFE.andThen(container -> container.logConfiguration(logs -> logs.logDriver(driver).options(options)));
    }

    private static void submit(BatchClient client, String share) {
        client.submitJob(request -> request.jobName("j").jobQueue("q").jobDefinition("d").shareIdentifier(share)
                .schedulingPriorityOverride(1));
    }

    private String register(Map<String, String> caller, String body, int status) {
        return given().port(port()).header("Authorization", caller.get("Authorization").replace("/cloudformation/",
                "/batch/")).contentType("application/json").body(body).when().post("/v1/registerjobdefinition").then()
                .statusCode(status).extract().asString();
    }

    private static void assertRefused(String action, Executable call) {
        assertThat(AwsSdkErrors.assertAwsError("AccessDeniedException", 403, call).getMessage(),
                containsString("is not authorized to perform: " + action));
    }

    private static BatchClient client(Map<String, String> caller) {
        String signed = caller.get("Authorization");
        String id = signed.substring(signed.indexOf("Credential=") + "Credential=".length(), signed.indexOf('/'));
        return AwsTestClients.create(BatchClient.builder(), id, Region.US_EAST_1);
    }
}
