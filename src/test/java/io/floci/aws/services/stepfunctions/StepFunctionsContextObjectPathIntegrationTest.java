package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.StepFunctionsExecutions.quote;
import static io.floci.aws.testing.StepFunctionsExecutions.waitForTerminalState;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * ASL takes a {@code string_sampler} wherever it takes a Reference Path, and a Context Object path
 * ({@code $$}) is one of its spellings, so the fields below read the Context Object as readily as
 * the state input. Each case narrows the state input with {@code InputPath} or starts from an input
 * that does not carry the value, so a resolver that only ever sees the state input cannot pass.
 */
@QuarkusTest
class StepFunctionsContextObjectPathIntegrationTest {

    private static final String SFN_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void inputPathSelectsFromTheContextObject() throws Exception {
        String definition = """
                {"StartAt":"P","States":{"P":{"Type":"Pass",
                  "InputPath":"$$.Execution.Input.payload","End":true}}}
                """;

        JsonNode output = mapper.readTree(run(definition, "{\"payload\":{\"kept\":true}}"));

        assertTrue(output.path("kept").asBoolean(), "InputPath must select the context subtree");
    }

    @Test
    void outputPathSelectsFromTheContextObject() throws Exception {
        String definition = """
                {"StartAt":"P","States":{"P":{"Type":"Pass",
                  "OutputPath":"$$.Execution.Input.wanted","End":true}}}
                """;

        JsonNode output = mapper.readTree(run(definition, "{\"wanted\":{\"value\":7},\"noise\":1}"));

        assertEquals(7, output.path("value").asInt());
    }

    /**
     * ItemBatcher's MaxItemsPerBatchPath is a Reference Path. InputPath narrows the state input to
     * the items, so the batch size exists only on the Context Object.
     */
    @Test
    void itemBatcherMaxItemsPerBatchPathReadsTheContextObject() throws Exception {
        String definition = """
                {"StartAt":"M","States":{"M":{"Type":"Map",
                  "InputPath":"$.payload","ItemsPath":"$.items",
                  "ItemBatcher":{"MaxItemsPerBatchPath":"$$.Execution.Input.batch"},
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                    "StartAt":"P","States":{"P":{"Type":"Pass","End":true}}},
                  "End":true}}}
                """;

        JsonNode batches = mapper.readTree(run(definition,
                "{\"batch\":2,\"payload\":{\"items\":[{\"n\":1},{\"n\":2},{\"n\":3},{\"n\":4},{\"n\":5}]}}"));

        assertEquals(3, batches.size(), "batches: " + batches);
        assertEquals(2, batches.get(0).path("Items").size());
        assertEquals(2, batches.get(1).path("Items").size());
        assertEquals(1, batches.get(2).path("Items").size());
    }

    /**
     * ToleratedFailureCountPath is a Reference Path. One item fails, and the Map succeeds only if
     * the tolerance of one is read from the Context Object; the narrowed input does not carry it.
     */
    @Test
    void toleratedFailureCountPathReadsTheContextObject() throws Exception {
        String definition = """
                {"StartAt":"M","States":{"M":{"Type":"Map",
                  "InputPath":"$.payload","ItemsPath":"$.items",
                  "ToleratedFailureCountPath":"$$.Execution.Input.tolerate",
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                    "StartAt":"Check","States":{
                      "Check":{"Type":"Choice",
                        "Choices":[{"Variable":"$.n","NumericLessThan":0,"Next":"Boom"}],
                        "Default":"Keep"},
                      "Boom":{"Type":"Fail","Error":"ItemFailed"},
                      "Keep":{"Type":"Pass","End":true}}},
                  "End":true}}}
                """;

        JsonNode results = mapper.readTree(run(definition,
                "{\"tolerate\":1,\"payload\":{\"items\":[{\"n\":1},{\"n\":-1},{\"n\":3}]}}"));

        assertEquals(2, results.size(), "results: " + results);
    }

    /**
     * Only a literal ToleratedFailurePercentage may be a decimal: the guide says its Path "must resolve to a
     * positive integer between 0 and 100 at runtime", so 50.5 read from the Context Object is refused.
     */
    @Test
    void toleratedFailurePercentagePathRefusesADecimal() throws Exception {
        String definition = """
                {"StartAt":"M","States":{"M":{"Type":"Map",
                  "InputPath":"$.payload","ItemsPath":"$.items",
                  "ToleratedFailurePercentagePath":"$$.Execution.Input.percentage",
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                    "StartAt":"Check","States":{
                      "Check":{"Type":"Choice",
                        "Choices":[{"Variable":"$.n","NumericLessThan":0,"Next":"Boom"}],
                        "Default":"Keep"},
                      "Boom":{"Type":"Fail","Error":"ItemFailed"},
                      "Keep":{"Type":"Pass","End":true}}},
                  "End":true}}}
                """;

        Response failure = execute(definition,
                "{\"percentage\":50.5,\"payload\":{\"items\":[{\"n\":1},{\"n\":-1}]}}");

        assertEquals("FAILED", failure.jsonPath().getString("status"));
        assertEquals("States.Runtime", failure.jsonPath().getString("error"));
    }

    /**
     * Each item of a Distributed Map runs as an execution of its own, and that is the one its states read of the
     * Context Object: its ARN and name are those a ResultWriter gives it. ItemSelector is still the parent's.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "JSONPath|\"Parameters\":{\"execution.$\":\"$$.Execution\",\"parent.$\":\"$.parent\"}"
                    + "|{\"parent.$\":\"$$.Execution.Id\",\"n.$\":\"$$.Map.Item.Value\"}",
            "JSONata|\"Output\":{\"execution\":\"{% $states.context.Execution %}\","
                    + "\"parent\":\"{% $states.input.parent %}\"}"
                    + "|{\"parent\":\"{% $states.context.Execution.Id %}\",\"n\":\"{% $states.context.Map.Item.Value %}\"}"})
    void aDistributedMapChildReadsItsOwnExecution(String language, String output, String selector) throws Exception {
        String definition = """
                {"QueryLanguage":"%s","StartAt":"M","States":{"M":{"Type":"Map","Label":"M","End":true,"ItemSelector":%s,
                  "ResultWriter":{"WriterConfig":{"Transformation":"NONE","OutputType":"JSON"}},
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                    "StartAt":"P","States":{"P":{"Type":"Pass",%s,"End":true}}}}}}
                """.formatted(language, selector, output);

        Response parent = execute(definition, "[1,2]");
        assertEquals("SUCCEEDED", parent.jsonPath().getString("status"), parent.asString());

        JsonNode records = mapper.readTree(parent.jsonPath().getString("output"));
        assertEquals(2, records.size());
        // JsonPath reads a decimal number as a float, which is up to a minute off for a time of today.
        Instant parentStart = Instant.ofEpochMilli(
                mapper.readTree(parent.asString()).path("startDate").decimalValue().movePointRight(3).longValue());
        Set<String> children = new HashSet<>();
        for (int i = 0; i < 2; i++) {
            JsonNode record = records.get(i);
            JsonNode read = mapper.readTree(record.path("Output").asString());
            JsonNode execution = read.path("execution");
            assertEquals(record.path("ExecutionArn"), execution.path("Id"));
            assertEquals(record.path("Name"), execution.path("Name"));
            assertEquals(mapper.readTree(record.path("Input").asString()), execution.path("Input"));
            assertEquals(i + 1, execution.path("Input").path("n").asInt());
            assertEquals(ROLE_ARN, execution.path("RoleArn").asString());
            assertFalse(Instant.parse(execution.path("StartTime").asString()).isBefore(parentStart), execution::toString);
            assertEquals(parent.jsonPath().getString("executionArn"), read.path("parent").asString());
            children.add(execution.path("Id").asString());
        }
        assertEquals(2, children.size());
    }

    /** Floci holds the parent alone, so a child's task is answered, and stopped, as the parent's. */
    @Test
    void aTaskOfADistributedMapChildIsAnsweredAndStoppedWithItsParent() throws Exception {
        String activity = call("CreateActivity", "{\"name\":\"context-" + System.nanoTime() + "\"}")
                .jsonPath().getString("activityArn");
        String definition = """
                {"StartAt":"M","States":{"M":{"Type":"Map","End":true,
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                    "StartAt":"T","States":{"T":{"Type":"Task","Resource":"%s","TimeoutSeconds":20,
                      "Parameters":{"execution.$":"$$.Execution.Id"},"End":true}}}}}}
                """.formatted(activity);

        String answered = start(definition, "[1]");
        JsonNode task = activityTask(activity);
        String child = mapper.readTree(task.path("input").asString()).path("execution").asString();
        assertTrue(child.startsWith(answered.substring(0, answered.lastIndexOf(':')) + "/"), child);
        call("SendTaskSuccess", mapper.writeValueAsString(Map.of(
                "taskToken", task.path("taskToken").asString(), "output", "\"done\""))).then().statusCode(200);
        assertEquals("[\"done\"]", waitForTerminalState(answered).jsonPath().getString("output"));

        String stopped = start(definition, "[1]");
        String token = activityTask(activity).path("taskToken").asString();
        call("StopExecution", "{\"executionArn\":\"" + stopped + "\"}").then().statusCode(200);
        Response late = call("SendTaskSuccess", mapper.writeValueAsString(Map.of("taskToken", token, "output", "1")));
        assertEquals(400, late.statusCode());
        assertTrue(late.jsonPath().getString("__type").endsWith("TaskTimedOut"), late.asString());
    }

    private JsonNode activityTask(String activity) {
        return mapper.readTree(call("GetActivityTask", "{\"activityArn\":\"" + activity + "\"}").asString());
    }

    private String run(String definition, String input) throws InterruptedException {
        Response describe = execute(definition, input);
        if (!"SUCCEEDED".equals(describe.jsonPath().getString("status"))) {
            fail("Execution failed: " + describe.body().asString());
        }
        return describe.jsonPath().getString("output");
    }

    /** Runs the definition and returns the DescribeExecution response once the execution has ended. */
    private Response execute(String definition, String input) {
        return waitForTerminalState(start(definition, input));
    }

    private static String start(String definition, String input) {
        String name = "context-path-" + System.nanoTime();
        Response create = call("CreateStateMachine", "{\"name\":\"" + name + "\",\"definition\":" + quote(definition)
                        + ",\"roleArn\":\"" + ROLE_ARN + "\"}");
        create.then().statusCode(200);
        String smArn = create.jsonPath().getString("stateMachineArn");

        Response start = call("StartExecution", "{\"stateMachineArn\":\"" + smArn + "\",\"input\":" + quote(input) + "}");
        start.then().statusCode(200);
        return start.jsonPath().getString("executionArn");
    }

    private static Response call(String operation, String body) {
        return given()
                .header("X-Amz-Target", "AWSStepFunctions." + operation)
                .contentType(SFN_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }
}
