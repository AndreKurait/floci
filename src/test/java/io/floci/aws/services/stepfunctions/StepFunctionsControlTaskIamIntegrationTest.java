package io.floci.aws.services.stepfunctions;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.StepFunctionsTestClient.LAMBDA_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static io.floci.aws.testing.StepFunctionsTestClient.trusting;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Scheduler, CloudFormation, HTTP, EC2, Lambda and Secrets Manager SDK, Step Functions SDK and nested tasks under IAM
 * enforcement. Each reaches its real service, so a test reads what a task did from that service.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsControlTaskIamIntegrationTest {
    private static final String ACCOUNT = "000000000472";
    private static final String OTHER_ACCOUNT = "000000000478";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String READ_ONLY = allow("*", "sns:ListTopics");
    private static final String CLOUDFORMATION_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
             "Principal":{"Service":"cloudformation.amazonaws.com"}}]}
            """;
    private static final String ASSUME = allow("*", "sts:AssumeRole");
    private static final String ANY_RESOURCE = "*";
    private static final String TEMPLATE =
            "{\"Resources\":{\"Handle\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}}}";
    private static final String CHILD_DEFINITION = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final Check NOTHING_TO_READ = () -> { };
    private static final String SCHEDULER_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
             "Principal":{"Service":"scheduler.amazonaws.com"}}]}
            """;
    private static final AtomicInteger HTTP_CALLS = new AtomicInteger();
    private static HttpServer httpServer;

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String scheduleRole;

    @BeforeAll
    static void startEndpoint() throws IOException {
        RestAssuredJsonUtils.configureAwsContentTypes();
        httpServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        httpServer.createContext("/", exchange -> {
            HTTP_CALLS.incrementAndGet();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        httpServer.start();
    }

    @AfterAll
    static void stopEndpoint() {
        httpServer.stop(0);
    }

    @BeforeEach
    void resetEndpoint() {
        HTTP_CALLS.set(0);
    }

    @BeforeEach
    void createTheRoleSchedulesName() {
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "scheduler",
                EnforcementFixtures.serviceTrust("scheduler.amazonaws.com"), READ_ONLY);
    }

    static Stream<String> everyApi() {
        return Stream.of("aws-sdk:scheduler:createSchedule", "aws-sdk:scheduler:updateSchedule",
                "aws-sdk:scheduler:deleteSchedule", "aws-sdk:cloudformation:createStack",
                "aws-sdk:cloudformation:describeStacks", "aws-sdk:cloudformation:deleteStack",
                "aws-sdk:cloudformation:listStacks", "aws-sdk:cloudformation:describeStackSet",
                "aws-sdk:cloudformation:createStackSet", "http:invoke", "aws-sdk:ec2:describeRegions",
                "aws-sdk:lambda:listEventSourceMappings", "aws-sdk:lambda:updateEventSourceMapping",
                "aws-sdk:secretsmanager:describeSecret", "aws-sdk:sfn:startExecution", "aws-sdk:sfn:startSyncExecution",
                "aws-sdk:sfn:sendTaskSuccess", "aws-sdk:sfn:sendTaskFailure", "aws-sdk:sfn:describeMapRun",
                "states:startExecution", "states:startExecution.sync", "states:startExecution.sync:2");
    }

    /** What does not differ between an integration's APIs, starting an execution left to its own tests. */
    static Stream<String> eachIntegration() {
        return Stream.of("aws-sdk:scheduler:deleteSchedule", "aws-sdk:cloudformation:describeStacks", "http:invoke",
                "aws-sdk:ec2:describeRegions", "aws-sdk:lambda:listEventSourceMappings",
                "aws-sdk:secretsmanager:describeSecret", "aws-sdk:sfn:describeMapRun");
    }

    static Stream<String> eachIntegrationAndStart() {
        return Stream.concat(eachIntegration(), Stream.of("aws-sdk:sfn:startExecution",
                "aws-sdk:sfn:startSyncExecution", "states:startExecution", "states:startExecution.sync",
                "states:startExecution.sync:2"));
    }

    static Stream<Arguments> eachIntegrationInBothLanguages() {
        return eachIntegration().flatMap(integration -> Stream.of(Arguments.of(integration, "jsonpath"),
                Arguments.of(integration, "jsonata")));
    }

    @ParameterizedTest
    @MethodSource("everyApi")
    void anExecutionRoleAllowedTheActionOnTheResourceReachesTheService(String integration) throws Exception {
        Target target = target(integration);

        Response completed = terminal(start(machine(target, null, role(STATES_TRUST, target.grant())), "{}"));

        assertAnsweredByTheService(completed, target);
        target.reached().check();
    }

    @ParameterizedTest
    @MethodSource("everyApi")
    void anExecutionRoleNotAllowedTheActionIsRefused(String integration) throws Exception {
        Target target = target(integration);

        Response completed = terminal(start(machine(target, null, role(STATES_TRUST, READ_ONLY)), "{}"));

        assertFailed(completed, target.error());
        String cause = completed.jsonPath().getString("cause");
        assertTrue(cause.contains(target.action()), cause);
        assertTrue(cause.contains(target.resourceArn()), cause);
        target.notReached().check();
    }

    @ParameterizedTest
    @MethodSource("everyApi")
    void theActionOnAnotherResourceDoesNotCount(String integration) throws Exception {
        Target target = target(integration);
        assumeFalse(ANY_RESOURCE.equals(target.resourceArn()), "the service reference gives it no resource");
        String role = role(STATES_TRUST, allow(target.resourceArn() + "-elsewhere", target.action()));

        assertFailed(terminal(start(machine(target, null, role), "{}")), target.error());
        target.notReached().check();
    }

    /** {@code *} is what these are evaluated on: a role allowed them only on some ARN is refused. */
    @ParameterizedTest
    @MethodSource("everyApi")
    void anActionWithNoResourceTypeNeedsAGrantOnAnyResource(String integration) throws Exception {
        Target target = target(integration);
        assumeTrue(ANY_RESOURCE.equals(target.resourceArn()), "the service reference gives it a resource");
        String role = role(STATES_TRUST, allow("arn:aws:sns:" + REGION + ":" + ACCOUNT + ":x", target.action()));

        assertFailed(terminal(start(machine(target, null, role), "{}")), target.error());
    }

    @ParameterizedTest
    @MethodSource("eachIntegrationAndStart")
    void anExecutionRoleThatDoesNotTrustStepFunctionsIsRefusedWhateverItsPolicies(String integration) throws Exception {
        Target target = target(integration);
        String role = role(LAMBDA_TRUST, target.grant());

        Response completed = terminal(start(machine(target, null, role), "{}"));

        assertFailed(completed, "States.TaskFailed");
        assertEquals("The principal states.amazonaws.com is not authorized to assume the provided role. (role: "
                + role + ")", completed.jsonPath().getString("cause"));
        target.notReached().check();
    }

    @ParameterizedTest
    @MethodSource("eachIntegrationAndStart")
    void anExecutionRoleThatDoesNotExistIsRefused(String integration) throws Exception {
        Target target = target(integration);
        String role = "arn:aws:iam::" + ACCOUNT + ":role/no-such-role-" + UUID.randomUUID();

        assertFailed(terminal(start(machine(target, null, role), "{}")), "States.TaskFailed");
        target.notReached().check();
    }

    @ParameterizedTest
    @MethodSource("eachIntegrationInBothLanguages")
    void credentialsReachTheServiceAsTheirRoleWithoutTheExecutionRolesPermission(String integration, String form)
            throws Exception {
        Target target = target(integration);
        String executionRole = role(STATES_TRUST, ASSUME);
        String taskRole = role(trusting(executionRole), target.grant());
        Map<String, Object> task = "jsonata".equals(form)
                ? new LinkedHashMap<>(Map.of("Type", "Task", "QueryLanguage", "JSONata",
                        "Resource", "arn:aws:states:::" + target.integration(), "Arguments", target.arguments(),
                        "Credentials", Map.of("RoleArn", "{% $states.input.role %}"), "End", true))
                : jsonPathTask(target, taskRole);

        String execution = start(machine(target, task, executionRole), MAPPER.writeValueAsString(Map.of("role", taskRole)));

        assertAnsweredByTheService(terminal(execution), target);
        target.reached().check();
        assertEquals(taskRole, eventsOfType(execution, "TaskScheduled").getFirst()
                .path("taskScheduledEventDetails").path("taskCredentials").path("roleArn").asString());
    }

    @ParameterizedTest
    @MethodSource("eachIntegration")
    void aRoleTheExecutionRoleCannotAssumeFailsInTheNestedForm(String integration) throws Exception {
        Target target = target(integration);
        String executionRole = role(STATES_TRUST, target.grant());
        String taskRole = role(STATES_TRUST, target.grant());

        Response completed = terminal(start(machine(target, jsonPathTask(target, taskRole), executionRole), "{}"));

        assertFailed(completed, "States.TaskFailed");
        assertTrue(completed.jsonPath().getString("cause").contains("is not authorized to assume"), completed.asString());
        target.notReached().check();
    }

    @ParameterizedTest
    @MethodSource("eachIntegration")
    void aCredentialsRoleNotAllowedTheActionIsRefusedEvenIfTheExecutionRoleIs(String integration) throws Exception {
        Target target = target(integration);
        String executionRole = role(STATES_TRUST, policy(List.of(
                Map.of("Effect", "Allow", "Action", List.of(target.action()), "Resource", List.of(target.resourceArn())),
                Map.of("Effect", "Allow", "Action", List.of("sts:AssumeRole"), "Resource", List.of("*")))));
        String taskRole = role(trusting(executionRole), READ_ONLY);

        assertFailed(terminal(start(machine(target, jsonPathTask(target, taskRole), executionRole), "{}")), target.error());
        target.notReached().check();
    }

    /**
     * A refusal is caught under its own error name for every integration. The Retry path in front of
     * the Catch is the same for all of them and costs a real one-second interval, so one integration
     * proves it.
     */
    @ParameterizedTest
    @MethodSource("eachIntegration")
    void aRefusalCanBeRetriedAndCaught(String integration) throws Exception {
        Target target = target(integration);
        Map<String, Object> task = jsonPathTask(target, null);
        boolean retried = eachIntegration().findFirst().orElseThrow().equals(integration);
        if (retried) {
            task.put("Retry", List.of(Map.of("ErrorEquals", List.of(target.error()), "IntervalSeconds", 1,
                    "BackoffRate", 1.0, "MaxAttempts", 1)));
        }
        task.put("Catch", List.of(Map.of("ErrorEquals", List.of(target.error()), "Next", "Recovered")));
        task.remove("End");
        task.put("Next", "Done");
        String definition = MAPPER.writeValueAsString(Map.of("StartAt", "Send", "States", Map.of("Send", task,
                "Done", Map.of("Type", "Pass", "End", true), "Recovered", Map.of("Type", "Pass", "End", true))));
        String execution = start(machineWithDefinition(target.machineName(), definition, role(STATES_TRUST, READ_ONLY)), "{}");

        assertEquals("SUCCEEDED", terminal(execution).jsonPath().getString("status"));
        assertEquals(retried ? 2 : 1, eventsOfType(execution, "TaskFailed").size());
        assertEquals(target.error(), eventsOfType(execution, "TaskFailed").getLast()
                .path("taskFailedEventDetails").path("error").asString());
    }

    /**
     * A schedule passes the role its target runs as, and a stack operation the service role it names, as the same
     * request made directly does: a role allowed the action alone is refused, which the CDK's grants avoid.
     */
    @ParameterizedTest
    @ValueSource(strings = {"aws-sdk:scheduler:createSchedule", "aws-sdk:scheduler:updateSchedule",
            "aws-sdk:cloudformation:createStack", "aws-sdk:cloudformation:createStackSet"})
    void aRoleTheRequestPassesNeedsPassRole(String integration) throws Exception {
        Target target = passingARole(target(integration));

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, allow(target.resourceArn(), target.action()))), "{}"));
        assertFailed(refused, target.error());
        String cause = refused.jsonPath().getString("cause");
        assertTrue(cause.contains("iam:PassRole") && cause.contains(target.passedRole()), cause);
        target.notReached().check();

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, target.grant())), "{}"));
        assertAnsweredByTheService(allowed, target);
        target.reached().check();
    }

    /**
     * Tags a stack is created with need {@code cloudformation:TagResource} on the stack, with {@code CreateStack} as
     * {@code cloudformation:CreateAction}, as a direct {@code CreateStack} does, and {@code CreateStack} itself is
     * checked with them: a role allowed {@code CreateStack} alone is refused and creates nothing.
     */
    @Test
    void tagsAStackIsCreatedWithNeedTagResource() throws Exception {
        Target untagged = target("aws-sdk:cloudformation:createStack");
        Map<String, Object> arguments = new LinkedHashMap<>(untagged.arguments());
        arguments.put("Tags", List.of(Map.of("Key", "team", "Value", "data")));
        Target target = new Target(untagged.integration(), untagged.machineName(), arguments, untagged.action(),
                untagged.resourceArn(), untagged.error(), untagged.serviceError(), untagged.reached(),
                untagged.notReached(), untagged.passedRole(), untagged.companions());
        Map<String, Object> createStack = Map.of("Effect", "Allow", "Action", List.of(target.action()),
                "Resource", List.of(target.resourceArn()),
                "Condition", Map.of("StringEquals", Map.of("aws:RequestTag/team", "data")));

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, target.grantWith(createStack))), "{}"));
        assertFailed(refused, target.error());
        assertTrue(refused.jsonPath().getString("cause").contains("cloudformation:TagResource"), refused.asString());
        target.notReached().check();

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, policy(List.of(createStack, Map.of("Effect", "Allow",
                        "Action", List.of("cloudformation:TagResource"), "Resource", List.of(target.resourceArn()),
                        "Condition", Map.of("StringEquals", Map.of("cloudformation:CreateAction", "CreateStack"))))))),
                "{}"));
        assertAnsweredByTheService(allowed, target);
        target.reached().check();
        // The tags checked are the ones the stack gets, as a direct CreateStack's are.
        Response described = cloudFormation("DescribeStacks",
                Map.of("StackName", arguments.get("StackName").toString()));
        described.then().statusCode(200);
        assertEquals("data", described.xmlPath()
                .getString("**.find { it.name() == 'Tags' }.member.find { it.Key == 'team' }.Value"),
                described.asString());
    }

    /**
     * A stack's tags need {@code cloudformation:TagResource} however the task spells the members naming them, as the
     * Query form the task sends is what is checked.
     */
    @ParameterizedTest
    @ValueSource(strings = {"{\"Tags.member.1.Key\":\"team\",\"Tags.member.1.Value\":\"data\"}",
            "{\"Tags.member\":{\"1\":{\"Key\":\"team\",\"Value\":\"data\"}}}"})
    void aStacksTagsAreCheckedAsTheTaskSendsThem(String tags) throws Exception {
        Target target = target("aws-sdk:cloudformation:createStack");
        Map<String, Object> arguments = new LinkedHashMap<>(target.arguments());
        MAPPER.readTree(tags).properties()
                .forEach(tag -> arguments.put(tag.getKey(), MAPPER.convertValue(tag.getValue(), Object.class)));
        Map<String, Object> task = Map.of("Type", "Task", "Resource", "arn:aws:states:::" + target.integration(),
                "Parameters", arguments, "End", true);

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, target.grant())), "{}"));

        assertFailed(refused, target.error());
        assertTrue(refused.jsonPath().getString("cause").contains("cloudformation:TagResource"), refused.asString());
        target.notReached().check();
    }

    /** A schedule named by a number is the one of that name, and its call is checked on it. */
    @Test
    void aScheduleNamedByANumberIsCheckedOnTheOneOfThatName() throws Exception {
        long number = ThreadLocalRandom.current().nextLong(1_000_000_000L, Long.MAX_VALUE);
        String name = Long.toString(number);
        cleanup.register(() -> scheduler("DELETE", name, null));
        Map<String, Object> arguments = new LinkedHashMap<>(scheduleRequest(name, "rate(1 hour)"));
        arguments.put("Name", number);
        Map<String, Object> task = Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:scheduler:createSchedule", "Parameters", arguments, "End", true);
        Map<String, Object> pass = Map.of("Effect", "Allow", "Action", "iam:PassRole", "Resource", scheduleRole());

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, policy(List.of(pass)))), "{}"));
        assertFailed(refused, "Scheduler.SchedulerException");
        assertTrue(refused.jsonPath().getString("cause").contains(scheduleArn(name)), refused.asString());
        assertEquals(404, scheduler("GET", name, null).statusCode());

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, policy(List.of(pass, Map.of("Effect", "Allow", "Action", "scheduler:CreateSchedule",
                        "Resource", scheduleArn(name)))))), "{}"));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        assertEquals(200, scheduler("GET", name, null).statusCode());
    }

    /** Scheduler encrypts a schedule's payload with its customer managed key as who creates it, here the task's role. */
    @Test
    void aScheduleUnderAKeyNeedsATaskRoleThatMayUseTheKey() throws Exception {
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT, "kms"),
                "alias/sfn-control-" + UUID.randomUUID());
        String name = schedule();
        cleanup.register(() -> scheduler("DELETE", name, null));
        Map<String, Object> arguments = new LinkedHashMap<>(scheduleRequest(name, "rate(1 hour)"));
        arguments.put("KmsKeyArn", key);
        Map<String, Object> task = Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:scheduler:createSchedule", "Parameters", arguments, "End", true);
        List<Map<String, Object>> create = List.of(
                Map.of("Effect", "Allow", "Action", "iam:PassRole", "Resource", scheduleRole()),
                Map.of("Effect", "Allow", "Action", "scheduler:CreateSchedule", "Resource", scheduleArn(name)));

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, policy(create))), "{}"));
        assertEquals("FAILED", refused.jsonPath().getString("status"), refused.asString());
        assertTrue(refused.jsonPath().getString("cause").contains("Unable to access the KMS key " + key),
                refused.asString());
        assertEquals(404, scheduler("GET", name, null).statusCode());

        List<Map<String, Object>> withKey = new ArrayList<>(create);
        withKey.add(Map.of("Effect", "Allow", "Action", List.of("kms:DescribeKey", "kms:GenerateDataKey"),
                "Resource", key));
        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, policy(withKey))), "{}"));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        assertEquals(key, scheduler("GET", name, null).jsonPath().getString("KmsKeyArn"));
    }

    /**
     * The service role a stack is created with is {@code cloudformation:RoleArn} to the call, as it is to a direct
     * {@code CreateStack}: a Deny of {@code CreateStack} for that role refuses it, and one for another role does not.
     */
    @Test
    void aCreateStackIsCheckedWithItsServiceRoleAsItsRoleArn() throws Exception {
        Target target = passingARole(target("aws-sdk:cloudformation:createStack"));

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, deniedForRoleArn(target, target.passedRole()))), "{}"));
        assertFailed(refused, target.error());
        assertTrue(refused.jsonPath().getString("cause").contains("explicit deny"), refused.asString());
        target.notReached().check();

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, deniedForRoleArn(target, target.passedRole() + "-other"))), "{}"));
        assertAnsweredByTheService(allowed, target);
        target.reached().check();
    }

    /** A stack a task creates without a service role acts with the task's role on its resources. */
    @ParameterizedTest
    @CsvSource({"false,ROLLBACK_COMPLETE,404", "true,CREATE_COMPLETE,200"})
    void aStackATaskCreatesMakesItsResourcesAsTheTasksRole(boolean allowed, String status, int found) throws Exception {
        Target made = target("aws-sdk:cloudformation:createStack");
        String name = made.arguments().get("StackName").toString();
        String roleName = "made-" + UUID.randomUUID();
        Map<String, Object> arguments = new LinkedHashMap<>(made.arguments());
        arguments.put("Capabilities", List.of("CAPABILITY_NAMED_IAM"));
        arguments.put("TemplateBody", "{\"Resources\":{\"Role\":{\"Type\":\"AWS::IAM::Role\",\"Properties\":{\"RoleName\":\""
                + roleName + "\",\"AssumeRolePolicyDocument\":" + LAMBDA_TRUST + "}}}}");
        Target target = new Target(made.integration(), made.machineName(), arguments, made.action(),
                made.resourceArn(), made.error(), made.serviceError(), made.reached(), made.notReached(),
                made.passedRole(), made.companions());
        Map<String, Object> create = Map.of("Effect", "Allow", "Action", List.of(made.action()), "Resource", List.of("*"));
        Map<String, Object> role = Map.of("Effect", "Allow", "Action", List.of("iam:CreateRole"),
                "Resource", List.of("arn:aws:iam::" + ACCOUNT + ":role/" + roleName));

        assertAnsweredByTheService(terminal(start(machine("sfn-control-" + UUID.randomUUID(), jsonPathTask(target, null),
                role(STATES_TRUST, policy(allowed ? List.of(create, role) : List.of(create)))), "{}")), target);

        assertEquals(status, CfnStackWaits.awaitTerminal(name, auth(ACCOUNT, "cloudformation")).status());
        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "GetRole", "RoleName", roleName)
                .statusCode(found);
        if (!allowed) {
            String reason = CfnStackWaits.failedResourceReason(name, auth(ACCOUNT, "cloudformation"));
            assertTrue(reason.contains("iam:CreateRole") && reason.contains("assumed-role/"), reason);
        }
    }

    /**
     * {@code target}'s action on its resource and {@code iam:PassRole} on the role it passes, with a Deny of the
     * action for a request whose {@code cloudformation:RoleArn} is {@code roleArn}.
     */
    private static String deniedForRoleArn(Target target, String roleArn) {
        return policy(List.of(
                Map.of("Effect", "Allow", "Action", List.of(target.action()),
                        "Resource", List.of(target.resourceArn())),
                Map.of("Effect", "Allow", "Action", List.of("iam:PassRole"), "Resource", List.of(target.passedRole())),
                Map.of("Effect", "Deny", "Action", List.of(target.action()), "Resource", List.of("*"),
                        "Condition", Map.of("StringEquals", Map.of("cloudformation:RoleArn", roleArn)))));
    }

    /** {@code target} naming a service role when it is a stack it creates, which the others already pass. */
    private Target passingARole(Target target) {
        if (!"aws-sdk:cloudformation:createStack".equals(target.integration())) {
            return target;
        }
        String serviceRole = role(CLOUDFORMATION_TRUST, READ_ONLY);
        Map<String, Object> arguments = new LinkedHashMap<>(target.arguments());
        arguments.put("RoleARN", serviceRole);
        return new Target(target.integration(), target.machineName(), arguments, target.action(),
                target.resourceArn(), target.error(), target.serviceError(), target.reached(), target.notReached(),
                serviceRole, target.companions());
    }

    /** Every integration mapped to a permission serves its callback form, and refuses it the same way. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "aws-sdk:scheduler:createSchedule|Scheduler.SchedulerException|{\"Name\":\"n\"}",
            "aws-sdk:scheduler:deleteSchedule|Scheduler.SchedulerException|{\"Name\":\"n\"}",
            "aws-sdk:cloudformation:listStacks|CloudFormation.CloudFormationException|{}",
            "http:invoke|States.Http.AccessDeniedException|{\"ApiEndpoint\":\"http://localhost:1/\",\"Method\":\"GET\"}",
            "aws-sdk:ec2:describeRegions|Ec2.Ec2Exception|{}",
            "aws-sdk:lambda:listEventSourceMappings|Lambda.LambdaException|{}",
            "aws-sdk:sfn:describeMapRun|Sfn.SfnException|{\"MapRunArn\":\"arn:aws:states:us-east-1:000000000472:mapRun:m/l:i\"}",
            "states:startExecution|StepFunctions.AWSStepFunctionsException|{\"StateMachineArn\":\"arn:aws:states:us-east-1:000000000472:stateMachine:child\"}",
            "sqs:sendMessage|SQS.AmazonSQSException|{\"QueueUrl\":\"q\",\"MessageBody\":\"m\"}",
            "aws-sdk:sqs:sendMessage|Sqs.SqsException|{\"QueueUrl\":\"q\",\"MessageBody\":\"m\"}",
            "sns:publish|SNS.AuthorizationErrorException|{\"TopicArn\":\"arn:aws:sns:us-east-1:000000000472:t\"}",
            "aws-sdk:sns:publish|Sns.AuthorizationErrorException|{\"TopicArn\":\"arn:aws:sns:us-east-1:000000000472:t\"}",
            "events:putEvents|EventBridge.AmazonEventBridgeException|{\"Entries\":[{\"Source\":\"s\"}]}",
            "dynamodb:putItem|DynamoDB.AmazonDynamoDBException|{\"TableName\":\"t\"}",
            "aws-sdk:dynamodb:putItem|DynamoDb.DynamoDbException|{\"TableName\":\"t\"}",
            "s3:putObject|S3.S3Exception|{\"Bucket\":\"b\",\"Key\":\"k\"}",
            "aws-sdk:s3:putObject|S3.S3Exception|{\"Bucket\":\"b\",\"Key\":\"k\"}",
            "aws-sdk:rdsdata:executeStatement|RdsData.AccessDeniedException|{\"ResourceArn\":\"arn:aws:rds:us-east-1:000000000472:cluster:c\"}",
            "aws-sdk:redshiftdata:listStatements|RedshiftData.RedshiftDataException|{}",
            "aws-sdk:ecs:listServices|Ecs.AccessDeniedException|{}"})
    void waitForTaskTokenIsRefusedWithoutWaiting(String integration, String error, String arguments) throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::" + integration + ".waitForTaskToken",
                "Parameters", MAPPER.readValue(arguments, Map.class), "End", true));

        assertFailed(terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}")), error);
    }

    /** With the permission, the callback form calls the service and then waits on its token. */
    @ParameterizedTest
    @ValueSource(strings = {"aws-sdk:scheduler:createSchedule", "http:invoke", "aws-sdk:ec2:describeRegions",
            "states:startExecution"})
    void waitForTaskTokenAllowedReachesTheServiceAndWaits(String integration) throws Exception {
        Target target = target(integration);
        Map<String, Object> task = jsonPathTask(target, null);
        task.put("Resource", "arn:aws:states:::" + integration + ".waitForTaskToken");

        String execution = start(machine(target, task, role(STATES_TRUST, target.grant())), "{}");

        awaiting("the task to start").until(() -> !eventsOfType(execution, "TaskStarted").isEmpty());
        target.awaitReached().check();
        assertEquals("RUNNING", request("DescribeExecution", Map.of("executionArn", execution))
                .jsonPath().getString("status"));
    }

    private Response listAliases(String trust, String policy, Map<String, Object> credentials) throws Exception {
        return call("kms:listAliases", role(trust, policy), credentials);
    }

    private Response call(String api, String role, Map<String, Object> credentials) throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task", "Resource",
                "arn:aws:states:::aws-sdk:" + api, "Parameters", Map.of(), "End", true));
        task.putAll(credentials);
        return terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role), "{}"));
    }

    @Test
    void anActionOfAnyService_isDecidedByTheServiceOnTheTasksRole() throws Exception {
        Response allowed = listAliases(STATES_TRUST, allow("*", "kms:ListAliases"), Map.of());
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());

        Response denied = listAliases(STATES_TRUST, READ_ONLY, Map.of());
        assertFailed(denied, "Kms.KmsException");
        assertTrue(denied.jsonPath().getString("cause").contains("is not authorized to perform: kms:ListAliases"),
                denied.asString());
    }

    @Test
    void anActionOfAnyService_runsAsTheCredentialsRole() throws Exception {
        String credentials = role(STATES_TRUST.replace("\"Service\":\"states.amazonaws.com\"",
                "\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\""), allow("*", "kms:ListAliases"));

        Response allowed = listAliases(STATES_TRUST, ASSUME, Map.of("Credentials", Map.of("RoleArn", credentials)));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        assertFailed(listAliases(STATES_TRUST, allow("*", "kms:ListAliases"),
                Map.of("Credentials", Map.of("RoleArn", credentials))), "States.TaskFailed");
    }

    /** The execution role assumes the role of the task's Credentials, whose account the call then runs in. */
    @Test
    void anActionOfAnyService_runsInTheAccountOfTheCredentialsRole() throws Exception {
        String read = allow("*", "events:DescribeEventBus");
        String executionRole = role(STATES_TRUST, allow("*", "events:DescribeEventBus", "sts:AssumeRole"));
        String foreignRole = sfn().role(OTHER_ACCOUNT, "sfn-control-", trusting(executionRole), read);
        String forStepFunctions = sfn().role(OTHER_ACCOUNT, "sfn-control-", STATES_TRUST, read);

        assertEventBusOf(ACCOUNT, call("eventbridge:describeEventBus", executionRole, Map.of()));
        assertEventBusOf(OTHER_ACCOUNT, call("eventbridge:describeEventBus", executionRole,
                Map.of("Credentials", Map.of("RoleArn", foreignRole))));
        assertFailed(call("eventbridge:describeEventBus", executionRole,
                Map.of("Credentials", Map.of("RoleArn", forStepFunctions))), "States.TaskFailed");
    }

    private static void assertEventBusOf(String account, Response completed) {
        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals("arn:aws:events:" + REGION + ":" + account + ":event-bus/default",
                MAPPER.readTree(completed.jsonPath().getString("output")).path("Arn").stringValue());
    }

    @Test
    void anActionOfAnyService_needsARoleThatTrustsStepFunctions() throws Exception {
        assertFailed(listAliases(CLOUDFORMATION_TRUST, allow("*", "kms:ListAliases"), Map.of()), "States.TaskFailed");
    }

    /** Not a form EMR serves, whatever the role is allowed. */
    @Test
    void aFormAnIntegrationDoesNotServeKeepsItsAnswer() throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::elasticmapreduce:addStep.waitForTaskToken",
                "Parameters", Map.of("ClusterId", "j-X"), "End", true));

        Response completed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}"));

        assertFailed(completed, "States.TaskFailed");
        assertTrue(completed.jsonPath().getString("cause").startsWith("Unsupported resource"), completed.asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-sdk:scheduler:getSchedule", "aws-sdk:s3:getObject", "s3:getObject",
            "dynamodb:query", "aws-sdk:rdsdata:batchExecuteStatement", "aws-sdk:lambda:invoke"})
    void anApiNoIntegrationServesKeepsItsAnswerForARoleWithNoPermissions(String integration) throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::" + integration, "Parameters", Map.of("Name", "n"), "End", true));

        Response completed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(LAMBDA_TRUST, READ_ONLY)), "{}"));

        assertFailed(completed, "States.TaskFailed");
        assertTrue(completed.jsonPath().getString("cause").startsWith("Unsupported"), completed.asString());
    }

    /** Step Functions assumes the execution role before that role assumes the one the {@code Credentials} name. */
    @ParameterizedTest
    @ValueSource(strings = {"states:startExecution", "aws-sdk:sfn:startExecution"})
    void aNestedTaskWithCredentialsNeedsAnExecutionRoleThatTrustsStepFunctions(String integration) throws Exception {
        Target target = target(integration);
        String executionRole = role(STATES_TRUST, ASSUME);
        String untrusting = role(LAMBDA_TRUST, ASSUME);

        Response completed = terminal(start(machine(target, jsonPathTask(target,
                role(trusting(executionRole), target.grant())), executionRole), "{}"));
        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        target.reached().check();

        Target refused = target(integration);
        assertFailed(terminal(start(machine(refused, jsonPathTask(refused,
                role(trusting(untrusting), refused.grant())), untrusting), "{}")), "States.TaskFailed");
        refused.notReached().check();
    }

    /** {@code NestedTaskCredentials} does not see the callback form, so it is authorized here, on the Credentials role. */
    @ParameterizedTest
    @CsvSource({"true,STARTED", "false,REFUSED"})
    void aNestedCallbackWithCredentialsIsAuthorizedAsTheirRole(boolean taskRoleAllowed, String outcome) throws Exception {
        Target target = target("states:startExecution");
        String executionRole = role(STATES_TRUST, ASSUME);
        String taskRole = role(trusting(executionRole), taskRoleAllowed ? target.grant() : READ_ONLY);
        Map<String, Object> task = jsonPathTask(target, taskRole);
        task.put("Resource", "arn:aws:states:::states:startExecution.waitForTaskToken");

        String execution = start(machine(target, task, executionRole), "{}");

        if ("REFUSED".equals(outcome)) {
            assertFailed(terminal(execution), target.error());
            target.notReached().check();
        } else {
            target.awaitReached().check();
        }
    }

    @Test
    void aNestedCallbackWithARoleTheExecutionRoleCannotAssumeFailsInTheNestedForm() throws Exception {
        Target target = target("states:startExecution");
        String executionRole = role(STATES_TRUST, target.grant());
        String taskRole = role(STATES_TRUST, target.grant());
        Map<String, Object> task = jsonPathTask(target, taskRole);
        task.put("Resource", "arn:aws:states:::states:startExecution.waitForTaskToken");

        Response completed = terminal(start(machine(target, task, executionRole), "{}"));

        assertFailed(completed, "States.TaskFailed");
        assertTrue(completed.jsonPath().getString("cause").contains("is not authorized to assume"), completed.asString());
        target.notReached().check();
    }

    /** A nested {@code .sync} needs the starting call alone, not {@code states:DescribeExecution} for its wait. */
    @Test
    void aNestedSyncTaskNeedsOnlyTheStartingCall() throws Exception {
        Target target = target("states:startExecution.sync");
        String role = role(STATES_TRUST, allow(target.resourceArn(), "states:StartExecution"));

        assertEquals("SUCCEEDED", terminal(start(machine(target, null, role), "{}")).jsonPath().getString("status"));
    }

    /** The CDK's shape: {@code *} under a {@code StringLike} on the endpoint. */
    @ParameterizedTest
    @CsvSource({"true,SUCCEEDED", "false,FAILED"})
    void anHttpGrantOnAnyResourceIsConditionedOnTheEndpoint(boolean matches, String status) throws Exception {
        Target target = target("http:invoke");
        String pattern = matches ? httpEndpoint() + "*" : "https://elsewhere.example/*";
        String role = role(STATES_TRUST, target.grantWith(Map.of("Effect", "Allow", "Action",
                List.of("states:InvokeHTTPEndpoint"), "Resource", List.of("*"),
                "Condition", Map.of("StringLike", Map.of("states:HTTPEndpoint", pattern)))));

        Response completed = terminal(start(machine(target, null, role), "{}"));

        assertEquals(status, completed.jsonPath().getString("status"), completed.asString());
        assertEquals(matches ? 1 : 0, HTTP_CALLS.get());
    }

    /** The Developer Guide's shape: the state machine, under conditions on the endpoint and the method. */
    @ParameterizedTest
    @CsvSource({"GET,SUCCEEDED", "POST,FAILED"})
    void anHttpGrantOnTheStateMachineIsConditionedOnTheMethod(String method, String status) throws Exception {
        Target target = target("http:invoke");
        String role = role(STATES_TRUST, target.grantWith(Map.of("Effect", "Allow", "Action",
                List.of("states:InvokeHTTPEndpoint"), "Resource", List.of(target.resourceArn()),
                "Condition", Map.of("StringEquals", Map.of("states:HTTPMethod", method),
                        "StringLike", Map.of("states:HTTPEndpoint", httpEndpoint() + "*")))));

        assertEquals(status, terminal(start(machine(target, null, role), "{}")).jsonPath().getString("status"));
    }

    @Test
    void anHttpRequestNamingNoEndpointIsLeftToTheIntegration() throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task", "Resource", "arn:aws:states:::http:invoke",
                "Parameters", Map.of("Method", "GET"), "End", true));

        assertFailed(terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}")),
                "States.Runtime");
    }

    /**
     * The task reads its connection to authorize the request, so it needs the connection's credentials and the
     * secret that holds them, as the CDK's {@code HttpInvoke} grants them: a role lacking either is refused before
     * the endpoint is called.
     */
    @ParameterizedTest
    @CsvSource({"states:InvokeHTTPEndpoint,Events.ConnectionResource.AccessDenied,"
            + "No permissions to call RetrieveConnectionCredentials on the connection resource.",
            "states:InvokeHTTPEndpoint events:RetrieveConnectionCredentials,States.Http.AccessDeniedException,"
                    + "secretsmanager:GetSecretValue",
            "states:InvokeHTTPEndpoint events:RetrieveConnectionCredentials secretsmanager:GetSecretValue,"
                    + "States.Http.AccessDeniedException,secretsmanager:DescribeSecret"})
    void anHttpTaskNeedsTheConnectionsPermissions(String granted, String error, String cause) throws Exception {
        Target target = target("http:invoke");
        Response completed = terminal(start(machine(target, null,
                role(STATES_TRUST, allow("*", granted.split(" ")))), "{}"));

        assertFailed(completed, error);
        assertTrue(completed.jsonPath().getString("cause").contains(cause), completed.asString());
        assertEquals(0, HTTP_CALLS.get());
    }

    @Test
    void anHttpTaskAllowedTheConnectionsPermissionsReachesTheEndpoint() throws Exception {
        Target target = target("http:invoke");
        Response completed = terminal(start(machine(target, null, role(STATES_TRUST, allow("*",
                "states:InvokeHTTPEndpoint", "events:RetrieveConnectionCredentials", "secretsmanager:GetSecretValue",
                "secretsmanager:DescribeSecret"))), "{}"));

        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals(1, HTTP_CALLS.get());
    }

    /** A stack named by name or by id is the one resource, in the id CloudFormation holds for it. */
    @ParameterizedTest
    @ValueSource(strings = {"name", "id"})
    void aStackIsEvaluatedAsItsStoredId(String form) throws Exception {
        String name = "sfn-control-" + UUID.randomUUID();
        String stackId = stack(name);
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:cloudformation:describeStacks",
                "Parameters", Map.of("StackName", "id".equals(form) ? stackId : name), "End", true));

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, allow(stackId, "cloudformation:DescribeStacks"))), "{}"));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}"));
        assertFailed(refused, "CloudFormation.CloudFormationException");
        assertTrue(refused.jsonPath().getString("cause").contains(stackId), refused.asString());
    }

    /** {@code DescribeStacks} with nothing to name lists every stack, so it is on any resource. */
    @Test
    void describeStacksNamingNoStackIsOnAnyResource() throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:cloudformation:describeStacks", "End", true));

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}"));
        assertFailed(refused, "CloudFormation.CloudFormationException");

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, allow("*", "cloudformation:DescribeStacks"))), "{}"));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
    }

    /**
     * A stack or stack set CloudFormation does not hold is evaluated with its id open, as the same request made
     * directly is; allowed there, CloudFormation answers it.
     */
    @ParameterizedTest
    @CsvSource({"deleteStack,StackName,cloudformation:DeleteStack,stack/%s/*",
            "describeStackEvents,StackName,cloudformation:DescribeStackEvents,stack/%s/*",
            "describeStackSet,StackSetName,cloudformation:DescribeStackSet,stackset/%s:*"})
    void aStackCloudFormationDoesNotHoldIsEvaluatedWithItsIdOpen(String api, String member, String action,
                                                                 String resource) throws Exception {
        String name = "no-such-" + UUID.randomUUID();
        String open = String.format(resource, name);
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:cloudformation:" + api,
                "Parameters", Map.of(member, name), "End", true));

        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, READ_ONLY)), "{}"));
        assertFailed(refused, "CloudFormation.CloudFormationException");
        assertTrue(refused.jsonPath().getString("cause").contains(open), refused.asString());

        Response completed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, allow("arn:aws:cloudformation:*:*:" + open, action))), "{}"));
        assertNotEquals("CloudFormation.CloudFormationException", completed.jsonPath().getString("error"),
                completed.asString());
    }

    /**
     * A change set named by its ARN alone gives no {@code StackName}, which the generated request resources fill the
     * stack from, so it is evaluated on any resource, as the same request made directly is.
     */
    @Test
    void aChangeSetNamedByItsArnAloneIsEvaluatedOnAnyResource() throws Exception {
        String name = "sfn-control-" + UUID.randomUUID();
        String stackId = stack(name);
        Response changeSet = cloudFormation("CreateChangeSet", Map.of("StackName", name, "ChangeSetName", "c",
                "TemplateBody", TEMPLATE));
        changeSet.then().statusCode(200);
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:cloudformation:describeChangeSet",
                "Parameters", Map.of("ChangeSetName", changeSet.xmlPath()
                        .getString("CreateChangeSetResponse.CreateChangeSetResult.Id")), "End", true));

        assertEvaluatedOnAnyResource(task, stackId, "cloudformation:DescribeChangeSet");
    }

    /** A physical resource id alone gives no {@code StackName} either, so it is evaluated on any resource too. */
    @Test
    void describeStackResourcesNamingAPhysicalIdAloneIsEvaluatedOnAnyResource() throws Exception {
        String name = "sfn-control-" + UUID.randomUUID();
        String stackId = stack(name);
        String physicalId = cloudFormation("ListStackResources", Map.of("StackName", name)).xmlPath()
                .getString("ListStackResourcesResponse.ListStackResourcesResult.StackResourceSummaries.member.PhysicalResourceId");
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:cloudformation:describeStackResources",
                "Parameters", Map.of("PhysicalResourceId", physicalId), "End", true));

        assertEvaluatedOnAnyResource(task, stackId, "cloudformation:DescribeStackResources");
    }

    /** Refused under a grant on the stack itself, which does not reach {@code *}, and allowed under one on it. */
    private void assertEvaluatedOnAnyResource(Map<String, Object> task, String stackId, String action)
            throws Exception {
        Response refused = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, allow(stackId, action))), "{}"));
        assertFailed(refused, "CloudFormation.CloudFormationException");

        Response allowed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, allow(ANY_RESOURCE, action))), "{}"));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
    }

    /** A token that names no task reaches nothing, so Step Functions answers it whatever the role is allowed. */
    @Test
    void aCallbackWhoseTokenNamesNoTaskIsLeftToStepFunctions() throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:sfn:sendTaskSuccess",
                "Parameters", Map.of("TaskToken", "no-such-token", "Output", "{}"), "End", true));

        assertFailed(terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}")),
                "Sfn.InvalidTokenException");
    }

    /** A secret named by its name is evaluated on its stored ARN, random suffix included. */
    @Test
    void aSecretNamedByItsNameIsEvaluatedOnItsStoredArn() throws Exception {
        String name = "sfn-control-" + UUID.randomUUID();
        String arn = secret(name);
        assertFalse(arn.endsWith(name), arn);
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:secretsmanager:describeSecret",
                "Parameters", Map.of("SecretId", name), "End", true));

        Response completed = terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                role(STATES_TRUST, allow(arn, "secretsmanager:DescribeSecret"))), "{}"));

        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
    }

    /**
     * A name no secret goes by is checked as a direct request naming it is, with the random suffix open: a role not
     * allowed it is refused, and one allowed it there reaches Secrets Manager, which has no such secret.
     */
    @Test
    void aSecretNameThatNamesNoSecretIsCheckedWithItsSuffixOpen() throws Exception {
        String name = "no-such-" + UUID.randomUUID();
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:secretsmanager:describeSecret",
                "Parameters", Map.of("SecretId", name), "End", true));
        String openSuffix = "arn:aws:secretsmanager:" + REGION + ":" + ACCOUNT + ":secret:" + name + "-??????";

        assertFailed(terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, role(STATES_TRUST, READ_ONLY)), "{}")),
                "SecretsManager.SecretsManagerException");
        assertFailed(terminal(start(machine("sfn-control-" + UUID.randomUUID(), task,
                        role(STATES_TRUST, allow(openSuffix, "secretsmanager:DescribeSecret"))), "{}")),
                "SecretsManager.ResourceNotFoundException");
    }

    /** The task's request gives {@code secretsmanager:SecretId} as the same request made directly does. */
    @Test
    void aSecretIsCheckedWithTheSecretTheRequestNames() throws Exception {
        String own = "sfn-control-own-" + UUID.randomUUID();
        String other = "sfn-control-other-" + UUID.randomUUID();
        String ownArn = secret(own);
        String otherArn = secret(other);
        Map<String, Object> named = Map.of("StringEquals", Map.of("secretsmanager:SecretId", ownArn));
        String allowed = role(STATES_TRUST, policy(List.of(Map.of("Effect", "Allow",
                "Action", "secretsmanager:DescribeSecret", "Resource", "*", "Condition", named))));
        String denied = role(STATES_TRUST, policy(List.of(
                Map.of("Effect", "Allow", "Action", "secretsmanager:DescribeSecret", "Resource", "*"),
                Map.of("Effect", "Deny", "Action", "secretsmanager:DescribeSecret", "Resource", "*",
                        "Condition", named))));

        for (String secret : List.of(own, ownArn)) {
            assertEquals("SUCCEEDED", describeSecret(secret, allowed).getString("status"), secret);
            assertEquals("SecretsManager.SecretsManagerException", describeSecret(secret, denied).getString("error"),
                    secret);
        }
        for (String secret : List.of(other, otherArn)) {
            assertEquals("SecretsManager.SecretsManagerException", describeSecret(secret, allowed).getString("error"),
                    secret);
            assertEquals("SUCCEEDED", describeSecret(secret, denied).getString("status"), secret);
        }
    }

    private JsonPath describeSecret(String secret, String role) throws Exception {
        return terminal(start(machine("sfn-control-" + UUID.randomUUID(), Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:secretsmanager:describeSecret",
                "Parameters", Map.of("SecretId", secret), "End", true), role), "{}")).jsonPath();
    }

    /**
     * A task starting a version of a state machine is checked on the state machine, with the version as
     * {@code states:StateMachineQualifier}, whichever role its calls run as.
     */
    @ParameterizedTest
    @CsvSource({"states:startExecution,false", "states:startExecution,true", "states:startExecution.sync,false",
            "states:startExecution.sync:2,true", "aws-sdk:sfn:startExecution,false", "aws-sdk:sfn:startExecution,true",
            "aws-sdk:sfn:startSyncExecution,false", "aws-sdk:sfn:startSyncExecution,true"})
    void aStartIsCheckedWithTheVersionTheRequestNames(String integration, boolean credentials) throws Exception {
        Target target = target(integration);
        String child = target.resourceArn();
        String first = publish(child, "first");
        String second = publish(child, "second");
        Map<String, Object> version = Map.of("ForAnyValue:StringEquals", Map.of("states:StateMachineQualifier",
                first.substring(first.lastIndexOf(':') + 1)));
        String allowed = policy(List.of(Map.of("Effect", "Allow", "Action", target.action(), "Resource", child,
                "Condition", version)));
        String denied = policy(List.of(
                Map.of("Effect", "Allow", "Action", target.action(), "Resource", child),
                Map.of("Effect", "Deny", "Action", target.action(), "Resource", child, "Condition", version)));

        assertEquals("SUCCEEDED", startChild(integration, first, allowed, credentials).getString("status"));
        assertEquals("SUCCEEDED", startChild(integration, second, denied, credentials).getString("status"));
        assertEquals("SUCCEEDED", startChild(integration, child, denied, credentials).getString("status"));
        for (JsonPath refused : List.of(startChild(integration, second, allowed, credentials),
                startChild(integration, child, allowed, credentials),
                startChild(integration, first, denied, credentials))) {
            assertEquals("FAILED", refused.getString("status"), refused.prettify());
            assertEquals(target.error(), refused.getString("error"), refused.prettify());
        }
    }

    private String publish(String machine, String comment) {
        Response updated = request("UpdateStateMachine", Map.of("stateMachineArn", machine, "publish", true,
                "definition", CHILD_DEFINITION.replace("{\"StartAt\"", "{\"Comment\":\"" + comment + "\",\"StartAt\"")));
        updated.then().statusCode(200);
        return updated.jsonPath().getString("stateMachineVersionArn");
    }

    static Stream<Arguments> startsNamingTwoMachines() {
        return Stream.of("states:startExecution", "states:startExecution.sync:2", "aws-sdk:sfn:startExecution",
                        "aws-sdk:sfn:startSyncExecution")
                .flatMap(integration -> Stream.of(true, false)
                        .flatMap(credentials -> Stream.of(true, false)
                                .map(pascalCaseFirst -> Arguments.of(integration, credentials, pascalCaseFirst))));
    }

    /**
     * A task naming a state machine in each spelling of the member starts the PascalCase one, as "parameters in Step
     * Functions are expressed in PascalCase", and is checked on it, whichever role its calls run as.
     */
    @ParameterizedTest
    @MethodSource("startsNamingTwoMachines")
    void aStartIsCheckedOnTheMachineItStarts(String integration, boolean credentials, boolean pascalCaseFirst)
            throws Exception {
        Target started = target(integration);
        Target other = target(integration);
        Map<String, Object> arguments = new LinkedHashMap<>();
        if (pascalCaseFirst) {
            arguments.put("StateMachineArn", started.resourceArn());
        }
        arguments.put("stateMachineArn", other.resourceArn());
        arguments.put("StateMachineArn", started.resourceArn());

        JsonPath refused = startChild(integration, arguments, other.grant(), credentials);
        assertEquals("FAILED", refused.getString("status"), refused.prettify());
        assertEquals(started.error(), refused.getString("error"), refused.prettify());
        started.notReached().check();

        JsonPath allowed = startChild(integration, arguments, started.grant(), credentials);
        assertEquals("SUCCEEDED", allowed.getString("status"), allowed.prettify());
        String name = started.resourceArn().substring(started.resourceArn().lastIndexOf(':') + 1);
        assertTrue(allowed.getString("output").contains(name), allowed.prettify());
        started.reached().check();
        other.notReached().check();
    }

    private JsonPath startChild(String integration, String child, String policy, boolean credentials) throws Exception {
        return startChild(integration, Map.of("StateMachineArn", child), policy, credentials);
    }

    /** Runs a task starting the state machine {@code arguments} name, whose calls run as a role with {@code policy}. */
    private JsonPath startChild(String integration, Map<String, ?> arguments, String policy, boolean credentials)
            throws Exception {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::" + integration, "Parameters", arguments, "End", true));
        String executionRole = role(STATES_TRUST, credentials ? ASSUME : policy);
        if (credentials) {
            task.put("Credentials", Map.of("RoleArn", role(trusting(executionRole), policy)));
        }
        return terminal(start(machine("sfn-control-" + UUID.randomUUID(), task, executionRole), "{}")).jsonPath();
    }

    private Target target(String integration) throws Exception {
        String machine = "sfn-control-" + UUID.randomUUID();
        return switch (integration) {
            case "aws-sdk:scheduler:createSchedule" -> {
                String name = schedule();
                cleanup.register(() -> scheduler("DELETE", name, null));
                yield target(integration, machine, scheduleRequest(name, "rate(1 hour)"), "scheduler:CreateSchedule",
                        scheduleArn(name), "Scheduler.SchedulerException", null,
                        () -> assertEquals(200, scheduler("GET", name, null).statusCode()),
                        () -> assertEquals(404, scheduler("GET", name, null).statusCode()), scheduleRole());
            }
            case "aws-sdk:scheduler:updateSchedule" -> {
                String name = existingSchedule();
                yield target(integration, machine, scheduleRequest(name, "rate(2 hours)"), "scheduler:UpdateSchedule",
                        scheduleArn(name), "Scheduler.SchedulerException", null,
                        () -> assertEquals("rate(2 hours)", scheduler("GET", name, null).jsonPath().getString("ScheduleExpression")),
                        () -> assertEquals("rate(1 hour)", scheduler("GET", name, null).jsonPath().getString("ScheduleExpression")),
                        scheduleRole());
            }
            case "aws-sdk:scheduler:deleteSchedule" -> {
                String name = existingSchedule();
                yield target(integration, machine, Map.of("Name", name), "scheduler:DeleteSchedule", scheduleArn(name),
                        "Scheduler.SchedulerException", null,
                        () -> assertEquals(404, scheduler("GET", name, null).statusCode()),
                        () -> assertEquals(200, scheduler("GET", name, null).statusCode()));
            }
            case "aws-sdk:cloudformation:createStack" -> {
                String name = "sfn-control-" + UUID.randomUUID();
                cleanup.register(() -> cloudFormation("DeleteStack", Map.of("StackName", name)));
                yield target(integration, machine, Map.of("StackName", name, "TemplateBody", TEMPLATE),
                        "cloudformation:CreateStack", "arn:aws:cloudformation:" + REGION + ":" + ACCOUNT + ":stack/" + name + "/*",
                        "CloudFormation.CloudFormationException", null,
                        () -> assertEquals(200, cloudFormation("DescribeStacks", Map.of("StackName", name)).statusCode()),
                        () -> assertEquals(400, cloudFormation("DescribeStacks", Map.of("StackName", name)).statusCode()));
            }
            case "aws-sdk:cloudformation:describeStacks" -> {
                String name = "sfn-control-" + UUID.randomUUID();
                yield target(integration, machine, Map.of("StackName", name), "cloudformation:DescribeStacks", stack(name),
                        "CloudFormation.CloudFormationException", null, NOTHING_TO_READ, NOTHING_TO_READ);
            }
            case "aws-sdk:cloudformation:deleteStack" -> {
                String name = "sfn-control-" + UUID.randomUUID();
                String id = stack(name);
                yield target(integration, machine, Map.of("StackName", name), "cloudformation:DeleteStack", id,
                        "CloudFormation.CloudFormationException", null,
                        () -> awaiting("the stack to go").until(() -> !stackLive(name)), () -> assertTrue(stackLive(name)));
            }
            case "aws-sdk:cloudformation:listStacks" -> target(integration, machine, Map.of(), "cloudformation:ListStacks",
                    ANY_RESOURCE, "CloudFormation.CloudFormationException", null, NOTHING_TO_READ, NOTHING_TO_READ);
            case "aws-sdk:cloudformation:describeStackSet" -> {
                String name = "sfn-control-" + UUID.randomUUID();
                yield target(integration, machine, Map.of("StackSetName", name), "cloudformation:DescribeStackSet",
                        stackSet(name), "CloudFormation.CloudFormationException", null, NOTHING_TO_READ,
                        NOTHING_TO_READ);
            }
            case "aws-sdk:cloudformation:createStackSet" -> {
                String name = "sfn-control-" + UUID.randomUUID();
                cleanup.register(() -> cloudFormation("DeleteStackSet", Map.of("StackSetName", name)));
                yield target(integration, machine, Map.of("StackSetName", name, "TemplateBody", TEMPLATE),
                        "cloudformation:CreateStackSet", ANY_RESOURCE, "CloudFormation.CloudFormationException", null,
                        () -> assertEquals(200, cloudFormation("DescribeStackSet", Map.of("StackSetName", name)).statusCode()),
                        () -> assertEquals(404, cloudFormation("DescribeStackSet", Map.of("StackSetName", name)).statusCode()),
                        "arn:aws:iam::" + ACCOUNT + ":role/AWSCloudFormationStackSetAdministrationRole");
            }
            case "http:invoke" -> {
                String connection = connection();
                yield new Target(integration, machine, Map.of("ApiEndpoint", httpEndpoint(), "Method", "GET",
                                "InvocationConfig", Map.of("ConnectionArn", connection)),
                        "states:InvokeHTTPEndpoint", machineArn(machine), "States.Http.AccessDeniedException", null,
                        () -> assertEquals(1, HTTP_CALLS.get()), () -> assertEquals(0, HTTP_CALLS.get()),
                        null, connectionGrants(connection));
            }
            case "aws-sdk:ec2:describeRegions" -> target(integration, machine, Map.of(), "ec2:DescribeRegions", ANY_RESOURCE,
                    "Ec2.Ec2Exception", null, NOTHING_TO_READ, NOTHING_TO_READ);
            case "aws-sdk:lambda:listEventSourceMappings" -> target(integration, machine, Map.of(),
                    "lambda:ListEventSourceMappings", ANY_RESOURCE, "Lambda.LambdaException", null,
                    NOTHING_TO_READ, NOTHING_TO_READ);
            case "aws-sdk:lambda:updateEventSourceMapping" -> {
                String uuid = UUID.randomUUID().toString();
                yield target(integration, machine, Map.of("Uuid", uuid, "BatchSize", 1), "lambda:UpdateEventSourceMapping",
                        "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":event-source-mapping:" + uuid,
                        "Lambda.LambdaException", "Lambda.ResourceNotFoundException", NOTHING_TO_READ, NOTHING_TO_READ);
            }
            case "aws-sdk:secretsmanager:describeSecret" -> {
                String name = "sfn-control-" + UUID.randomUUID();
                yield target(integration, machine, Map.of("SecretId", name), "secretsmanager:DescribeSecret", secret(name),
                        "SecretsManager.SecretsManagerException", null, NOTHING_TO_READ, NOTHING_TO_READ);
            }
            case "aws-sdk:sfn:startExecution" -> childTarget(integration, machine, "states:StartExecution",
                    "Sfn.SfnException", "STANDARD");
            case "aws-sdk:sfn:startSyncExecution" -> childTarget(integration, machine,
                    "states:StartSyncExecution", "Sfn.SfnException", "EXPRESS");
            case "states:startExecution", "states:startExecution.sync", "states:startExecution.sync:2" ->
                    childTarget(integration, machine, "states:StartExecution",
                            "StepFunctions.AWSStepFunctionsException", "STANDARD");
            case "aws-sdk:sfn:sendTaskSuccess" -> callbackTarget(integration, machine, "states:SendTaskSuccess",
                    Map.of("Output", "{}"), "SUCCEEDED");
            case "aws-sdk:sfn:sendTaskFailure" -> callbackTarget(integration, machine, "states:SendTaskFailure",
                    Map.of("Error", "Boom"), "FAILED");
            case "aws-sdk:sfn:describeMapRun" -> {
                String mapRun = "arn:aws:states:" + REGION + ":" + ACCOUNT + ":mapRun:" + machine + "/label:" + UUID.randomUUID();
                yield target(integration, machine, Map.of("MapRunArn", mapRun), "states:DescribeMapRun", mapRun,
                        "Sfn.SfnException", "Sfn.ResourceNotFoundException", NOTHING_TO_READ, NOTHING_TO_READ);
            }
            default -> throw new IllegalArgumentException(integration);
        };
    }

    private Target childTarget(String integration, String machine, String action, String error, String type) {
        String child = "sfn-control-child-" + UUID.randomUUID();
        String arn = machineWithDefinition(child, CHILD_DEFINITION, role(STATES_TRUST, READ_ONLY), type);
        Check notStarted = () -> assertEquals(0, executions(arn));
        Check started = () -> assertEquals(1, executions(arn));
        return "EXPRESS".equals(type)
                ? target(integration, machine, Map.of("StateMachineArn", arn), action, arn, error,
                        null, NOTHING_TO_READ, NOTHING_TO_READ)
                : target(integration, machine, Map.of("StateMachineArn", arn), action, arn, error,
                        null, started, notStarted);
    }

    /** A waiting execution and the token of its activity task, which AWS authorizes a callback on. */
    private Target callbackTarget(String integration, String machine, String action, Map<String, Object> arguments,
                                  String finished) throws Exception {
        String activityName = "sfn-control-" + UUID.randomUUID();
        Response activity = request("CreateActivity", Map.of("name", activityName));
        activity.then().statusCode(200);
        String activityArn = activity.jsonPath().getString("activityArn");
        cleanup.register(() -> request("DeleteActivity", Map.of("activityArn", activityArn)));
        String waiting = start(machine("sfn-control-" + UUID.randomUUID(), new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", activityArn, "End", true)), role(STATES_TRUST, READ_ONLY)), "{}");
        Response task = request("GetActivityTask", Map.of("activityArn", activityArn));
        task.then().statusCode(200);
        Map<String, Object> request = new LinkedHashMap<>(arguments);
        request.put("TaskToken", task.jsonPath().getString("taskToken"));
        return target(integration, machine, request, action, activityArn, "Sfn.SfnException", null,
                () -> assertEquals(finished, terminal(waiting).jsonPath().getString("status")),
                () -> assertEquals("RUNNING", request("DescribeExecution", Map.of("executionArn", waiting))
                        .jsonPath().getString("status")));
    }

    private static Target target(String integration, String machine, Map<String, ?> arguments, String action,
                                 String resourceArn, String error, String serviceError, Check reached, Check notReached) {
        return target(integration, machine, arguments, action, resourceArn, error, serviceError, reached, notReached,
                null);
    }

    private static Target target(String integration, String machine, Map<String, ?> arguments, String action,
                                 String resourceArn, String error, String serviceError, Check reached, Check notReached,
                                 String passedRole) {
        return new Target(integration, machine, arguments, action, resourceArn, error, serviceError, reached, notReached,
                passedRole, List.of());
    }

    /**
     * @param passedRole the role the request passes, which needs {@code iam:PassRole}; null when it passes none
     * @param companions the statements the call also needs, on what its resource uses rather than on the resource
     *                   (an HTTP task's connection and the secret holding its credentials)
     */
    private record Target(String integration, String machineName, Map<String, ?> arguments, String action,
                          String resourceArn, String error, String serviceError, Check reached, Check notReached,
                          String passedRole, List<Map<String, Object>> companions) {

        /** The action on the resource, with {@link #grantWith}'s additions. */
        String grant() {
            return grantWith(Map.of("Effect", "Allow", "Action", List.of(action), "Resource", List.of(resourceArn)));
        }

        /**
         * {@code statement}, {@code iam:PassRole} on the role the request passes, if any, and the {@link #companions}
         * the call also needs.
         */
        String grantWith(Map<String, Object> statement) {
            List<Map<String, Object>> statements = new ArrayList<>();
            statements.add(statement);
            if (passedRole != null) {
                statements.add(Map.of("Effect", "Allow", "Action", List.of("iam:PassRole"),
                        "Resource", List.of(passedRole)));
            }
            statements.addAll(companions);
            return policy(statements);
        }

        /** {@link #reached}, for a task whose execution has not finished: the call happens after the task starts. */
        Check awaitReached() {
            return () -> await("the task to reach its service").atMost(Duration.ofSeconds(10))
                    .pollInterval(Duration.ofMillis(50)).untilAsserted(reached::check);
        }
    }

    @FunctionalInterface
    private interface Check {
        void check() throws Exception;
    }


    private static void assertAnsweredByTheService(Response completed, Target target) {
        if (target.serviceError() == null) {
            assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        } else {
            assertFailed(completed, target.serviceError());
        }
    }

    private static void assertFailed(Response completed, String error) {
        assertEquals("FAILED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals(error, completed.jsonPath().getString("error"), completed.asString());
    }

    private String httpEndpoint() {
        return "http://localhost:" + httpServer.getAddress().getPort() + "/control";
    }

    private static String schedule() {
        return "sfn-control-" + UUID.randomUUID();
    }

    private String existingSchedule() {
        String name = schedule();
        scheduler("POST", name, scheduleRequest(name, "rate(1 hour)")).then().statusCode(200);
        cleanup.register(() -> scheduler("DELETE", name, null));
        return name;
    }

    private Map<String, Object> scheduleRequest(String name, String expression) {
        return Map.of("Name", name, "ScheduleExpression", expression, "FlexibleTimeWindow", Map.of("Mode", "OFF"),
                "Target", Map.of("Arn", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":q", "RoleArn", scheduleRole()));
    }

    /** The role a schedule's target runs as, which EventBridge Scheduler has to be able to assume, once per test. */
    private String scheduleRole() {
        if (scheduleRole == null) {
            scheduleRole = role(SCHEDULER_TRUST, READ_ONLY);
        }
        return scheduleRole;
    }

    private static String scheduleArn(String name) {
        return "arn:aws:scheduler:" + REGION + ":" + ACCOUNT + ":schedule/default/" + name;
    }

    private Response scheduler(String method, String name, Map<String, ?> body) {
        RequestSpecification spec = given().port(baseUri.getPort())
                .header("Authorization", auth(ACCOUNT, "scheduler")).contentType("application/json");
        if (body != null) {
            spec = spec.body(MAPPER.valueToTree(body).toString());
        }
        return spec.request(method, "/schedules/" + name);
    }

    private String stack(String name) throws Exception {
        Response created = cloudFormation("CreateStack", Map.of("StackName", name, "TemplateBody", TEMPLATE));
        created.then().statusCode(200);
        cleanup.register(() -> cloudFormation("DeleteStack", Map.of("StackName", name)));
        awaiting("stack " + name).until(() -> cloudFormation("DescribeStacks", Map.of("StackName", name)).asString()
                .contains("CREATE_COMPLETE"));
        return created.xmlPath().getString("CreateStackResponse.CreateStackResult.StackId");
    }

    private boolean stackLive(String name) {
        return cloudFormation("DescribeStacks", Map.of("StackName", name)).statusCode() == 200;
    }

    private String stackSet(String name) {
        cloudFormation("CreateStackSet", Map.of("StackSetName", name, "TemplateBody", TEMPLATE)).then().statusCode(200);
        cleanup.register(() -> cloudFormation("DeleteStackSet", Map.of("StackSetName", name)));
        String id = cloudFormation("DescribeStackSet", Map.of("StackSetName", name)).xmlPath()
                .getString("DescribeStackSetResponse.DescribeStackSetResult.StackSet.StackSetId");
        return "arn:aws:cloudformation:" + REGION + ":" + ACCOUNT + ":stackset/" + id;
    }

    private Response cloudFormation(String action, Map<String, String> parameters) {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "cloudformation"))
                .contentType("application/x-www-form-urlencoded").formParam("Action", action)
                .formParam("Version", "2010-05-15").formParams(parameters).post("/");
    }

    private String secret(String name) {
        Response created = given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "secretsmanager"))
                .header("X-Amz-Target", "secretsmanager.CreateSecret").contentType("application/x-amz-json-1.1")
                .body(MAPPER.valueToTree(Map.of("Name", name, "SecretString", "s")).toString()).post("/");
        created.then().statusCode(200);
        cleanup.register(() -> given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "secretsmanager"))
                .header("X-Amz-Target", "secretsmanager.DeleteSecret").contentType("application/x-amz-json-1.1")
                .body(MAPPER.valueToTree(Map.of("SecretId", name, "ForceDeleteWithoutRecovery", true)).toString()).post("/"));
        return created.jsonPath().getString("ARN");
    }

    private String connection() {
        String name = "sfn-control-" + UUID.randomUUID();
        Response created = given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "events"))
                .header("X-Amz-Target", "AWSEvents.CreateConnection").contentType("application/x-amz-json-1.1")
                .body(MAPPER.valueToTree(Map.of("Name", name, "AuthorizationType", "API_KEY", "AuthParameters",
                        Map.of("ApiKeyAuthParameters", Map.of("ApiKeyName", "x-api-key", "ApiKeyValue", "k")))).toString())
                .post("/");
        created.then().statusCode(200);
        cleanup.register(() -> given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "events"))
                .header("X-Amz-Target", "AWSEvents.DeleteConnection").contentType("application/x-amz-json-1.1")
                .body(MAPPER.valueToTree(Map.of("Name", name)).toString()).post("/"));
        return created.jsonPath().getString("ConnectionArn");
    }

    /** The CDK's {@code HttpInvoke} grants: the connection's credentials and the secret EventBridge keeps them in. */
    private List<Map<String, Object>> connectionGrants(String connectionArn) {
        String secret = given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "events"))
                .header("X-Amz-Target", "AWSEvents.DescribeConnection").contentType("application/x-amz-json-1.1")
                .body(MAPPER.valueToTree(Map.of("Name", AwsArnUtils.parse(connectionArn).resource().split("/")[1]))
                        .toString())
                .post("/").jsonPath().getString("SecretArn");
        return List.of(Map.of("Effect", "Allow", "Action", List.of("events:RetrieveConnectionCredentials"),
                        "Resource", connectionArn),
                Map.of("Effect", "Allow", "Action",
                        List.of("secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"), "Resource", secret));
    }

    private int executions(String stateMachine) {
        return request("ListExecutions", Map.of("stateMachineArn", stateMachine)).jsonPath().getList("executions").size();
    }


    private static Map<String, Object> jsonPathTask(Target target, String taskRole) {
        Map<String, Object> task = new LinkedHashMap<>(Map.of("Type", "Task",
                "Resource", "arn:aws:states:::" + target.integration(), "Parameters", target.arguments(), "End", true));
        if (taskRole != null) {
            task.put("Credentials", Map.of("RoleArn", taskRole));
        }
        return task;
    }

    private String role(String trust, String policy) {
        return sfn().role(ACCOUNT, "sfn-control-", trust, policy);
    }

    private static String machineArn(String name) {
        return "arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:" + name;
    }

    private String machine(Target target, Map<String, Object> task, String role) throws Exception {
        return machine(target.machineName(), task != null ? task : jsonPathTask(target, null), role);
    }

    private String machine(String name, Map<String, Object> task, String role) throws Exception {
        return machineWithDefinition(name, MAPPER.writeValueAsString(
                Map.of("StartAt", "Send", "States", Map.of("Send", task))), role);
    }

    private String machineWithDefinition(String name, String definition, String role) {
        return machineWithDefinition(name, definition, role, "STANDARD");
    }

    private String machineWithDefinition(String name, String definition, String role, String type) {
        return sfn().createMachineNamed(ACCOUNT, name, definition, type, role);
    }

    private String start(String machine, String input) {
        return sfn().start(ACCOUNT, machine, input);
    }

    private Response terminal(String execution) throws Exception {
        return sfn().terminal(ACCOUNT, execution, 20);
    }

    private List<JsonNode> eventsOfType(String execution, String type) throws Exception {
        return sfn().eventsOfType(ACCOUNT, execution, type);
    }

    private Response request(String action, Map<String, ?> input) {
        return sfn().request(ACCOUNT, action, input);
    }

    private StepFunctionsTestClient sfn() {
        return new StepFunctionsTestClient(baseUri.getPort(), cleanup);
    }

    /** Polls for {@code what} as long and as often as the task tests allow a background start. */
    private static ConditionFactory awaiting(String what) {
        return await(what).atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50));
    }

}
