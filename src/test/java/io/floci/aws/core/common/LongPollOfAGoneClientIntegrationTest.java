package io.floci.aws.core.common;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A worker is stopped while it polls, and another one polls on. The next task or message is the second one's: the poll
 * that the first one left behind came first and would take it, for a client that is gone.
 */
@QuarkusTest
@Timeout(90)
class LongPollOfAGoneClientIntegrationTest {

    private static final String JSON_1_0 = "application/x-amz-json-1.0";

    @TestHTTPResource
    URI endpoint;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aDecisionTaskGoesToTheDeciderThatIsStillThere() throws Exception {
        String domain = "gone-" + UUID.randomUUID();
        call("SimpleWorkflowService.RegisterDomain", """
                {"name": "%s", "workflowExecutionRetentionPeriodInDays": "1"}""", domain);
        call("SimpleWorkflowService.RegisterWorkflowType", """
                {"domain": "%s", "name": "work", "version": "1", "defaultTaskList": {"name": "tasks"},
                 "defaultTaskStartToCloseTimeout": "600", "defaultExecutionStartToCloseTimeout": "600",
                 "defaultChildPolicy": "TERMINATE"}""", domain);

        CompletableFuture<JsonPath> living = pollBesideAGoneClient("SimpleWorkflowService.PollForDecisionTask", """
                {"domain": "%s", "taskList": {"name": "tasks"}}""".formatted(domain));
        call("SimpleWorkflowService.StartWorkflowExecution", """
                {"domain": "%s", "workflowId": "first", "workflowType": {"name": "work", "version": "1"}}""", domain);

        assertEquals("first", living.get(20, TimeUnit.SECONDS).getString("workflowExecution.workflowId"));
    }

    @Test
    void aMessageGoesToTheConsumerThatIsStillThere() throws Exception {
        String queue = call("AmazonSQS.CreateQueue", """
                {"QueueName": "gone-%s"}""", UUID.randomUUID()).getString("QueueUrl");

        CompletableFuture<JsonPath> living = pollBesideAGoneClient("AmazonSQS.ReceiveMessage", """
                {"QueueUrl": "%s", "WaitTimeSeconds": 20, "VisibilityTimeout": 600}""".formatted(queue));
        call("AmazonSQS.SendMessage", """
                {"QueueUrl": "%s", "MessageBody": "hello"}""", queue);

        assertEquals("hello", living.get(30, TimeUnit.SECONDS).getString("Messages[0].Body"));
    }

    @Test
    void anActivityTaskGoesToTheWorkerThatIsStillThere() throws Exception {
        String name = "gone-" + UUID.randomUUID();
        String activity = call("AWSStepFunctions.CreateActivity", """
                {"name": "%s"}""", name).getString("activityArn");
        String definition = """
                {"StartAt": "Work", "States": {"Work": {"Type": "Task", "Resource": "%s", "End": true}}}"""
                .formatted(activity).replace("\"", "\\\"");
        String machine = call("AWSStepFunctions.CreateStateMachine", """
                {"name": "%s", "roleArn": "arn:aws:iam::000000000000:role/states", "definition": "%s"}""",
                name, definition).getString("stateMachineArn");

        CompletableFuture<JsonPath> living = pollBesideAGoneClient("AWSStepFunctions.GetActivityTask", """
                {"activityArn": "%s"}""".formatted(activity));
        call("AWSStepFunctions.StartExecution", """
                {"stateMachineArn": "%s"}""", machine);

        String token = living.get(20, TimeUnit.SECONDS).getString("taskToken");
        assertFalse(token == null || token.isEmpty(), "the poll of the living worker ended without the task");
        call("AWSStepFunctions.SendTaskSuccess", """
                {"taskToken": "%s", "output": "{}"}""", token);
    }

    /** Leaves the poll of a client behind that closes its connection, and starts the same poll for one that stays. */
    private CompletableFuture<JsonPath> pollBesideAGoneClient(String target, String body) throws Exception {
        try (Socket gone = new Socket(endpoint.getHost(), endpoint.getPort())) {
            send(gone, target, body);
            Thread.sleep(700);
            assertEquals(0, gone.getInputStream().available(), "the first poll has to wait");
        }
        CompletableFuture<JsonPath> living = CompletableFuture.supplyAsync(() -> post(target, body).jsonPath());
        Thread.sleep(700);
        assertFalse(living.isDone(), "the second poll has to wait, too");
        return living;
    }

    private static void send(Socket socket, String target, String body) throws IOException {
        byte[] content = body.getBytes(StandardCharsets.UTF_8);
        String head = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + JSON_1_0 + "\r\nX-Amz-Target: " + target
                + "\r\nContent-Length: " + content.length + "\r\n\r\n";
        socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().write(content);
        socket.getOutputStream().flush();
    }

    private static JsonPath call(String target, String body, Object... values) {
        Response response = post(target, body.formatted(values));
        assertEquals(200, response.statusCode(), response.asString());
        return response.jsonPath();
    }

    private static Response post(String target, String body) {
        return given().contentType(JSON_1_0).header("X-Amz-Target", target).body(body).post("/");
    }
}
