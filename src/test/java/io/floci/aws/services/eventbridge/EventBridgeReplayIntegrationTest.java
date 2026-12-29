package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EventBridgeReplayIntegrationTest {

    private static final String EB_CT = "application/x-amz-json-1.1";
    private static final String SQS_CT = "application/x-amz-json-1.0";

    private static String busArn;
    private static String archiveArn;
    private static String queueUrl;
    private static String queueArn;
    private static long beforePut;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createCustomBus() {
        busArn = given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CreateEventBus")
                .body("{\"Name\":\"replay-test-bus\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("EventBusArn", notNullValue())
                .extract().jsonPath().getString("EventBusArn");
    }

    @Test
    @Order(2)
    void createArchive() {
        archiveArn = given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CreateArchive")
                .body("""
                        {
                          "ArchiveName": "replay-test-archive",
                          "EventSourceArn": "%s",
                          "Description": "Archive for replay integration test",
                          "RetentionDays": 7
                        }
                        """.formatted(busArn))
                .when().post("/")
                .then().statusCode(200)
                .body("ArchiveArn", notNullValue())
                .body("State", equalTo("ENABLED"))
                .extract().jsonPath().getString("ArchiveArn");
    }

    @Test
    @Order(3)
    void describeArchive() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeArchive")
                .body("{\"ArchiveName\":\"replay-test-archive\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("ArchiveName", equalTo("replay-test-archive"))
                .body("EventSourceArn", equalTo(busArn))
                .body("State", equalTo("ENABLED"))
                .body("EventCount", equalTo(0))
                .body("RetentionDays", equalTo(7));
    }

    @Test
    @Order(4)
    void createSinkQueueAndRule() {
        queueUrl = given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.CreateQueue")
                .body("{\"QueueName\":\"replay-sink-queue\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("QueueUrl");

        queueArn = given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.GetQueueAttributes")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"AttributeNames\":[\"All\"]}")
                .when().post("/0000000000/replay-sink-queue")
                .then().statusCode(200)
                .extract().jsonPath().getString("Attributes.QueueArn");

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutRule")
                .body("""
                        {
                          "Name": "replay-test-rule",
                          "EventBusName": "replay-test-bus",
                          "EventPattern": "{\\"source\\":[\\"replay.test\\"]}"
                        }
                        """)
                .when().post("/")
                .then().statusCode(200);

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutTargets")
                .body("""
                        {
                          "Rule": "replay-test-rule",
                          "EventBusName": "replay-test-bus",
                          "Targets": [{"Id": "1", "Arn": "%s"}]
                        }
                        """.formatted(queueArn))
                .when().post("/")
                .then().statusCode(200);
    }

    @Test
    @Order(5)
    void putEventsAndVerifyArchived() {
        beforePut = Instant.now().getEpochSecond() - 1;

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutEvents")
                .body("""
                        {
                          "Entries": [
                            {
                              "EventBusName": "replay-test-bus",
                              "Source": "replay.test",
                              "DetailType": "OrderCreated",
                              "Detail": "{\\"orderId\\":\\"001\\"}"
                            },
                            {
                              "EventBusName": "replay-test-bus",
                              "Source": "replay.test",
                              "DetailType": "OrderShipped",
                              "Detail": "{\\"orderId\\":\\"002\\"}"
                            }
                          ]
                        }
                        """)
                .when().post("/")
                .then().statusCode(200)
                .body("FailedEntryCount", equalTo(0));

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeArchive")
                .body("{\"ArchiveName\":\"replay-test-archive\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("EventCount", equalTo(2));
    }

    @Test
    @Order(6)
    void listArchives() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.ListArchives")
                .body("{\"NamePrefix\":\"replay-test\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("Archives", hasSize(1))
                .body("Archives[0].ArchiveName", equalTo("replay-test-archive"))
                .body("Archives[0].EventCount", equalTo(2));
    }

    @Test
    @Order(7)
    void startReplayAndPollUntilCompleted() {
        // drain any prior messages delivered by putEvents
        given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.ReceiveMessage")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"MaxNumberOfMessages\":10}")
                .when().post("/0000000000/replay-sink-queue");

        long afterPut = Instant.now().getEpochSecond() + 1;

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.StartReplay")
                .body("""
                        {
                          "ReplayName": "test-replay-1",
                          "EventSourceArn": "%s",
                          "EventStartTime": %d,
                          "EventEndTime": %d,
                          "Destination": {"Arn": "%s"}
                        }
                        """.formatted(archiveArn, beforePut, afterPut, busArn))
                .when().post("/")
                .then().statusCode(200)
                .body("ReplayArn", notNullValue())
                .body("State", anyOf(equalTo("STARTING"), equalTo("RUNNING"), equalTo("COMPLETED")));

        // The replay runs on its own thread: wait for it to reach a terminal state (up to 5 s)
        String state = await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .until(() -> given()
                        .contentType(EB_CT)
                        .header("X-Amz-Target", "AWSEvents.DescribeReplay")
                        .body("{\"ReplayName\":\"test-replay-1\"}")
                        .when().post("/")
                        .then().statusCode(200)
                        .extract().jsonPath().getString("State"),
                        current -> "COMPLETED".equals(current) || "FAILED".equals(current));

        Assertions.assertEquals("COMPLETED", state, "Replay did not reach COMPLETED state");
    }

    @Test
    @Order(8)
    void verifyReplayedEventsArrivedInQueue() {
        given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS.ReceiveMessage")
                .body("{\"QueueUrl\":\"" + queueUrl + "\",\"MaxNumberOfMessages\":10}")
                .when().post("/0000000000/replay-sink-queue")
                .then().statusCode(200)
                .body("Messages", hasSize(2))
                .body("Messages.Body", everyItem(containsString("\"replay-name\":\"test-replay-1\"")));
    }

    @Test
    @Order(9)
    void listReplays() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.ListReplays")
                .body("{\"NamePrefix\":\"test-replay\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("Replays", hasSize(1))
                .body("Replays[0].ReplayName", equalTo("test-replay-1"))
                .body("Replays[0].State", equalTo("COMPLETED"));
    }

    @Test
    @Order(10)
    void describeReplayShowsEndTime() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeReplay")
                .body("{\"ReplayName\":\"test-replay-1\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("ReplayName", equalTo("test-replay-1"))
                .body("State", equalTo("COMPLETED"))
                .body("ReplayEndTime", notNullValue())
                .body("EventLastReplayedTime", notNullValue());
    }

    @Test
    @Order(11)
    void completedReplayCannotBeCancelled() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CancelReplay")
                .body("{\"ReplayName\":\"test-replay-1\"}")
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("IllegalStatusException"))
                .body("message", equalTo("Replay test-replay-1 is not in a valid state for this operation."));
    }

    @Test
    @Order(12)
    void updateArchive() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.UpdateArchive")
                .body("""
                        {
                          "ArchiveName": "replay-test-archive",
                          "Description": "Updated description",
                          "RetentionDays": 30
                        }
                        """)
                .when().post("/")
                .then().statusCode(200)
                .body("State", equalTo("ENABLED"));

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeArchive")
                .body("{\"ArchiveName\":\"replay-test-archive\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("Description", equalTo("Updated description"))
                .body("RetentionDays", equalTo(30));
    }

    @Test
    @Order(13)
    void deleteArchive() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DeleteArchive")
                .body("{\"ArchiveName\":\"replay-test-archive\"}")
                .when().post("/")
                .then().statusCode(200);

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeArchive")
                .body("{\"ArchiveName\":\"replay-test-archive\"}")
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(14)
    void missingReplayUsesAwsResourceNotFoundStatus() {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeReplay")
                .body("{\"ReplayName\":\"missing-replay\"}")
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(15)
    void updateArchiveKeepsTheFieldsTheRequestOmits() {
        createPartialUpdateArchive("partial-keep-archive");

        updateArchive("""
                {"ArchiveName": "partial-keep-archive", "Description": "changed"}
                """);

        describePartialUpdateArchive("partial-keep-archive")
                .body("Description", equalTo("changed"))
                .body("EventPattern", equalTo("{\"source\":[\"app.orders\"]}"))
                .body("RetentionDays", equalTo(5));
        deletePartialUpdateArchive("partial-keep-archive");
    }

    @Test
    @Order(16)
    void updateArchiveClearsTheDescriptionAndPatternGivenAsEmptyStrings() {
        createPartialUpdateArchive("partial-clear-archive");

        updateArchive("""
                {"ArchiveName": "partial-clear-archive", "Description": "", "EventPattern": ""}
                """);

        describePartialUpdateArchive("partial-clear-archive")
                .body("$", not(hasKey("Description")))
                .body("$", not(hasKey("EventPattern")))
                .body("RetentionDays", equalTo(5));
        deletePartialUpdateArchive("partial-clear-archive");
    }

    @Test
    @Order(17)
    void updateArchiveSetsAnExplicitZeroRetention() {
        createPartialUpdateArchive("partial-zero-archive");

        updateArchive("""
                {"ArchiveName": "partial-zero-archive", "RetentionDays": 0}
                """);

        describePartialUpdateArchive("partial-zero-archive")
                .body("Description", equalTo("original"))
                .body("EventPattern", equalTo("{\"source\":[\"app.orders\"]}"))
                .body("RetentionDays", equalTo(0));
        deletePartialUpdateArchive("partial-zero-archive");
    }

    @Test
    @Order(18)
    void aReplayGoesToTheRulesItNamesWithTheEventsResourcesAndDoesNotAddToTheArchive() {
        String bus = call("CreateEventBus", "{\"Name\":\"replay-filter-bus\"}").getString("EventBusArn");
        String archive = call("CreateArchive", """
                {"ArchiveName": "replay-filter-archive", "EventSourceArn": "%s"}
                """.formatted(bus)).getString("ArchiveArn");
        String named = queue("replay-filter-named");
        String other = queue("replay-filter-other");
        String namedRule = ruleTo("replay-filter-named");
        ruleTo("replay-filter-other");
        call("PutEvents", """
                {"Entries": [{"EventBusName": "replay-filter-bus", "Source": "replay.test",
                  "DetailType": "OrderCreated", "Detail": "{}", "Resources": ["arn:aws:s3:::orders", "order-1"]}]}
                """);
        for (String queue : List.of(named, other)) {
            Assertions.assertEquals(1, receive(queue).size());
        }

        String replay = """
                {"ReplayName": "replay-filter", "EventSourceArn": "%s", "EventStartTime": %d, "EventEndTime": %d,
                  "Destination": {"Arn": "%s", "FilterArns": ["%s"]}}
                """.formatted(archive, Instant.now().getEpochSecond() - 60, Instant.now().getEpochSecond() + 60, bus,
                namedRule);
        call("StartReplay", replay);

        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> call("DescribeReplay", "{\"ReplayName\":\"replay-filter\"}").getString("State"),
                        "COMPLETED"::equals);
        Assertions.assertEquals(List.of(namedRule), call("DescribeReplay", "{\"ReplayName\":\"replay-filter\"}")
                .getList("Destination.FilterArns"));
        List<String> replayed = receive(named);
        Assertions.assertEquals(1, replayed.size());
        JsonPath event = JsonPath.from(replayed.getFirst());
        Assertions.assertEquals("replay-filter", event.getString("replay-name"));
        Assertions.assertEquals(List.of("arn:aws:s3:::orders", "order-1"), event.getList("resources"));
        Assertions.assertEquals(List.of(), receive(other));
        Assertions.assertEquals(1, call("DescribeArchive", "{\"ArchiveName\":\"replay-filter-archive\"}")
                .getInt("EventCount"));
    }

    private static JsonPath call(String action, String body) {
        return given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents." + action)
                .body(body)
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath();
    }

    private static String queue(String name) {
        return sqs("CreateQueue", "{\"QueueName\":\"" + name + "\"}").getString("QueueUrl");
    }

    /** Puts a rule of the queue's name that sends what comes from replay.test to the queue. */
    private static String ruleTo(String queue) {
        String arn = call("PutRule", """
                {"Name": "%s", "EventBusName": "replay-filter-bus",
                  "EventPattern": "{\\"source\\":[\\"replay.test\\"]}"}
                """.formatted(queue)).getString("RuleArn");
        call("PutTargets", """
                {"Rule": "%s", "EventBusName": "replay-filter-bus",
                  "Targets": [{"Id": "1", "Arn": "arn:aws:sqs:us-east-1:000000000000:%s"}]}
                """.formatted(queue, queue));
        return arn;
    }

    private static List<String> receive(String queue) {
        List<String> bodies = sqs("ReceiveMessage", "{\"QueueUrl\":\"" + queue + "\",\"MaxNumberOfMessages\":10}")
                .getList("Messages.Body");
        return bodies == null ? List.of() : bodies;
    }

    private static JsonPath sqs(String action, String body) {
        return given()
                .contentType(SQS_CT)
                .header("X-Amz-Target", "AmazonSQS." + action)
                .body(body)
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath();
    }

    private static void createPartialUpdateArchive(String name) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CreateArchive")
                .body("""
                        {
                          "ArchiveName": "%s",
                          "EventSourceArn": "%s",
                          "Description": "original",
                          "EventPattern": "{\\"source\\":[\\"app.orders\\"]}",
                          "RetentionDays": 5
                        }
                        """.formatted(name, busArn))
                .when().post("/")
                .then().statusCode(200);
    }

    private static void updateArchive(String body) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.UpdateArchive")
                .body(body)
                .when().post("/")
                .then().statusCode(200);
    }

    private static ValidatableResponse describePartialUpdateArchive(String name) {
        return given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DescribeArchive")
                .body("{\"ArchiveName\":\"" + name + "\"}")
                .when().post("/")
                .then().statusCode(200);
    }

    private static void deletePartialUpdateArchive(String name) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.DeleteArchive")
                .body("{\"ArchiveName\":\"" + name + "\"}")
                .when().post("/")
                .then().statusCode(200);
    }
}
