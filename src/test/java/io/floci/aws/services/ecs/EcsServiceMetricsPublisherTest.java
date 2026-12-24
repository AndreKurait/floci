package io.floci.aws.services.ecs;

import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsContainerManager.ContainerStats;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** How the ECS developer guide calculates a service's utilization, from what Docker says of its tasks' containers. */
class EcsServiceMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    private static final Instant FIRST_TICK = Instant.parse("2026-12-24T08:01:01Z");
    private static final Instant SECOND_TICK = FIRST_TICK.plusSeconds(60);
    private static final long MIB = 1024 * 1024;
    private static final long NANOS = 1_000_000_000;

    private final EcsService ecs = mock(EcsService.class);
    private final EcsContainerManager containers = mock(EcsContainerManager.class);
    private final CloudWatchMetricsService cloudWatch = new CloudWatchMetricsService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));
    private final EcsServiceMetricsPublisher publisher = new EcsServiceMetricsPublisher(ecs, containers, cloudWatch,
            mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
    /** What Docker says of each container, by its id. */
    private final Map<String, ContainerStats> docker = new HashMap<>();

    @BeforeEach
    void dockerKnowsTheContainersOfThisTest() {
        when(containers.sampleContainerStats(anyList())).thenAnswer(call -> {
            Map<String, ContainerStats> known = new HashMap<>(docker);
            known.keySet().retainAll(call.<List<String>>getArgument(0));
            return known;
        });
    }

    /** The guide's Average is the service's use, and its Minimum and Maximum are single tasks'. */
    @Test
    void eachTaskIsASampleOfItsService() {
        when(ecs.runningServiceTasks()).thenReturn(List.of(
                task("api", "512", "1024", container("idle", null, null, null)),
                task("api", "512", "1024", container("busy", null, null, null))));
        used("idle", 0, 128 * MIB);
        used("busy", 0, 512 * MIB);
        publisher.publish(FIRST_TICK);
        // Of the 512 units, which are half a vCPU, a tenth and the half for a minute.
        used("idle", 3, 128 * MIB);
        used("busy", 15, 512 * MIB);
        publisher.publish(SECOND_TICK);

        Datapoint cpu = datapoint("CPUUtilization", "api", SECOND_TICK);
        assertEquals(2, cpu.sampleCount());
        assertEquals(List.of(10.0, 30.0, 50.0), List.of(cpu.minimum(), cpu.average(), cpu.maximum()));
        assertEquals("Percent", cpu.unit());
        Datapoint memory = datapoint("MemoryUtilization", "api", SECOND_TICK);
        assertEquals(List.of(12.5, 31.25, 50.0), List.of(memory.minimum(), memory.average(), memory.maximum()));
    }

    @Test
    void aNewTaskHasItsMemoryAtOnceAndItsCpuAMinuteLater() {
        when(ecs.runningServiceTasks()).thenReturn(List.of(
                task("api", "256", "512", container("new", null, null, null))));
        used("new", 600, 256 * MIB);

        publisher.publish(FIRST_TICK);

        assertNull(datapoint("CPUUtilization", "api", FIRST_TICK));
        assertEquals(50, datapoint("MemoryUtilization", "api", FIRST_TICK).average());
    }

    /** On a container instance a task can go without sizes of its own, and past what its containers reserve. */
    @Test
    void withoutASizeOfTheTaskItsContainersReservationsCount() {
        when(ecs.runningServiceTasks()).thenReturn(List.of(task("api", null, null,
                container("app", "384", "1024", "256"), container("sidecar", "128", "256", null))));
        used("app", 0, 768 * MIB);
        used("sidecar", 0, 256 * MIB);
        publisher.publish(FIRST_TICK);
        used("app", 45, 768 * MIB);
        used("sidecar", 15, 256 * MIB);
        publisher.publish(SECOND_TICK);

        assertEquals(200, datapoint("CPUUtilization", "api", SECOND_TICK).average(), 1e-9);
        assertEquals(200, datapoint("MemoryUtilization", "api", SECOND_TICK).average());
    }

    /** Floci gives each container the task's CPU as its quota, so several can use more than the task has. */
    @Test
    void withACpuOfTheTaskItsUseEndsAtAHundredPercent() {
        when(ecs.runningServiceTasks()).thenReturn(List.of(task("api", ".25 vCPU", "1GB",
                container("app", null, null, null), container("sidecar", null, null, null))));
        used("app", 0, 0);
        used("sidecar", 0, 0);
        publisher.publish(FIRST_TICK);
        used("app", 15, 0);
        used("sidecar", 15, 0);
        publisher.publish(SECOND_TICK);

        assertEquals(100, datapoint("CPUUtilization", "api", SECOND_TICK).average());
    }

    /** A container that has ended has no reading any more, and one of another service is no concern of this one's. */
    @Test
    void whatDockerDoesNotKnowIsLeftOut() {
        when(ecs.runningServiceTasks()).thenReturn(List.of(
                task("api", "1024", "1024", container("app", null, null, null), container("ended", null, null, null)),
                task("mock", "1024", "1024", container(null, null, null, null))));
        used("app", 0, 512 * MIB);
        publisher.publish(FIRST_TICK);
        used("app", 30, 512 * MIB);
        publisher.publish(SECOND_TICK);

        assertEquals(50, datapoint("CPUUtilization", "api", SECOND_TICK).average());
        assertEquals(50, datapoint("MemoryUtilization", "api", SECOND_TICK).average());
        assertNull(datapoint("MemoryUtilization", "mock", SECOND_TICK));
    }

    private static EcsTask task(String service, String cpu, String memory, Container... containers) {
        EcsTask task = new EcsTask();
        task.setClusterArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/blue");
        task.setOwningServiceArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":service/blue/" + service);
        task.setCpu(cpu);
        task.setMemory(memory);
        task.setContainers(Arrays.asList(containers));
        return task;
    }

    private static Container container(String dockerId, String cpu, String memory, String memoryReservation) {
        Container container = new Container();
        container.setDockerId(dockerId);
        container.setCpu(cpu);
        container.setMemory(memory);
        container.setMemoryReservation(memoryReservation);
        return container;
    }

    /** A reading of a machine with four CPUs: at the first tick it has run for no time, at the second for a minute. */
    private void used(String dockerId, long cpuSeconds, long memory) {
        long machineSeconds = docker.containsKey(dockerId) ? 4 * 60 : 0;
        docker.put(dockerId, new ContainerStats(JacksonConfig.jsonMapper().readValue("""
                {"read": "2026-12-24T08:00:00Z", "memory_stats": {"usage": %d},
                 "cpu_stats": {"online_cpus": 4, "system_cpu_usage": %d, "cpu_usage": {"total_usage": %d}}}
                """.formatted(memory, machineSeconds * NANOS, cpuSeconds * NANOS), Statistics.class), null, null));
    }

    private Datapoint datapoint(String metric, String service, Instant tick) {
        Instant minute = tick.minusSeconds(61);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/ECS", metric,
                List.of(new Dimension("ClusterName", "blue"), new Dimension("ServiceName", service)), minute,
                minute.plusSeconds(60), 60, List.of("Average"), null, REGION);
        return points.isEmpty() ? null : points.getFirst();
    }
}
