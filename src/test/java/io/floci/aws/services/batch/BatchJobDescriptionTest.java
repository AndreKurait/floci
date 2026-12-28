package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What DescribeJobs and ListJobs return of a job's request, its definition and its nodes. */
class BatchJobDescriptionTest {

    private static final String REGION = "us-east-1";

    private BatchService batch;

    @BeforeEach
    void open() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().batch().runnerMode()).thenReturn("immediate");
        batch = new BatchService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), config,
                JacksonConfig.jsonMapper(), mock(BatchDockerRunner.class));
        batch.createComputeEnvironment(json("{\"computeEnvironmentName\":\"ce\",\"type\":\"UNMANAGED\"}"), REGION);
        String policy = batch.createSchedulingPolicy(json("{\"name\":\"shares\"}"), REGION).path("arn").asString();
        for (String queue : List.of("\"fifo\"", "\"fair\",\"schedulingPolicyArn\":\"" + policy + "\"")) {
            batch.createJobQueue(json("{\"jobQueueName\":" + queue + ",\"priority\":1,"
                    + "\"computeEnvironmentOrder\":[{\"order\":1,\"computeEnvironment\":\"ce\"}]}"), REGION);
        }
        batch.registerJobDefinition(json("""
                {"jobDefinitionName":"plain","type":"container","containerProperties":{"image":"job:latest"}}
                """), REGION);
        batch.registerJobDefinition(json("""
                {"jobDefinitionName":"set","type":"container","containerProperties":{"image":"job:latest"},
                 "schedulingPriority":7,"propagateTags":true,"platformCapabilities":["FARGATE"]}
                """), REGION);
        batch.registerJobDefinition(json("""
                {"jobDefinitionName":"nodes","type":"multinode","nodeProperties":{"numNodes":3,"mainNode":1,
                 "nodeRangeProperties":[{"targetNodes":"0:1","container":{"image":"main:latest"}},
                   {"targetNodes":"2:","container":{"image":"worker:latest","user":"1000"}}]}}
                """), REGION);
    }

    @Test
    void aJobHasWhatItsDefinitionSaysUnlessTheRequestSaysOtherwise() {
        JsonNode defined = describe(submit("fifo", "set", ""));
        assertEquals(7, defined.path("schedulingPriority").asInt());
        assertTrue(defined.path("propagateTags").asBoolean());
        assertEquals("FARGATE", defined.path("platformCapabilities").path(0).asString());

        String array = submit("fair", "set", "\"schedulingPriorityOverride\":0,\"propagateTags\":false,"
                + "\"shareIdentifier\":\"teamA\",\"arrayProperties\":{\"size\":2}");
        for (JsonNode job : List.of(describe(array), describe(array + ":1"))) {
            assertEquals(0, job.path("schedulingPriority").asInt(-1));
            assertFalse(job.path("propagateTags").asBoolean(true));
            assertEquals("teamA", job.path("shareIdentifier").asString());
        }

        JsonNode plain = describe(submit("fifo", "plain", ""));
        assertEquals("EC2", plain.path("platformCapabilities").path(0).asString());
        for (String member : List.of("schedulingPriority", "propagateTags", "shareIdentifier", "nodeDetails")) {
            assertFalse(plain.has(member), member);
        }
    }

    @Test
    void jobsAreListedByTheirShareTogetherWithTheirStatus() {
        String job = submit("fair", "plain", "\"shareIdentifier\":\"teamA\"");
        submit("fair", "plain", "\"shareIdentifier\":\"teamB\"");

        JsonNode listed = list("\"jobQueue\":\"fair\",\"jobStatus\":\"SUCCEEDED\","
                + "\"filters\":[{\"name\":\"SHARE_IDENTIFIER\",\"values\":[\"teamA\"]}]");

        assertEquals(1, listed.size());
        assertEquals(job, listed.path(0).path("jobId").asString());
        assertEquals("teamA", listed.path(0).path("shareIdentifier").asString());
        assertEquals(0, list("\"jobQueue\":\"fair\",\"jobStatus\":\"FAILED\","
                + "\"filters\":[{\"name\":\"SHARE_IDENTIFIER\",\"values\":[\"teamA\"]}]").size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            fair |
            fifo | "shareIdentifier":"teamA"
            fair | "shareIdentifier":"team A"
            fifo | "schedulingPriorityOverride":10000
            fifo | "propagateTags":"often"
            """)
    void whatTheQueueOrTheMemberDoesNotTakeIsRefused(String queue, String more) {
        AwsException refused = assertThrows(AwsException.class,
                () -> submit(queue, "plain", more == null ? "" : more));
        assertEquals("ClientException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void eachNodeIsDescribedByTheIdThatItIsListedWith() {
        String job = submit("fifo", "nodes", "");
        JsonNode nodes = list("\"multiNodeJobId\":\"" + job + "\"");
        assertEquals(3, nodes.size());

        for (int index = 0; index < 3; index++) {
            assertEquals(job + "#" + index, nodes.path(index).path("jobId").asString());
            JsonNode node = describe(nodes.path(index).path("jobId").asString());
            assertEquals(job + "#" + index, node.path("jobId").asString());
            assertEquals("SUCCEEDED", node.path("status").asString());
            assertEquals(index, node.path("nodeDetails").path("nodeIndex").asInt());
            assertEquals(index == 1, node.path("nodeDetails").path("isMainNode").asBoolean());
            assertEquals(index == 1 ? 1 : 0, node.path("attempts").size());
            assertEquals(index == 2 ? "worker:latest" : "main:latest", node.path("container").path("image").asString());
            assertEquals(index == 2 ? "1000" : "", node.path("container").path("user").asString(""));
            assertEquals(0, node.path("container").path("exitCode").asInt(-1));
            assertFalse(node.has("nodeProperties"));
        }

        assertTrue(describe(job).has("nodeProperties"));
        assertFalse(describe(job).has("nodeDetails"));
        for (String missing : List.of("#3", "#", "#01", "#1#1")) {
            assertTrue(describe(job + missing).isMissingNode(), missing);
        }
    }

    private String submit(String queue, String definition, String more) {
        return batch.submitJob(json("{\"jobName\":\"job\",\"jobQueue\":\"" + queue + "\",\"jobDefinition\":\""
                + definition + "\"" + (more.isEmpty() ? "" : "," + more) + "}"), REGION).path("jobId").asString();
    }

    private JsonNode list(String members) {
        return batch.listJobs(json("{" + members + "}")).path("jobSummaryList");
    }

    private JsonNode describe(String job) {
        return batch.describeJobs(json("{\"jobs\":[\"" + job + "\"]}")).path("jobs").path(0);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
