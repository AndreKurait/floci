package io.floci.aws.services.swf;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.swf.SwfClient;
import software.amazon.awssdk.services.swf.model.HistoryEvent;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a workflow's function is invoked as its {@code lambdaRole}, which has to trust Amazon SWF for
 * the domain and to allow the function. No function is made: the answer for one that is allowed is that there is none.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SwfLambdaRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource
    URI endpoint;

    @Inject
    IamService iam;

    private final String name = "swf-lambda-role-" + UUID.randomUUID();
    private final String role = "arn:aws:iam::" + ACCOUNT + ":role/" + name;
    private SwfClient swf;

    @BeforeEach
    void setUp() {
        swf = SwfClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClient(UrlConnectionHttpClient.create())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        swf.registerDomain(request -> request.name(name).workflowExecutionRetentionPeriodInDays("1"));
        swf.registerWorkflowType(request -> request.domain(name).name("orders").version("1")
                .defaultTaskList(list -> list.name(name)).defaultTaskStartToCloseTimeout("60")
                .defaultExecutionStartToCloseTimeout("60").defaultChildPolicy("TERMINATE").defaultLambdaRole(role));
        iam.createRole(name, "/", trust("lambda.amazonaws.com", name), null, 0, null);
        allow(name);
    }

    @AfterEach
    void cleanUp() {
        iam.deleteRolePolicy(name, "Invoke");
        iam.deleteRole(name);
        swf.deprecateDomain(request -> request.name(name));
        swf.close();
    }

    @Test
    void aFunctionIsInvokedOnlyByARoleThatTrustsSwfForTheDomainAndAllowsIt() {
        assertNotStarted(outcome("another-service"));

        iam.updateAssumeRolePolicy(name, trust("swf.amazonaws.com", name + "-other"));
        assertNotStarted(outcome("another-domain"));

        iam.updateAssumeRolePolicy(name, trust("swf.amazonaws.com", name));
        assertEquals("ResourceNotFoundException", outcome("allowed").lambdaFunctionFailedEventAttributes().reason());

        allow(name + "-other");
        HistoryEvent refused = outcome("another-function");
        assertEquals("AccessDeniedException", refused.lambdaFunctionFailedEventAttributes().reason());
        String details = refused.lambdaFunctionFailedEventAttributes().details();
        assertTrue(details.contains("lambda:InvokeFunction") && details.contains(":function:" + name), details);
    }

    private void assertNotStarted(HistoryEvent event) {
        assertEquals("ASSUME_ROLE_FAILED", event.startLambdaFunctionFailedEventAttributes().causeAsString());
        String message = event.startLambdaFunctionFailedEventAttributes().message();
        assertTrue(message.contains("does not trust swf.amazonaws.com"), message);
    }

    /** How the function that a new execution's first decision schedules ends. */
    private HistoryEvent outcome(String workflowId) {
        String run = swf.startWorkflowExecution(request -> request.domain(name).workflowId(workflowId)
                .workflowType(type -> type.name("orders").version("1"))).runId();
        String token = swf.pollForDecisionTask(request -> request.domain(name).taskList(list -> list.name(name)))
                .taskToken();
        swf.respondDecisionTaskCompleted(request -> request.taskToken(token).decisions(decision -> decision
                .decisionType("ScheduleLambdaFunction")
                .scheduleLambdaFunctionDecisionAttributes(function -> function.id("one").name(name))));
        HistoryEvent outcome = swf.getWorkflowExecutionHistory(request -> request.domain(name)
                        .execution(execution -> execution.workflowId(workflowId).runId(run))).events().stream()
                .filter(event -> event.eventTypeAsString().matches("(Start)?LambdaFunctionFailed")).findFirst()
                .orElseThrow();
        swf.terminateWorkflowExecution(request -> request.domain(name).workflowId(workflowId).runId(run));
        return outcome;
    }

    private void allow(String function) {
        iam.putRolePolicy(name, "Invoke", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction",
                 "Resource":"arn:aws:lambda:us-east-1:%s:function:%s"}]}""".formatted(ACCOUNT, function));
    }

    private static String trust(String service, String domain) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole","Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:swf:*:%s:/domain/%s"},
                 "StringEquals":{"aws:SourceAccount":"%s"}}}]}""".formatted(service, ACCOUNT, domain, ACCOUNT);
    }
}
