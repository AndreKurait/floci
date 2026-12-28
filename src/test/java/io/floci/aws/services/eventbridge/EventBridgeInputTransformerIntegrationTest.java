package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeInputTransformerIntegrationTest {

    @Inject
    Clock clock;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void putTargetsInputTransformer_deliversTransformedBodyToSqs() {
        // Queue to receive the transformed event.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "eb-it-native-queue")
        .when().post("/").then().statusCode(200);

        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "AWSEvents.PutRule")
            .body("{\"Name\":\"eb-it-native-rule\",\"EventPattern\":\"{\\\"source\\\":[\\\"eb.native.test\\\"]}\"}")
        .when().post("/").then().statusCode(200);

        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "AWSEvents.PutTargets")
            .body("""
                {"Rule":"eb-it-native-rule","Targets":[{
                  "Id":"T0",
                  "Arn":"arn:aws:sqs:us-east-1:000000000000:eb-it-native-queue",
                  "InputTransformer":{
                    "InputPathsMap":{"e":"$.detail.eventName"},
                    "InputTemplate":"{\\"e\\":<e>}"
                  }
                }]}
                """)
        .when().post("/").then().statusCode(200).body("FailedEntryCount", equalTo(0));

        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "AWSEvents.PutEvents")
            .body("""
                {"Entries":[{"Source":"eb.native.test","DetailType":"t",
                 "Detail":"{\\"eventName\\":\\"site.created\\"}"}]}
                """)
        .when().post("/").then().statusCode(200).body("FailedEntryCount", equalTo(0));

        String getUrlXml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", "eb-it-native-queue")
        .when().post("/").then().statusCode(200).extract().body().asString();
        String queueUrl = getUrlXml.substring(
                getUrlXml.indexOf("<QueueUrl>") + "<QueueUrl>".length(),
                getUrlXml.indexOf("</QueueUrl>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
            .formParam("WaitTimeSeconds", "0")
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("{&quot;e&quot;:&quot;site.created&quot;}"));
    }

    /** A member that the event does not have and one that is null, as a value and inside a string. */
    @Test
    void aPathWithoutAValueKeepsTheInputJson() {
        String queueUrl = createQueue("eb-it-missing");
        routeEventsTo("eb-it-missing", """
                "InputTransformer":{"InputPathsMap":{"gone":"$.detail.gone","none":"$.detail.none"},
                 "InputTemplate":"{\\"gone\\":<gone>,\\"none\\":<none>,\\"text\\":\\"<gone>|<none>\\"}"}
                """);

        call("AWSEvents.PutEvents", """
                {"Entries":[{"Source":"eb-it-missing","DetailType":"t","Detail":"{\\"none\\":null}"}]}
                """);

        assertEquals("{\"gone\":\"\",\"none\":null,\"text\":\"|null\"}",
                receive(queueUrl).getString("Messages[0].Body"));
    }

    @Test
    void aWildcardInAPathDeliversWhatEachElementHas() {
        String queueUrl = createQueue("eb-it-wildcard");
        routeEventsTo("eb-it-wildcard", """
                "InputTransformer":{"InputPathsMap":{"ids":"$.detail.items[*].id"},
                 "InputTemplate":"{\\"ids\\":<ids>}"}
                """);

        call("AWSEvents.PutEvents", """
                {"Entries":[{"Source":"eb-it-wildcard","DetailType":"t",
                 "Detail":"{\\"items\\":[{\\"id\\":\\"a\\"},{\\"id\\":\\"b\\"}]}"}]}
                """);

        assertEquals("{\"ids\":[\"a\",\"b\"]}", receive(queueUrl).getString("Messages[0].Body"));
    }

    @Test
    void theReservedVariablesNameTheRuleAndTheEvent() {
        String queueUrl = createQueue("eb-it-reserved");
        String ruleArn = routeEventsTo("eb-it-reserved", """
                "InputTransformer":{"InputTemplate":"{\\"rule\\":<aws.events.rule-name>,\\"arn\\":\
                <aws.events.rule-arn>,\\"received\\":<aws.events.event.ingestion-time>,\\"event\\":<aws.events.event>,\
                \\"whole\\":<aws.events.event.json>}"}
                """);

        Instant sent = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        call("AWSEvents.PutEvents", """
                {"Entries":[{"Source":"eb-it-reserved","DetailType":"t","Time":1577836800,
                 "Detail":"{\\"n\\":1}"}]}
                """);

        JsonPath input = new JsonPath(receive(queueUrl).getString("Messages[0].Body"));
        assertEquals("eb-it-reserved", input.getString("rule"));
        assertEquals(ruleArn, input.getString("arn"));
        Instant received = Instant.parse(input.getString("received"));
        assertEquals(received.truncatedTo(ChronoUnit.SECONDS), received);
        assertFalse(received.isBefore(sent) || received.isAfter(clock.instant()), "received at " + received);
        assertEquals("2020-01-01T00:00:00Z", input.getString("whole.time"));
        assertEquals(Map.of("n", 1), input.getMap("whole.detail"));
        Map<String, Object> envelope = new HashMap<>(input.getMap("whole"));
        envelope.remove("detail");
        assertEquals(envelope, input.getMap("event"));
    }

    /** An object put inside a string of a JSON template, and a quote in the string of a text template. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            json | {\\"text\\":\\"<order>\\"} | {"text":"{"id":"o-17"}"}
            text | \\"said <quote>\\"         | "said "hi""
            """)
    void inputThatIsNotJsonGoesToTheDeadLetterQueue(String kind, String template, String input) {
        String name = "eb-it-invalid-" + kind;
        String queueUrl = createQueue(name);
        String deadLetterUrl = createQueue(name + "-dlq");
        String ruleArn = routeEventsTo(name, """
                "DeadLetterConfig":{"Arn":"arn:aws:sqs:us-east-1:000000000000:%s-dlq"},
                "InputTransformer":{"InputPathsMap":{"order":"$.detail.order","quote":"$.detail.quote"},
                 "InputTemplate":"%s"}
                """.formatted(name, template));

        call("AWSEvents.PutEvents", """
                {"Entries":[{"Source":"%s","DetailType":"t",
                 "Detail":"{\\"order\\":{\\"id\\":\\"o-17\\"},\\"quote\\":\\"\\\\\\"hi\\\\\\"\\"}"}]}
                """.formatted(name));

        JsonPath letter = receive(deadLetterUrl);
        assertEquals(input, letter.getString("Messages[0].Body"));
        assertEquals("INVALID_JSON", attribute(letter, "ERROR_CODE"));
        assertEquals("Invalid input for target.", attribute(letter, "ERROR_MESSAGE"));
        assertEquals(ruleArn, attribute(letter, "RULE_ARN"));
        assertNull(attribute(letter, "RETRY_ATTEMPTS"));
        assertNull(receive(queueUrl).getList("Messages"));
    }

    @Test
    void aTemplateOfSeveralLinesIsDeliveredWithItsQuotes() {
        String queueUrl = createQueue("eb-it-lines");
        routeEventsTo("eb-it-lines", """
                "InputTransformer":{"InputPathsMap":{"order":"$.detail.order"},
                 "InputTemplate":"\\"Order <order>\\"\\n\\"by <aws.events.rule-name>\\""}
                """);

        call("AWSEvents.PutEvents", """
                {"Entries":[{"Source":"eb-it-lines","DetailType":"t","Detail":"{\\"order\\":\\"o-17\\"}"}]}
                """);

        assertEquals("\"Order o-17\"\n\"by eb-it-lines\"", receive(queueUrl).getString("Messages[0].Body"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            $.id | order <id> | Invalid InputTemplate for target T0 : [Source: (String)"order null"; line: 1, column: 1].
            $.id | {<id>: \\"v\\"} | Invalid InputTemplate for target T0 : [Source: (String)"{null: "v"}"; line: 1, column: 2].
            $.id | [<id>] order | Invalid InputTemplate for target T0 : [Source: (String)"[null] order"; line: 1, column: 8].
            $.id | {\\"who\\": <missing>} | InputTemplate for target T0 contains invalid placeholder missing.
            $.a[-1] | {\\"id\\": <id>} | InputPath for target T0 is invalid.
            $['k.k'] | {\\"id\\": <id>} | InputPath for target T0 is invalid.
            detail.id | {\\"id\\": <id>} | InputPath for target T0 is invalid.
            """)
    void aTransformerThatCannotRenderIsRefusedAndNoTargetStored(String path, String template, String message) {
        call("AWSEvents.PutRule", """
                {"Name":"eb-it-refused","EventPattern":"{\\"source\\":[\\"eb-it-refused\\"]}"}
                """);

        request("AWSEvents.PutTargets", """
                {"Rule":"eb-it-refused","Targets":[
                 {"Id":"good","Arn":"arn:aws:sqs:us-east-1:000000000000:eb-it-refused"},
                 {"Id":"T0","Arn":"arn:aws:sqs:us-east-1:000000000000:eb-it-refused","InputTransformer":{
                  "InputPathsMap":{"id":"%s"},"InputTemplate":"%s"}}]}
                """.formatted(path, template))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(message));

        assertEquals(List.of(), call("AWSEvents.ListTargetsByRule", "{\"Rule\":\"eb-it-refused\"}").getList("Targets"));
    }

    @Test
    void aTransformerOverTheLimitsOfTheApiIsRefused() {
        String template = "\"" + "x".repeat(8191) + "\"";
        assertRefused(Map.of("InputPathsMap", Map.of("order.id", "$.detail.order.id"), "InputTemplate", template),
                "2 validation errors detected: Value '{order.id=$.detail.order.id}' at "
                        + "'targets.1.member.inputTransformer.inputPathsMap' failed to satisfy constraint: "
                        + "Map keys must satisfy constraint: [Member must have length less than or equal to 256, "
                        + "Member must have length greater than or equal to 1, "
                        + "Member must satisfy regular expression pattern: [A-Za-z0-9\\_\\-]+]; Value '" + template
                        + "' at 'targets.1.member.inputTransformer.inputTemplate' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 8192");
        String path = "$." + "p".repeat(255);
        assertRefused(Map.of("InputPathsMap", Map.of("v", path), "InputTemplate", "<v>"),
                "1 validation error detected: Value '{v=" + path + "}' at "
                        + "'targets.1.member.inputTransformer.inputPathsMap' failed to satisfy constraint: Map value "
                        + "must satisfy constraint: [Member must have length less than or equal to 256, "
                        + "Member must have length greater than or equal to 0]");
        Map<String, String> paths = IntStream.rangeClosed(0, 100).boxed()
                .collect(Collectors.toMap(i -> "v" + i, i -> "$.detail"));
        String message = refusal(Map.of("InputPathsMap", paths, "InputTemplate", "<v1>"));
        assertTrue(message.startsWith("1 validation error detected: Value '{v"), message);
        assertTrue(message.endsWith("}' at 'targets.1.member.inputTransformer.inputPathsMap' failed to satisfy "
                + "constraint: Member must have length less than or equal to 100"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"Input\":\"{}\",\"InputPath\":\"$.detail\"",
            "\"Input\":\"{}\",\"InputTransformer\":{\"InputTemplate\":\"{}\"}",
            "\"InputPath\":\"$.detail\",\"InputTransformer\":{\"InputTemplate\":\"{}\"}"})
    void aTargetWithMoreThanOneInputIsRefused(String inputs) {
        request("AWSEvents.PutTargets", """
                {"Rule":"eb-it-limits","Targets":[
                 {"Id":"T0","Arn":"arn:aws:sqs:us-east-1:000000000000:eb-it-limits",%s}]}
                """.formatted(inputs))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(
                    "Only one of Input, InputPath, or InputTransformer must be provided for target T0."));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            arn                          | 1600 | "Arn":"%s"
            input                        | 8192 | "Arn":"arn:aws:sqs:us-east-1:000000000000:q","Input":"%s"
            inputPath                    | 256  | "Arn":"arn:aws:sqs:us-east-1:000000000000:q","InputPath":"%s"
            sqsParameters.messageGroupId | 100  | "Arn":"arn:aws:sqs:us-east-1:000000000000:q.fifo",\
            "SqsParameters":{"MessageGroupId":"%s"}
            """)
    void aMemberLongerThanTheApiTakesIsRefused(String member, int limit, String members) {
        String value = "x".repeat(limit + 1);
        request("AWSEvents.PutTargets",
                "{\"Rule\":\"eb-it-limits\",\"Targets\":[{\"Id\":\"T0\"," + members.formatted(value) + "}]}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '" + value + "' at 'targets.1.member." + member
                    + "' failed to satisfy constraint: Member must have length less than or equal to " + limit));
    }

    @Test
    void aTargetAtTheLimitsOfTheApiIsStored() {
        call("AWSEvents.PutRule", """
                {"Name":"eb-it-at-limit","EventPattern":"{\\"source\\":[\\"eb-it-at-limit\\"]}"}
                """);
        String input = "\"" + "x".repeat(8190) + "\"";
        String path = "$.detail." + "p".repeat(247);
        String group = "g".repeat(100);

        call("AWSEvents.PutTargets", new ObjectMapper().writeValueAsString(Map.of("Rule", "eb-it-at-limit", "Targets",
                List.of(Map.of("Id", "input", "Arn", "arn:aws:sqs:us-east-1:000000000000:q.fifo", "Input", input,
                                "SqsParameters", Map.of("MessageGroupId", group)),
                        Map.of("Id", "path", "Arn", "arn:aws:sqs:us-east-1:000000000000:q", "InputPath", path)))));

        JsonPath stored = call("AWSEvents.ListTargetsByRule", "{\"Rule\":\"eb-it-at-limit\"}");
        assertEquals(input, stored.getString("Targets.find { it.Id == 'input' }.Input"));
        assertEquals(group, stored.getString("Targets.find { it.Id == 'input' }.SqsParameters.MessageGroupId"));
        assertEquals(path, stored.getString("Targets.find { it.Id == 'path' }.InputPath"));
    }

    @Test
    void anInputThatIsNotJsonIsRefused() {
        request("AWSEvents.PutTargets", """
                {"Rule":"eb-it-limits","Targets":[
                 {"Id":"T0","Arn":"arn:aws:sqs:us-east-1:000000000000:eb-it-limits","Input":"order placed"}]}
                """)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("JSON syntax error in input for target T0: "
                    + "[Source: (String)\"order placed\"; line: 1, column: 1]"));
    }

    private static void assertRefused(Map<String, Object> transformer, String message) {
        assertEquals(message, refusal(transformer));
    }

    private static String refusal(Map<String, Object> transformer) {
        return request("AWSEvents.PutTargets", new ObjectMapper().writeValueAsString(Map.of("Rule", "eb-it-limits",
                "Targets", List.of(Map.of("Id", "T0", "Arn", "arn:aws:sqs:us-east-1:000000000000:eb-it-limits",
                        "InputTransformer", transformer)))))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .extract().path("message");
    }

    @Test
    void anInputPathToAStringDeliversItAsJson() {
        String queueUrl = createQueue("eb-it-input-path");
        routeEventsTo("eb-it-input-path", "\"InputPath\":\"$.detail.who\"");

        call("AWSEvents.PutEvents", """
                {"Entries":[{"Source":"eb-it-input-path","DetailType":"t","Detail":"{\\"who\\":\\"alice\\"}"}]}
                """);

        assertEquals("\"alice\"", receive(queueUrl).getString("Messages[0].Body"));
    }

    private static String attribute(JsonPath messages, String name) {
        return messages.getString("Messages[0].MessageAttributes." + name + ".StringValue");
    }

    private static String createQueue(String name) {
        return call("AmazonSQS.CreateQueue", "{\"QueueName\":\"%s\"}".formatted(name)).getString("QueueUrl");
    }

    /** A rule that sends the events of the source {@code name} to the queue {@code name}; gives the rule's ARN. */
    private static String routeEventsTo(String name, String targetMembers) {
        String ruleArn = call("AWSEvents.PutRule", """
                {"Name":"%1$s","EventPattern":"{\\"source\\":[\\"%1$s\\"]}"}
                """.formatted(name)).getString("RuleArn");
        assertEquals(0, call("AWSEvents.PutTargets", """
                {"Rule":"%1$s","Targets":[{"Id":"T0","Arn":"arn:aws:sqs:us-east-1:000000000000:%1$s",%2$s}]}
                """.formatted(name, targetMembers)).getInt("FailedEntryCount"));
        return ruleArn;
    }

    private static JsonPath receive(String queueUrl) {
        return call("AmazonSQS.ReceiveMessage",
                "{\"QueueUrl\":\"%s\",\"MessageAttributeNames\":[\"All\"]}".formatted(queueUrl));
    }

    private static JsonPath call(String operation, String body) {
        return request(operation, body).statusCode(200).extract().jsonPath();
    }

    private static ValidatableResponse request(String operation, String body) {
        return given()
            .contentType(operation.startsWith("AmazonSQS")
                    ? "application/x-amz-json-1.0" : "application/x-amz-json-1.1")
            .header("X-Amz-Target", operation)
            .body(body)
        .when().post("/")
        .then();
    }
}
