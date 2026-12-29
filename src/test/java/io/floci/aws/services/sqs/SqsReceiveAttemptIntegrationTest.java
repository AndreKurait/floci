package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.core.common.AwsJsonController.CONTENT_TYPE_AWS_JSON_1_0;
import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** The ReceiveRequestAttemptId of ReceiveMessage over both protocols. */
@QuarkusTest
class SqsReceiveAttemptIntegrationTest {

    private static final String REASON =
            "ReceiveRequestAttemptId can only include alphanumeric and punctuation characters. 1 to 128 in length.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aFifoQueueAnswersARetryWithTheSameMessage() {
        String queueUrl = createQueue("attempts.fifo", "{\"FifoQueue\":\"true\",\"ContentBasedDeduplication\":\"true\"}");
        json("SendMessage", "{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"m0\",\"MessageGroupId\":\"g\"}")
            .statusCode(200);
        String handle = receive(queueUrl, "try-1").statusCode(200)
            .body("Messages[0].Body", equalTo("m0"))
            .extract().path("Messages[0].ReceiptHandle");

        receive(queueUrl, "try-1").statusCode(200)
            .body("Messages[0].ReceiptHandle", equalTo(handle))
            .body("Messages[0].Attributes.ApproximateReceiveCount", equalTo("1"));
        query(queueUrl, "try-1").statusCode(200)
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.ReceiptHandle", equalTo(handle));
        query(queueUrl, "try-2").statusCode(200)
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.size()", equalTo(0));

        json("DeleteMessage", "{\"QueueUrl\":\"" + queueUrl + "\",\"ReceiptHandle\":\"" + handle + "\"}")
            .statusCode(200);
        receive(queueUrl, "try-1").statusCode(400)
            .body("__type", equalTo("com.amazon.coral.service#InvalidParameterValueException"))
            .body("message", equalTo("Value try-1 for parameter ReceiveRequestAttemptId is invalid. Reason: The "
                    + "receiveRequestAttemptId is not valid anymore since the receive call is not retryable."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad id!", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
            + "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
    void aMalformedIdIsRefusedByAFifoQueueAlone(String attemptId) {
        String fifo = createQueue("attempt-ids.fifo", "{\"FifoQueue\":\"true\"}");
        receive(fifo, attemptId).statusCode(400)
            .body("message", equalTo("Value " + attemptId + " for parameter ReceiveRequestAttemptId is invalid. "
                    + "Reason: " + REASON));
        query(fifo, attemptId).statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"));

        String standard = createQueue("attempt-ids", "{}");
        json("SendMessage", "{\"QueueUrl\":\"" + standard + "\",\"MessageBody\":\"std\"}").statusCode(200);
        receive(standard, attemptId).statusCode(200).body("Messages[0].Body", equalTo("std"));
        json("PurgeQueue", "{\"QueueUrl\":\"" + standard + "\"}").statusCode(200);
    }

    private static String createQueue(String name, String attributes) {
        return json("CreateQueue", "{\"QueueName\":\"" + name + "\",\"Attributes\":" + attributes + "}")
            .statusCode(200).extract().path("QueueUrl");
    }

    private static ValidatableResponse receive(String queueUrl, String attemptId) {
        return json("ReceiveMessage", "{\"QueueUrl\":\"" + queueUrl + "\",\"ReceiveRequestAttemptId\":\"" + attemptId
                + "\",\"MessageSystemAttributeNames\":[\"ApproximateReceiveCount\"]}");
    }

    private static ValidatableResponse query(String queueUrl, String attemptId) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("ReceiveRequestAttemptId", attemptId)
        .when()
            .post("/")
        .then();
    }

    private static ValidatableResponse json(String action, String body) {
        return awsAction("AmazonSQS", action, body, CONTENT_TYPE_AWS_JSON_1_0).then();
    }
}
