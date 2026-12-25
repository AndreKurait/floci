package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchRunResult;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which jobs start when, by what the consumable resources they need have left. Every job runs on the test's thread. */
class BatchConsumableResourcesTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:batch:us-east-1:000000000000:consumable-resource/";

    private final MutableClock clock = new MutableClock();
    private final BatchDockerRunner runner = mock(BatchDockerRunner.class);
    private final EmulatorConfig.BatchServiceConfig settings = mock(EmulatorConfig.BatchServiceConfig.class);
    private final Deque<Runnable> threads = new ArrayDeque<>();
    /** What the container of the job with a name does, and its exit code; one that isn't here ends with 0. */
    private final Map<String, ToIntFunction<BatchJob>> containers = new HashMap<>();
    private final List<String> ran = new ArrayList<>();
    private BatchService batch;

    @BeforeEach
    void open() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.batch()).thenReturn(settings);
        when(settings.runnerMode()).thenReturn("docker");
        when(runner.run(any(BatchJob.class), anyInt(), any(JobSubnet.class))).thenAnswer(call -> {
            BatchJob job = call.getArgument(0);
            ran.add(job.getJobName());
            int exit = containers.getOrDefault(job.getJobName(), any -> 0).applyAsInt(job);
            return new BatchRunResult(exit, exit == 0 ? null : "failed", "log", 1L, 2L, false);
        });
        batch = new BatchService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), config,
                JacksonConfig.jsonMapper(), runner, clock, new BatchService.JobThreads() {
                    @Override
                    public void start(Runnable jobRun) {
                        threads.add(jobRun);
                    }

                    @Override
                    public void sleepMillis(long millis) {
                    }
                });
        String environment = batch.createComputeEnvironment(json("""
                {"computeEnvironmentName":"ce","type":"UNMANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        for (String queue : List.of("queue", "other")) {
            batch.createJobQueue(json("""
                    {"jobQueueName":"%s","priority":1,
                     "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]}
                    """.formatted(queue, environment)), REGION);
        }
        batch.registerJobDefinition(json("""
                {"jobDefinitionName":"job","type":"container","containerProperties":{"image":"job:latest"},
                 "consumableResourceProperties":{"consumableResourceList":[
                   {"consumableResource":"licenses","quantity":2}]}}
                """), REGION);
    }

    @Test
    void aJobWaitsUntilAnotherEndsAndGivesBackWhatItUsed() {
        create("licenses", "REPLENISHABLE", 3);
        List<String> second = new ArrayList<>();
        containers.put("first", job -> {
            assertQuantities("licenses", 3, 2, 1);
            second.add(submit("second", ""));
            runThreads();
            assertEquals("RUNNABLE", status(second.getFirst()));
            return 0;
        });

        String first = submit("first", "");
        runThreads();

        assertEquals("SUCCEEDED", status(first));
        assertEquals("SUCCEEDED", status(second.getFirst()));
        assertEquals(List.of("first", "second"), ran);
        assertQuantities("licenses", 3, 0, 3);
    }

    @Test
    void aFailedJobGivesBackWhatItUsedAndARetryKeepsIt() {
        create("licenses", "REPLENISHABLE", 2);
        List<String> waiting = new ArrayList<>();
        containers.put("fails", job -> {
            if (waiting.isEmpty()) {
                waiting.add(submit("waits", ""));
            }
            runThreads();
            assertQuantities("licenses", 2, 2, 0);
            assertEquals("RUNNABLE", status(waiting.getFirst()));
            return 1;
        });

        String fails = submit("fails", "\"retryStrategy\":{\"attempts\":2}");
        runThreads();

        assertEquals("FAILED", status(fails));
        assertEquals(List.of("fails", "fails", "waits"), ran);
        assertQuantities("licenses", 2, 0, 2);
    }

    @Test
    void aTerminatedJobGivesBackWhatItUsedAndACancelledOneLeavesTheQueue() {
        create("licenses", "REPLENISHABLE", 2);
        List<String> waiting = new ArrayList<>();
        containers.put("runs", job -> {
            waiting.add(submit("cancelled", ""));
            waiting.add(submit("last", ""));
            runThreads();
            batch.cancelJob(json("{\"jobId\":\"%s\",\"reason\":\"no\"}".formatted(waiting.getFirst())));
            batch.terminateJob(json("{\"jobId\":\"%s\",\"reason\":\"no\"}".formatted(job.getJobId())));
            assertQuantities("licenses", 2, 0, 2);
            return 137;
        });

        String runs = submit("runs", "");
        runThreads();

        assertEquals("FAILED", status(runs));
        assertEquals("FAILED", status(waiting.getFirst()));
        assertEquals("SUCCEEDED", status(waiting.getLast()));
        assertEquals(List.of("runs", "last"), ran);
        assertQuantities("licenses", 2, 0, 2);
    }

    @Test
    void jobsUseUpAResourceThatIsNotReplenishedAndWaitForMore() {
        create("licenses", "NON_REPLENISHABLE", 3);
        String first = submit("first", "");
        String second = submit("second", "");
        runThreads();
        assertEquals("SUCCEEDED", status(first));
        assertEquals("RUNNABLE", status(second));
        assertQuantities("licenses", 1, 0, 1);

        update("licenses", "ADD", 1, null);
        runThreads();

        assertEquals("SUCCEEDED", status(second));
        assertQuantities("licenses", 0, 0, 0);
    }

    @Test
    void aJobGetsNothingAnEarlierOneOfItsQueueWaitsFor() {
        create("licenses", "REPLENISHABLE", 1);
        create("other", "REPLENISHABLE", 1);
        String large = submit("large", "");
        String small = submit("small", needs("licenses", 1));
        String apart = submit("apart", needs("other", 1));
        String elsewhere = submitTo("other", "elsewhere", needs("licenses", 1));
        String none = submit("none", needs("licenses", 0));
        runThreads();

        assertEquals("RUNNABLE", status(large));
        assertEquals("RUNNABLE", status(small));
        assertEquals("SUCCEEDED", status(apart));
        assertEquals("SUCCEEDED", status(elsewhere));
        assertEquals("SUCCEEDED", status(none));

        update("licenses", "SET", 2, null);
        runThreads();
        assertEquals("SUCCEEDED", status(large));
        assertEquals("SUCCEEDED", status(small));
    }

    @Test
    void aJobTakesAllItNeedsOrNothing() {
        create("licenses", "REPLENISHABLE", 2);
        String job = submit("both", needs("licenses", 1).replace("}]", "},"
                + "{\"consumableResource\":\"" + ARN + "seats\",\"quantity\":1}]"));
        runThreads();
        assertEquals("RUNNABLE", status(job));
        assertQuantities("licenses", 2, 0, 2);

        create("seats", "REPLENISHABLE", 1);
        runThreads();
        assertEquals("SUCCEEDED", status(job));
    }

    @Test
    void aTotalBelowWhatJobsUseIsReachedAsTheyEnd() {
        create("licenses", "REPLENISHABLE", 5);
        containers.put("runs", job -> {
            update("licenses", "SET", 1, null);
            assertQuantities("licenses", 2, 2, 0);
            batch.deleteConsumableResource(named("licenses"));
            create("licenses", "REPLENISHABLE", 4);
            assertQuantities("licenses", 4, 2, 2);
            update("licenses", "REMOVE", 3, null);
            assertQuantities("licenses", 2, 2, 0);
            return 0;
        });
        submit("runs", "");
        runThreads();
        assertQuantities("licenses", 1, 0, 1);
        update("licenses", "REMOVE", 5, null);
        assertQuantities("licenses", 0, 0, 0);
    }

    @Test
    void aClientTokenMakesAnUpdateCountOnceForEightHours() {
        create("licenses", "REPLENISHABLE", 1);
        update("licenses", "ADD", 2, "token");
        update("licenses", "ADD", 2, "token");
        assertQuantities("licenses", 3, 0, 3);
        update("licenses", "ADD", 1, "token");
        assertQuantities("licenses", 4, 0, 4);
        clock.advance(Duration.ofHours(8));
        update("licenses", "ADD", 2, "token");
        assertQuantities("licenses", 6, 0, 6);
    }

    @Test
    void eachJobOfAnArrayAndEachNodeNeedsItsOwn() {
        when(settings.runnerMode()).thenReturn("immediate");
        create("licenses", "NON_REPLENISHABLE", 5);
        String array = submit("array", "\"arrayProperties\":{\"size\":3}");
        runThreads();
        assertEquals("SUCCEEDED", status(array + ":0"));
        assertEquals("SUCCEEDED", status(array + ":1"));
        assertEquals("RUNNABLE", status(array + ":2"));
        update("licenses", "SET", 2, null);
        runThreads();
        assertEquals("SUCCEEDED", status(array));

        batch.registerJobDefinition(json("""
                {"jobDefinitionName":"nodes","type":"multinode","nodeProperties":{"numNodes":3,"mainNode":0,
                 "nodeRangeProperties":[
                   {"targetNodes":"0:2","container":{"image":"job:latest"},"consumableResourceProperties":
                     {"consumableResourceList":[{"consumableResource":"licenses","quantity":2}]}},
                   {"targetNodes":"2:","container":{"image":"job:latest"},"consumableResourceProperties":
                     {"consumableResourceList":[{"consumableResource":"licenses","quantity":3}]}}]}}
                """), REGION);
        String nodes = submitDefinition("nodes", "nodes", "\"nodeOverrides\":{\"nodePropertyOverrides\":[{"
                + "\"targetNodes\":\"0\"," + needs("licenses", 1) + "}]}");
        JsonNode listed = batch.listJobsByConsumableResource(json("""
                {"consumableResource":"licenses","filters":[{"name":"JOB_NAME","values":["NOD*"]}]}
                """)).path("jobs");
        assertEquals(1, listed.size());
        assertEquals(6, listed.path(0).path("quantity").asInt());
        update("licenses", "SET", 5, null);
        runThreads();
        assertEquals("RUNNABLE", status(nodes));
        update("licenses", "ADD", 1, null);
        runThreads();
        assertEquals("SUCCEEDED", status(nodes));
        assertQuantities("licenses", 0, 0, 0);
    }

    @Test
    void whatCannotBeReadIsRefused() {
        create("licenses", "REPLENISHABLE", 1);
        AwsException there = assertThrows(AwsException.class, () -> create("licenses", "REPLENISHABLE", 1));
        assertEquals(409, there.getHttpStatus());
        for (String request : List.of("{}", "{\"consumableResourceName\":\"a/b\"}",
                "{\"consumableResourceName\":\"a\",\"resourceType\":\"OTHER\"}",
                "{\"consumableResourceName\":\"a\",\"totalQuantity\":-1}",
                "{\"consumableResourceName\":\"a\",\"totalQuantity\":1.5}")) {
            assertRefused(() -> batch.createConsumableResource(json(request)));
        }
        assertRefused(() -> update("licenses", "MULTIPLY", 1, null));
        assertRefused(() -> update("licenses", "SET", -1, null));
        assertRefused(() -> update("licenses", "ADD", 1, "x".repeat(65)));
        assertRefused(() -> update("absent", "ADD", 1, null));
        assertRefused(() -> submit("negative", needs("licenses", -1)));
        assertRefused(() -> batch.listConsumableResources(json("{\"filters\":[{\"name\":\"OTHER\"}]}")));
        assertRefused(() -> batch.listConsumableResources(json("{\"maxResults\":101}")));
        assertQuantities("licenses", 1, 0, 1);
    }

    private static void assertRefused(Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("ClientException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private void runThreads() {
        while (!threads.isEmpty()) {
            threads.remove().run();
        }
    }

    private void create(String name, String type, long total) {
        assertEquals(ARN + name, batch.createConsumableResource(json("""
                {"consumableResourceName":"%s","resourceType":"%s","totalQuantity":%d}
                """.formatted(name, type, total))).path("consumableResourceArn").asString());
    }

    private void update(String name, String operation, long quantity, String token) {
        batch.updateConsumableResource(json("""
                {"consumableResource":"%s","operation":"%s","quantity":%d%s}
                """.formatted(name, operation, quantity,
                token == null ? "" : ",\"clientToken\":\"" + token + "\"")));
    }

    private static String needs(String resource, long quantity) {
        return "\"consumableResourcePropertiesOverride\":{\"consumableResourceList\":[{\"consumableResource\":\""
                + resource + "\",\"quantity\":" + quantity + "}]}";
    }

    private String submit(String name, String more) {
        return submitTo("queue", name, more);
    }

    private String submitTo(String queue, String name, String more) {
        return submit(queue, name, "job", more);
    }

    private String submitDefinition(String name, String definition, String more) {
        return submit("queue", name, definition, more);
    }

    private String submit(String queue, String name, String definition, String more) {
        return batch.submitJob(json("""
                {"jobName":"%s","jobQueue":"%s","jobDefinition":"%s"%s}
                """.formatted(name, queue, definition, more.isEmpty() ? "" : "," + more)), REGION)
                .path("jobId").asString();
    }

    private String status(String job) {
        JsonNode described = batch.describeJobs(json("{\"jobs\":[\"%s\"]}".formatted(job))).path("jobs");
        assertEquals(1, described.size());
        return described.path(0).path("status").asString();
    }

    private void assertQuantities(String name, long total, long inUse, long available) {
        JsonNode described = batch.describeConsumableResource(named(name));
        assertEquals(List.of(total, inUse, available), List.of(described.path("totalQuantity").asLong(),
                described.path("inUseQuantity").asLong(), described.path("availableQuantity").asLong()));
    }

    private static JsonNode named(String name) {
        return json("{\"consumableResource\":\"%s\"}".formatted(name));
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
