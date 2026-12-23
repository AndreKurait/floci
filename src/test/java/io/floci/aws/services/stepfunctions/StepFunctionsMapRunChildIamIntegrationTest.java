package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.ExecutionListItem;
import software.amazon.awssdk.services.sfn.model.ExecutionStatus;
import software.amazon.awssdk.services.sfn.model.HistoryEvent;
import software.amazon.awssdk.services.sfn.model.SfnException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A child execution of a Distributed Map run has an ARN of its own, {@code execution:<state machine>/<label>:<name>},
 * and DescribeExecution, GetExecutionHistory and StopExecution check that ARN against the caller's policy as it is
 * given. A grant on the parent's executions does not reach a child, a grant on the child does not reach the parent's
 * executions, a deny on the child holds under an allow on everything, and an {@code aws:ResourceTag} condition reads
 * the tags of the state machine whose Map ran the child.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StepFunctionsMapRunChildIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String LABEL = "Fan";
    private static final String DEFINITION = """
            {"QueryLanguage":"JSONata","StartAt":"Fan","States":{"Fan":{"Type":"Map","Label":"Fan","End":true,
              "Items":[1,2],
              "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                "StartAt":"Keep","States":{"Keep":{"Type":"Pass","End":true}}}}}}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Test
    void aGrantOnTheLabelledExecutionArnReachesTheChildrenAndNotTheParentExecution() throws Exception {
        Fixture fixture = fixture("data");
        try (SignedIamUsers.User user = user(List.of(allow("states:DescribeExecution", fixture.childPattern())));
             SfnClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.child())));
            assertDenied(actor, fixture.parent());
        }
    }

    @Test
    void aGrantOnTheStateMachinesOwnExecutionsDoesNotReachItsChildren() throws Exception {
        Fixture fixture = fixture("data");
        try (SignedIamUsers.User user = user(List.of(allow("states:DescribeExecution", fixture.parentPattern())));
             SfnClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.parent())));
            assertDenied(actor, fixture.child());
        }
    }

    @Test
    void aDenyOnAChildHoldsUnderAnAllowOnEverything() throws Exception {
        Fixture fixture = fixture("data");
        try (SignedIamUsers.User user = user(List.of(allow("states:*", "*"),
                Map.of("Effect", "Deny", "Action", "states:DescribeExecution", "Resource", fixture.child())));
             SfnClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDenied(actor, fixture.child());
            assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.parent())));
            assertDoesNotThrow(() -> actor.describeExecution(request -> request.executionArn(fixture.otherChild())));
        }
    }

    @Test
    void theHistoryAndTheStopOfAChildAreCheckedOnItsOwnArn() throws Exception {
        Fixture fixture = fixture("data");
        try (SignedIamUsers.User user = user(List.of(
                allow("states:GetExecutionHistory", fixture.childPattern()),
                allow("states:StopExecution", fixture.parentPattern())));
             SfnClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDoesNotThrow(() -> actor.getExecutionHistory(request -> request.executionArn(fixture.child())));
            SfnException stop = assertThrows(SfnException.class,
                    () -> actor.stopExecution(request -> request.executionArn(fixture.child())));
            assertEquals("AccessDeniedException", stop.awsErrorDetails().errorCode());
        }
    }

    @Test
    void aResourceTagConditionReadsTheTagsOfTheStateMachineWhoseMapRanTheChild() throws Exception {
        Fixture fixture = fixture("data");
        try (SignedIamUsers.User data = user(List.of(tagged("StringEquals", "data")));
             SfnClient dataActor = client(data.accessKeyId(), data.secretAccessKey());
             SignedIamUsers.User web = user(List.of(tagged("StringEquals", "web")));
             SfnClient webActor = client(web.accessKeyId(), web.secretAccessKey())) {
            assertDoesNotThrow(() -> dataActor.describeExecution(request -> request.executionArn(fixture.child())));
            assertDenied(webActor, fixture.child());
        }
    }

    @Test
    void aResourceTagDenyOfTheStateMachineTagsRefusesItsChildren() throws Exception {
        Fixture fixture = fixture("data");
        try (SignedIamUsers.User user = user(List.of(allow("states:*", "*"), Map.of("Effect", "Deny",
                "Action", "states:DescribeExecution", "Resource", "*",
                "Condition", Map.of("StringEquals", Map.of("aws:ResourceTag/team", "data")))));
             SfnClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertDenied(actor, fixture.child());
            assertDenied(actor, fixture.parent());
        }
    }

    private static Map<String, Object> allow(String action, String resource) {
        return Map.of("Effect", "Allow", "Action", action, "Resource", resource);
    }

    private static Map<String, Object> tagged(String operator, String team) {
        return Map.of("Effect", "Allow", "Action", "states:DescribeExecution", "Resource", "*",
                "Condition", Map.of(operator, Map.of("aws:ResourceTag/team", team)));
    }

    private static void assertDenied(SfnClient actor, String executionArn) {
        SfnException denied = assertThrows(SfnException.class,
                () -> actor.describeExecution(request -> request.executionArn(executionArn)));
        assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
    }

    private SignedIamUsers.User user(List<Map<String, Object>> statements) throws Exception {
        return SignedIamUsers.createUser(endpoint, "map-child-", "mapchild",
                MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", statements)));
    }

    private Fixture fixture(String team) {
        String name = "map-child-" + UUID.randomUUID();
        IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.register(iam::close);
        String role = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"states.amazonaws.com"}}]}""")).role().arn();
        cleanup.register(() -> iam.deleteRole(request -> request.roleName(name)));
        iam.putRolePolicy(request -> request.roleName(name).policyName("starts").policyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["states:StartExecution","states:DescribeExecution"],"Resource":"*"}]}"""));
        cleanup.register(() -> iam.deleteRolePolicy(request -> request.roleName(name).policyName("starts")));
        SfnClient admin = client("test", "test");
        cleanup.register(admin::close);
        String machine = admin.createStateMachine(request -> request.name(name).roleArn(role)
                .definition(DEFINITION).tags(tag -> tag.key("team").value(team))).stateMachineArn();
        cleanup.register(() -> admin.deleteStateMachine(request -> request.stateMachineArn(machine)));
        String parent = admin.startExecution(request -> request.stateMachineArn(machine)).executionArn();
        await("the parent execution to finish").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50))
                .until(() -> admin.describeExecution(request -> request.executionArn(parent)).status()
                        != ExecutionStatus.RUNNING);
        DescribeExecutionResponse finished = admin.describeExecution(request -> request.executionArn(parent));
        assertEquals(ExecutionStatus.SUCCEEDED, finished.status(), "cause: " + finished.cause());
        String run = admin.getExecutionHistory(request -> request.executionArn(parent)).events().stream()
                .map(HistoryEvent::mapRunStartedEventDetails)
                .filter(details -> details != null)
                .findFirst().orElseThrow().mapRunArn();
        List<ExecutionListItem> children = admin.listExecutions(request -> request.mapRunArn(run)).executions();
        assertEquals(2, children.size());
        String child = children.get(0).executionArn();
        String otherChild = children.get(1).executionArn();
        String executionPrefix = machine.replace(":stateMachine:", ":execution:");
        assertTrue(child.startsWith(executionPrefix + "/" + LABEL + ":"), "unexpected child ARN: " + child);
        assertFalse(parent.startsWith(executionPrefix + "/"), "unexpected parent ARN: " + parent);
        return new Fixture(parent, child, otherChild, executionPrefix + "/" + LABEL + ":*", executionPrefix + ":*");
    }

    private SfnClient client(String access, String secret) {
        return SfnClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .build();
    }

    private record Fixture(String parent, String child, String otherChild, String childPattern,
                           String parentPattern) {
    }
}
