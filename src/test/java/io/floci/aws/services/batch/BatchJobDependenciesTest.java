package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchRunResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** When a job with a {@code dependsOn} runs, waits and fails, with containers that end when the test says so. */
class BatchJobDependenciesTest {

    private static final String REGION = "us-east-1";

    private final BatchDockerRunner runner = mock(BatchDockerRunner.class);
    private final EmulatorConfig.BatchServiceConfig settings = mock(EmulatorConfig.BatchServiceConfig.class);
    private final Deque<Runnable> threads = new ArrayDeque<>();
    /** What the container of a job does, by the job's name, and its exit code; one that isn't here ends with 0. */
    private final Map<String, ToIntFunction<BatchJob>> containers = new HashMap<>();
    /** The jobs whose containers ran, by name, an array's children with their index. */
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
            String name = job.getJobName() + (job.getArrayIndex() == null ? "" : ":" + job.getArrayIndex());
            ran.add(name);
            int exit = containers.getOrDefault(name, ignored -> 0).applyAsInt(job);
            return new BatchRunResult(exit, exit == 0 ? null : "failed", "log", 1L, 2L, false);
        });
        batch = new BatchService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), config,
                JacksonConfig.jsonMapper(), runner, Clock.systemUTC(), new BatchService.JobThreads() {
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
        batch.createJobQueue(json("""
                {"jobQueueName":"queue","priority":1,
                 "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]}
                """.formatted(environment)), REGION);
        batch.registerJobDefinition(json("""
                {"jobDefinitionName":"job","type":"container","containerProperties":{"image":"job:latest"}}
                """), REGION);
    }

    @Test
    void aJobRunsOnceAllTheJobsItNamesHaveSucceeded() {
        List<String> last = new ArrayList<>();
        containers.put("second", job -> {
            runThreads();
            assertEquals("PENDING", status(last.getFirst()));
            return 0;
        });
        String first = submit("first", "");
        String second = submit("second", "");
        last.add(submit("last", after(first, second)));
        JsonNode submitted = describe(last.getFirst());
        assertEquals(List.of(first, second), IntStream.range(0, 2)
                .mapToObj(index -> submitted.path("dependsOn").path(index).path("jobId").asString()).toList());
        assertTrue(describe(first).path("dependsOn").isArray());

        runThreads();

        assertEquals("SUCCEEDED", status(last.getFirst()));
        assertEquals(List.of("first", "second", "last"), ran);
    }

    @Test
    void aJobFailsWithADependencyAndLetsTheOnesThatWaitForItFail() {
        List<String> waiting = new ArrayList<>();
        containers.put("runs", job -> {
            runThreads();
            assertEquals(List.of("FAILED", "FAILED"), waiting.stream().map(this::status).toList());
            return 0;
        });
        containers.put("fails", job -> 1);
        String runs = submit("runs", "");
        String fails = submit("fails", "");
        waiting.add(submit("next", after(runs, fails)));
        waiting.add(submit("afterNext", after(waiting.getFirst())));

        runThreads();

        assertEquals(List.of("runs", "fails"), ran);
        for (String job : waiting) {
            assertEquals("Dependent Job failed", describe(job).path("statusReason").asString());
            assertTrue(describe(job).path("stoppedAt").isNumber());
            assertFalse(describe(job).path("isCancelled").asBoolean());
        }
    }

    @Test
    void aJobWaitsForTheLastAttemptOfItsDependency() {
        List<String> attempts = new ArrayList<>();
        List<String> waiting = new ArrayList<>();
        containers.put("retried", job -> {
            attempts.add(job.getJobId());
            runThreads();
            assertEquals("PENDING", status(waiting.getFirst()));
            return attempts.size() == 1 ? 1 : 0;
        });
        waiting.add(submit("waits", after(submit("retried", "\"retryStrategy\":{\"attempts\":2}"))));

        runThreads();

        assertEquals(List.of("retried", "retried", "waits"), ran);
        assertEquals("SUCCEEDED", status(waiting.getFirst()));
    }

    @Test
    void anArrayWithASequentialDependencyRunsOneChildAfterTheOther() {
        List<String> array = new ArrayList<>();
        containers.put("array:1", job -> {
            runThreads();
            assertEquals(List.of("SUCCEEDED", "RUNNING", "PENDING", "PENDING"), childStatuses(array.getFirst(), 4));
            assertEquals("PENDING", status(array.getFirst()));
            return 1;
        });
        array.add(submit("array", "\"arrayProperties\":{\"size\":4},\"dependsOn\":[{\"type\":\"SEQUENTIAL\"}]"));

        runThreads();

        assertEquals(List.of("array:0", "array:1"), ran);
        assertEquals(List.of("SUCCEEDED", "FAILED", "FAILED", "FAILED"), childStatuses(array.getFirst(), 4));
        assertEquals("FAILED", status(array.getFirst()));
    }

    @Test
    void eachChildWaitsForTheOneWithItsIndex() {
        containers.put("one:1", job -> 1);
        List<String> two = new ArrayList<>();
        containers.put("one:2", job -> {
            runThreads();
            assertEquals(List.of("SUCCEEDED", "FAILED", "PENDING"), childStatuses(two.getFirst(), 3));
            return 0;
        });
        String one = submit("one", "\"arrayProperties\":{\"size\":3}");
        two.add(submit("two", "\"arrayProperties\":{\"size\":3}," + dependsOn(one, "N_TO_N")));

        runThreads();

        assertEquals(List.of("SUCCEEDED", "FAILED", "SUCCEEDED"), childStatuses(two.getFirst(), 3));
        assertEquals(List.of("one:0", "one:1", "one:2", "two:0", "two:2"), ran.stream().sorted().toList());
    }

    @Test
    void aJobWaitsForAllChildrenOfAnArrayAndAnArrayForAJob() {
        String first = submit("first", "");
        String array = submit("array", "\"arrayProperties\":{\"size\":2}," + after(first));
        String last = submit("last", after(array));
        containers.put("array:1", job -> {
            runThreads();
            assertEquals("PENDING", status(last));
            return 0;
        });

        runThreads();

        assertEquals("first", ran.getFirst());
        assertEquals("last", ran.getLast());
        assertEquals(4, ran.size());
        assertEquals("SUCCEEDED", status(last));
    }

    /** "A PENDING job is cancelled after all dependency jobs are completed." */
    @Test
    void aWaitingJobThatIsCancelledFailsWhenItsDependenciesHaveEnded() {
        List<String> waiting = new ArrayList<>();
        containers.put("runs", job -> {
            runThreads();
            control("cancel", waiting.getFirst());
            control("terminate", waiting.getLast());
            runThreads();
            assertEquals(List.of("PENDING", "PENDING"), waiting.stream().map(this::status).toList());
            assertTrue(describe(waiting.getFirst()).path("isCancelled").asBoolean());
            return 0;
        });
        String runs = submit("runs", "");
        waiting.add(submit("cancelled", after(runs)));
        waiting.add(submit("terminated", after(runs)));

        runThreads();

        assertEquals(List.of("runs"), ran);
        for (String job : waiting) {
            assertEquals("FAILED", status(job));
            assertEquals("no longer needed", describe(job).path("statusReason").asString());
        }
        assertTrue(describe(waiting.getLast()).path("isTerminated").asBoolean());
        Map<String, JsonNode> listed = batch.listJobs(json("""
                {"jobQueue":"queue","filters":[{"name":"JOB_DEFINITION","values":["job"]}]}
                """)).path("jobSummaryList").valueStream()
                .collect(Collectors.toMap(job -> job.path("jobName").asString(), job -> job));
        assertTrue(listed.get("cancelled").path("isCancelled").asBoolean());
        assertFalse(listed.get("cancelled").has("isTerminated"));
        assertTrue(listed.get("terminated").path("isTerminated").asBoolean());
        assertFalse(listed.get("runs").has("isCancelled"));
    }

    @Test
    void aRunningDependencyThatIsTerminatedFailsTheJobsThatWaitForIt() {
        List<String> waiting = new ArrayList<>();
        containers.put("runs", job -> {
            runThreads();
            control("terminate", job.getJobId());
            runThreads();
            assertEquals("FAILED", status(waiting.getFirst()));
            return 137;
        });
        waiting.add(submit("waits", after(submit("runs", ""))));

        runThreads();

        assertEquals(List.of("runs"), ran);
    }

    @Test
    void aJobWaitsForItsResourcesOnceItsDependenciesHaveSucceeded() {
        batch.createConsumableResource(json("""
                {"consumableResourceName":"licenses","resourceType":"REPLENISHABLE","totalQuantity":1}
                """));
        String needs = "\"consumableResourcePropertiesOverride\":{\"consumableResourceList\":["
                + "{\"consumableResource\":\"licenses\",\"quantity\":1}]}";
        List<String> last = new ArrayList<>();
        containers.put("holds", job -> {
            runThreads();
            assertEquals("RUNNABLE", status(last.getFirst()));
            return 0;
        });
        String first = submit("first", "");
        String holds = submit("holds", needs);
        last.add(submit("last", needs + "," + after(first)));

        runThreads();

        assertEquals(List.of("first", "holds", "last"), ran);
        assertEquals("SUCCEEDED", status(holds));
        assertEquals("SUCCEEDED", status(last.getFirst()));
    }

    @Test
    void inImmediateModeAJobIsDecidedOnWhenItIsSubmitted() {
        when(settings.runnerMode()).thenReturn("immediate");
        String first = submit("first", "");
        assertEquals("SUCCEEDED", status(submit("second", after(first))));
        String sequence = submit("sequence",
                "\"arrayProperties\":{\"size\":3},\"dependsOn\":[{\"type\":\"SEQUENTIAL\"}]");
        assertEquals("SUCCEEDED", status(sequence));

        when(settings.runnerMode()).thenReturn("docker");
        containers.put("fails", job -> 1);
        String fails = submit("fails", "");
        runThreads();
        when(settings.runnerMode()).thenReturn("immediate");
        assertEquals("FAILED", status(submit("third", after(first, fails))));
    }

    /** The guide has the type for arrays without a job ID; with one it names a job to wait for, as without a type. */
    @Test
    void aSequentialDependencyOnAJobIsAPlainOne() {
        String second = submit("second", dependsOn(submit("first", ""), "SEQUENTIAL"));
        runThreads();
        assertEquals(List.of("first", "second"), ran);
        assertEquals("SEQUENTIAL", describe(second).path("dependsOn").path(0).path("type").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"dependsOn\":{\"jobId\":\"JOB\"}",
            "\"dependsOn\":[{}]",
            "\"dependsOn\":[{\"type\":\"SEQUENTIAL\"}]",
            "\"dependsOn\":[{\"type\":\"N_TO_N\"}]",
            "\"dependsOn\":[{\"jobId\":\"missing\"}]",
            "\"dependsOn\":[{\"jobId\":\"JOB\",\"type\":\"OTHER\"}]",
            "\"dependsOn\":[{\"jobId\":\"ARRAY\",\"type\":\"N_TO_N\"}]",
            "\"arrayProperties\":{\"size\":2},\"dependsOn\":[{\"jobId\":\"JOB\",\"type\":\"N_TO_N\"}]",
            "\"arrayProperties\":{\"size\":4},\"dependsOn\":[{\"jobId\":\"ARRAY\",\"type\":\"N_TO_N\"}]"})
    void aDependencyThatCannotBeMetIsRefused(String dependsOn) {
        String job = submit("job", "");
        String array = submit("array", "\"arrayProperties\":{\"size\":3}");
        assertRefused(dependsOn.replace("JOB", job).replace("ARRAY", array));
    }

    @Test
    void aJobCanDependOnTwentyOthers() {
        String[] jobs = IntStream.range(0, 21).mapToObj(index -> submit("job" + index, "")).toArray(String[]::new);
        assertRefused(after(jobs));
        assertEquals(20, describe(submit("last", after(List.of(jobs).subList(0, 20).toArray(String[]::new))))
                .path("dependsOn").size());
    }

    private void assertRefused(String more) {
        AwsException refused = assertThrows(AwsException.class, () -> submit("refused", more));
        assertEquals("ClientException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private static String after(String... jobs) {
        return "\"dependsOn\":[" + List.of(jobs).stream().map(job -> "{\"jobId\":\"" + job + "\"}")
                .collect(Collectors.joining(",")) + "]";
    }

    private static String dependsOn(String job, String type) {
        return "\"dependsOn\":[{\"jobId\":\"" + job + "\",\"type\":\"" + type + "\"}]";
    }

    private void control(String operation, String job) {
        JsonNode request = json("{\"jobId\":\"" + job + "\",\"reason\":\"no longer needed\"}");
        if ("cancel".equals(operation)) {
            batch.cancelJob(request);
        } else {
            batch.terminateJob(request);
        }
    }

    private String submit(String name, String more) {
        return batch.submitJob(json("{\"jobName\":\"" + name + "\",\"jobQueue\":\"queue\",\"jobDefinition\":\"job\""
                + (more.isEmpty() ? "" : "," + more) + "}"), REGION).path("jobId").asString();
    }

    private void runThreads() {
        while (!threads.isEmpty()) {
            threads.remove().run();
        }
    }

    private List<String> childStatuses(String array, int size) {
        return IntStream.range(0, size).mapToObj(index -> status(array + ":" + index)).toList();
    }

    private String status(String job) {
        return describe(job).path("status").asString();
    }

    private JsonNode describe(String job) {
        return batch.describeJobs(json("{\"jobs\":[\"" + job + "\"]}")).path("jobs").path(0);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
