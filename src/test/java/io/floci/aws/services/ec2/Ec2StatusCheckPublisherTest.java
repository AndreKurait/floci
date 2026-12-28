package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.ec2.Ec2InstanceStatusChecks.Failure;
import io.floci.aws.services.ec2.Ec2Service.RunningInstance;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What the status checks say of an instance whose container is paused, and what they do not take for a failure. */
class Ec2StatusCheckPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    private static final Instant START = Instant.parse("2026-12-28T08:01:01Z");

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2InstanceStatusChecks checks = new Ec2InstanceStatusChecks();
    private final DockerClient docker = mock(DockerClient.class);
    private final ListContainersCmd listing = mock(ListContainersCmd.class, Answers.RETURNS_SELF);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final CloudWatchMetricsService cloudWatch = new CloudWatchMetricsService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));

    @BeforeEach
    void metricsAreOn() {
        when(config.services().ec2().cloudwatchMetricsEnabled()).thenReturn(true);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(true);
        when(docker.listContainersCmd()).thenReturn(listing);
        when(listing.withLabelFilter(anyMap())).thenReturn(listing);
    }

    @Test
    void anInstanceFailsFromTheFirstCheckThatFindsItPausedUntilOneThatDoesNot() {
        running("i-1", "i-2");

        check(0);
        assertEquals(Optional.empty(), checks.failure("i-1"));
        check(1, "i-1");
        check(2, "i-1");
        assertEquals(Optional.of(new Failure(minute(1), 2)), checks.failure("i-1"));
        assertEquals(Optional.empty(), checks.failure("i-2"));
        check(3);
        assertEquals(Optional.empty(), checks.failure("i-1"));
        check(4, "i-1");
        assertEquals(Optional.of(new Failure(minute(4), 1)), checks.failure("i-1"));

        assertEquals(List.of(0.0, 1.0, 1.0, 0.0, 1.0), samples("StatusCheckFailed", "i-1", 5));
        assertEquals(List.of(0.0, 1.0, 1.0, 0.0, 1.0), samples("StatusCheckFailed_Instance", "i-1", 5));
        assertEquals(List.of(0.0, 0.0, 0.0, 0.0, 0.0), samples("StatusCheckFailed_System", "i-1", 5));
        assertEquals(List.of(0.0, 0.0, 0.0, 0.0, 0.0), samples("StatusCheckFailed", "i-2", 5));
    }

    @Test
    void aDockerThatDoesNotAnswerSaysNothing() {
        running("i-1", "i-2");
        check(0, "i-1");
        when(listing.exec()).thenThrow(new IllegalStateException("timed out"));

        publisher().publish(minute(1));

        assertEquals(Optional.of(new Failure(minute(0), 1)), checks.failure("i-1"));
        assertEquals(Optional.empty(), checks.failure("i-2"));
        assertEquals(List.of(1.0), samples("StatusCheckFailed", "i-1", 2));
    }

    @Test
    void aMinuteInWhichAllArePausedDoesNotCount() {
        running("i-1", "i-2");
        RunningInstance withoutContainer = new RunningInstance(ACCOUNT, REGION, "i-node", null);
        List<RunningInstance> all = Stream.concat(ec2.runningInstances().stream(), Stream.of(withoutContainer)).toList();
        when(ec2.runningInstances()).thenReturn(all);

        check(0, "i-1");
        check(1, "i-1", "i-2");
        assertEquals(Optional.of(new Failure(minute(0), 0)), checks.failure("i-1"));
        assertEquals(Optional.of(new Failure(minute(1), 0)), checks.failure("i-2"));
        check(2, "i-1");
        assertEquals(Optional.of(new Failure(minute(0), 1)), checks.failure("i-1"));
    }

    @Test
    void theOnlyInstanceCounts() {
        running("i-1");
        check(0, "i-1");
        assertEquals(Optional.of(new Failure(minute(0), 1)), checks.failure("i-1"));
    }

    @Test
    void withoutMetricsTheChecksGoOn() {
        when(config.services().ec2().cloudwatchMetricsEnabled()).thenReturn(false);
        running("i-1", "i-2");
        check(0, "i-1");
        assertEquals(Optional.of(new Failure(minute(0), 1)), checks.failure("i-1"));
        assertEquals(List.of(), samples("StatusCheckFailed", "i-1", 1));
    }

    @Test
    void mockInstancesPassWithoutAskingDocker() {
        when(config.services().ec2().mock()).thenReturn(true);
        running("i-1");
        publisher().publish(minute(0));
        verifyNoInteractions(docker);
        assertEquals(List.of(0.0), samples("StatusCheckFailed", "i-1", 1));
    }

    private Ec2StatusCheckPublisher publisher() {
        return new Ec2StatusCheckPublisher(ec2, checks, docker, cloudWatch, config);
    }

    private void running(String... instanceIds) {
        List<RunningInstance> running = Stream.of(instanceIds)
                .map(id -> new RunningInstance(ACCOUNT, REGION, id, "container-of-" + id)).toList();
        when(ec2.runningInstances()).thenReturn(running);
    }

    /** The check of {@code minute}, which finds the containers of {@code paused} paused and all others running. */
    private void check(int minute, String... paused) {
        Set<String> ids = Set.of(paused);
        List<Container> containers = ec2.runningInstances().stream().filter(one -> one.containerId() != null).map(one -> {
            Container container = mock(Container.class);
            when(container.getId()).thenReturn(one.containerId());
            when(container.getState()).thenReturn(ids.contains(one.instanceId()) ? "paused" : "running");
            return container;
        }).toList();
        when(listing.exec()).thenReturn(containers);
        publisher().publish(minute(minute));
    }

    private static Instant minute(int minute) {
        return START.plusSeconds(60L * minute);
    }

    private List<Double> samples(String metric, String instanceId, int minutes) {
        Instant from = START.minusSeconds(61);
        return cloudWatch.getMetricStatistics("AWS/EC2", metric, List.of(new Dimension("InstanceId", instanceId)), from,
                from.plusSeconds(60L * minutes), 60, List.of("Sum"), null, REGION).stream().map(Datapoint::sum).toList();
    }
}
