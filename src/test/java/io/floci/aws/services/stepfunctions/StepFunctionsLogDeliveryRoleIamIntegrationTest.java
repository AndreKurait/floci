package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The execution role of a state machine that logs sets the delivery up: "When you call CreateStateMachine or
 * UpdateStateMachine API endpoints, make sure the IAM role specified in the roleArn parameter provides the necessary
 * permissions". The account itself calls Step Functions, so only the role decides.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsLogDeliveryRoleIamIntegrationTest {

    private static final String ACCOUNT = "639204718356";
    private static final String DEFINITION = """
            {"StartAt":"Done","States":{"Done":{"Type":"Pass","End":true}}}""";
    private static final String NOT_AUTHORIZED =
            "The state machine IAM Role is not authorized to access the Log Destination";
    private static final String NOT_ASSUMABLE = "Neither the global service principal states.amazonaws.com, nor the"
            + " regional one is authorized to assume the provided role.";
    static final List<String> NEEDED = ExecutionLogs.DELIVERY_ACTIONS;

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private StepFunctionsTestClient states;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createClient() {
        states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
    }

    @ParameterizedTest
    @FieldSource("NEEDED")
    void aRoleWithoutOneOfThePermissionsLogsNoStateMachine(String missing) {
        String name = name();
        String weak = role(NEEDED.stream().filter(action -> !action.equals(missing)).toArray(String[]::new));

        assertRefused(NOT_AUTHORIZED, create(name, weak, "ERROR"));

        assertEquals(400, describe(name).statusCode());
        assertEquals(200, create(name, role(NEEDED.toArray(String[]::new)), "ERROR").statusCode());
    }

    /** Step Functions assumes the role for one state machine, which its trust policy can name. */
    @Test
    void aRoleStepFunctionsMayNotAssumeForTheStateMachineLogsNone() {
        String name = name();
        String trusted = states.role(ACCOUNT, "sfn-logs-", trustFor(arn(name)), allow("*", "logs:*"));

        assertRefused(NOT_ASSUMABLE, create(name(), trusted, "ALL"));
        assertRefused(NOT_ASSUMABLE, create(name(), "arn:aws:iam::" + ACCOUNT + ":role/missing", "ALL"));

        assertEquals(200, create(name, trusted, "ALL").statusCode());
    }

    @Test
    void aStateMachineThatDoesNotLogNeedsNoneOfThem() {
        assertEquals(200, create(name(), role("sqs:SendMessage"), "OFF").statusCode());
    }

    /** An update is checked on the role and the logging it leaves the state machine, whichever of them it names. */
    @Test
    void anUpdateIsCheckedOnWhatItLeaves() {
        String name = name();
        String weak = role("sqs:SendMessage");
        String granted = role("logs:*");
        assertEquals(200, create(name, weak, "OFF").statusCode());

        assertRefused(NOT_AUTHORIZED, update(name, Map.of("definition", DEFINITION, "loggingConfiguration", logging("ALL"))));
        assertEquals("OFF", describe(name).jsonPath().getString("loggingConfiguration.level"));

        assertEquals(200, update(name, Map.of("roleArn", granted, "loggingConfiguration", logging("ALL"))).statusCode());
        assertRefused(NOT_AUTHORIZED, update(name, Map.of("roleArn", weak)));
        assertEquals(granted, describe(name).jsonPath().getString("roleArn"));

        assertEquals(200, update(name, Map.of("roleArn", weak, "loggingConfiguration", logging("OFF"))).statusCode());
    }

    private static void assertRefused(String message, Response response) {
        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.jsonPath().getString("__type").endsWith("AccessDeniedException"), response.asString());
        assertEquals(message, response.jsonPath().getString("message"));
    }

    private Response create(String name, String role, String level) {
        cleanup.register(() -> states.request(ACCOUNT, "DeleteStateMachine", Map.of("stateMachineArn", arn(name))));
        return states.request(ACCOUNT, "CreateStateMachine", Map.of("name", name, "definition", DEFINITION,
                "roleArn", role, "loggingConfiguration", logging(level)));
    }

    private Response update(String name, Map<String, Object> changes) {
        Map<String, Object> request = new HashMap<>(changes);
        request.put("stateMachineArn", arn(name));
        return states.request(ACCOUNT, "UpdateStateMachine", request);
    }

    private Response describe(String name) {
        return states.request(ACCOUNT, "DescribeStateMachine", Map.of("stateMachineArn", arn(name)));
    }

    private static Map<String, Object> logging(String level) {
        return Map.of("level", level, "destinations", List.of(Map.of("cloudWatchLogsLogGroup", Map.of("logGroupArn",
                "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:/aws/vendedlogs/states/orders:*"))));
    }

    private String role(String... actions) {
        return states.role(ACCOUNT, "sfn-logs-", STATES_TRUST, allow("*", actions));
    }

    private static String trustFor(String stateMachineArn) {
        return policy(List.of(Map.of("Effect", "Allow", "Principal", Map.of("Service", "states.amazonaws.com"),
                "Action", "sts:AssumeRole",
                "Condition", Map.of("ArnEquals", Map.of("aws:SourceArn", stateMachineArn)))));
    }

    private static String name() {
        return "logged-" + UUID.randomUUID();
    }

    private static String arn(String name) {
        return "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:" + name;
    }
}
