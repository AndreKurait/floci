package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.core.common.AwsJsonController.CONTENT_TYPE_AWS_JSON_1_0;
import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** A queue URL without an account ID is no address of SQS, one with it names a queue that may be missing. */
@QuarkusTest
class SqsAddressRefusalIntegrationTest {

    private static final String ADDRESS = "The address https://sqs.us-east-1.amazonaws.com/ is not valid for this endpoint.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DeleteMessage", "ListDeadLetterSourceQueues", "GetQueueAttributes", "PurgeQueue"})
    void aJsonRequestNamesTheAddress(String action) {
        json(action, "https://sqs.us-east-1.amazonaws.com/queue-owner/orders", 404, "InvalidAddress", ADDRESS);
        json(action, "https://sqs.us-east-1.amazonaws.com/123456789012/orders", 400, "QueueDoesNotExist",
                "The specified queue does not exist.");
    }

    @Test
    void aQueryRequestNamesTheAddress() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", "https://sqs.us-east-1.amazonaws.com/queue-owner/orders")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("InvalidAddress"))
            .body("ErrorResponse.Error.Message", equalTo(ADDRESS));
    }

    @Test
    void getQueueUrlNamesNoWsdlOverJson() {
        awsAction("AmazonSQS", "GetQueueUrl", "{\"QueueName\":\"no-such-queue\"}", CONTENT_TYPE_AWS_JSON_1_0)
            .then()
            .statusCode(400)
            .body("__type", equalTo("com.amazonaws.sqs#QueueDoesNotExist"))
            .body("message", equalTo("The specified queue does not exist."));
    }

    private static void json(String action, String queueUrl, int status, String type, String message) {
        awsAction("AmazonSQS", action, "{\"QueueUrl\":\"" + queueUrl + "\",\"ReceiptHandle\":\"abc\"}",
                CONTENT_TYPE_AWS_JSON_1_0)
            .then()
            .statusCode(status)
            .body("__type", equalTo("com.amazonaws.sqs#" + type))
            .body("message", equalTo(message));
    }
}
