package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** A request repeated with its {@code clientToken} makes nothing new. {@code '} stands for {@code "} in the requests. */
class EcsClientTokenTest {

    private static final String REGION = EcsServiceFixtures.REGION;
    private static final String RUN = "'taskDefinition':'app','launchType':'FARGATE','count':2,'clientToken':'once'";
    private static final String SERVICE = "'serviceName':'web','taskDefinition':'app','desiredCount':0";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ManualClock clock = new ManualClock(Instant.parse("2026-01-01T00:00:00Z"));
    private EcsService service;
    private EcsJsonHandler handler;

    @BeforeEach
    void setUp() {
        // Each launch ends with its RunTask, so a task's stop is dated when StopTask is called and not at a later time
        // of the clock, when a launch in the background would have carried it out.
        service = EcsServiceFixtures.builder().clock(clock)
                .taskExecutors(EcsTestExecutors.inlineExecutor(), EcsTestExecutors.inlineExecutor()).build();
        handler = new EcsJsonHandler(service, mapper,
                new HostVolumePolicy(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        send("CreateCluster", "");
        send("CreateCluster", "'clusterName':'other'");
        send("RegisterTaskDefinition",
                "'family':'app','containerDefinitions':[{'name':'app','image':'app:1','memory':64}]");
    }

    @Test
    void aRepeatedRunAnswersTheTasksOfTheFirst() {
        List<String> first = run(RUN);
        assertEquals(2, first.size());
        // The cluster is the same one by its name, and the members' order doesn't count.
        assertEquals(first, run("'cluster':'default','count':2,'clientToken':'once','launchType':'FARGATE',"
                + "'taskDefinition':'app'"));
        assertEquals(2, tasksIn("default"));
        // A definition registered meanwhile changes nothing about it, and neither does one deregistered.
        send("DeregisterTaskDefinition", "'taskDefinition':'app:1'");
        assertEquals(first, run(RUN));
    }

    @Test
    void anotherRequestWithTheTokenIsRefused() {
        List<String> first = run(RUN);
        AwsException refused = assertThrows(AwsException.class, () -> run(RUN + ",'group':'batch'"));
        assertEquals("ConflictException", refused.getErrorCode());
        assertEquals("The RunTask request could not be processed due to conflicts. The provided clientToken is already"
                + " in use with a different request.", refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(Map.of("resourceIds", first), refused.getExtendedData());
        assertEquals(2, tasksIn("default"));
    }

    @Test
    void aTokenCountsInItsCluster() {
        List<String> first = run(RUN);
        List<String> other = run("'cluster':'other'," + RUN);
        assertNotEquals(first, other);
        assertEquals(other, run("'cluster':'other'," + RUN));
        assertEquals(2, tasksIn("other"));
        run(RUN.replace("once", "Once"));
        run(RUN.replace(",'clientToken':'once'", ""));
        assertEquals(6, tasksIn("default"));
    }

    @Test
    void aRefusedRunLeavesTheTokenFree() {
        assertThrows(AwsException.class, () -> run(RUN.replace("'app'", "'none'")));
        assertEquals(2, run(RUN).size());
    }

    @Test
    void aTokenCountsForADay() {
        List<String> first = run(RUN);
        clock.advance(Duration.ofHours(24));
        assertEquals(first, run(RUN));
        clock.advance(Duration.ofSeconds(1));
        assertNotEquals(first, run(RUN));
    }

    @Test
    void aTokenCountsForAnHourAfterItsLastTaskStopped() {
        List<String> first = run(RUN);
        send("StopTask", "'task':'" + first.get(0) + "'");
        clock.advance(Duration.ofHours(2));
        assertEquals(first, run(RUN));
        send("StopTask", "'task':'" + first.get(1) + "'");
        clock.advance(Duration.ofHours(1));
        assertEquals(first, run(RUN));
        clock.advance(Duration.ofSeconds(1));
        assertNotEquals(first, run(RUN));
    }

    @Test
    void repeatsAtTheSameTimeStartTheTasksOnce() throws Exception {
        try (ExecutorService callers = Executors.newFixedThreadPool(8)) {
            List<List<String>> answers = callers.invokeAll(IntStream.range(0, 8)
                    .mapToObj(caller -> (Callable<List<String>>) () -> run(RUN)).toList())
                    .stream().map(EcsClientTokenTest::answer).distinct().toList();
            assertEquals(1, answers.size());
        }
        assertEquals(2, tasksIn("default"));
    }

    @Test
    void aRepeatedCreateServiceAnswersTheService() {
        String create = SERVICE + ",'clientToken':'once'";
        JsonNode first = send("CreateService", create);
        assertEquals(first, send("CreateService", create));
        send("DeregisterTaskDefinition", "'taskDefinition':'app:1'");
        assertEquals(first, send("CreateService", create));
        send("RegisterTaskDefinition",
                "'family':'app','containerDefinitions':[{'name':'app','image':'app:1','memory':64}]");
        for (String other : List.of(SERVICE, SERVICE + ",'clientToken':'twice'",
                create + ",'enableExecuteCommand':true")) {
            AwsException refused = assertThrows(AwsException.class, () -> send("CreateService", other));
            assertEquals("Creation of service was not idempotent.", refused.getMessage());
        }
        send("DeleteService", "'service':'web'");
        send("CreateService", SERVICE);
        assertThrows(AwsException.class, () -> send("CreateService", create));
    }

    @Test
    void aRepeatedCreateTaskSetAnswersTheTaskSet() {
        send("CreateService", "'serviceName':'web','desiredCount':0,'deploymentController':{'type':'EXTERNAL'}");
        String create = "'cluster':'default','service':'web','taskDefinition':'app','clientToken':'once'";
        String first = send("CreateTaskSet", create).at("/taskSet/taskSetArn").asString();
        assertEquals(first, send("CreateTaskSet", create).at("/taskSet/taskSetArn").asString());
        assertEquals(1, taskSets());
        send("CreateTaskSet", create.replace("once", "twice"));
        assertEquals(2, taskSets());
        send("DeleteTaskSet", "'cluster':'default','service':'web','force':true,'taskSet':'" + first + "'");
        assertNotEquals(first, send("CreateTaskSet", create).at("/taskSet/taskSetArn").asString());
    }

    @Test
    void aResetFreesTheTokens() {
        List<String> first = run(RUN);
        service.clear();
        assertNotEquals(first, run(RUN));
    }

    private static List<String> answer(Future<List<String>> call) {
        try {
            return call.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int taskSets() {
        return send("DescribeTaskSets", "'cluster':'default','service':'web'").path("taskSets").size();
    }

    private int tasksIn(String cluster) {
        return send("ListTasks", "'cluster':'" + cluster + "'").path("taskArns").size();
    }

    private List<String> run(String members) {
        return send("RunTask", members).path("tasks").valueStream().map(task -> task.path("taskArn").asString())
                .toList();
    }

    private JsonNode send(String action, String members) {
        JsonNode request = mapper.readTree("{" + members.replace('\'', '"') + "}");
        return mapper.valueToTree(handler.handle(action, request, REGION).getEntity());
    }
}
