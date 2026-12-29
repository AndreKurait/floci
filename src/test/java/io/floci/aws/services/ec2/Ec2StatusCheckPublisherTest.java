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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doReturn;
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

    /** A stopped container neither fails nor works, so it does not make the pause of all others count. */
    @Test
    void aMinuteInWhichAllThatRunArePausedDoesNotCount() {
        running("i-1", "i-2", "i-3");
        listed(Map.of("i-1", "paused", "i-2", "paused", "i-3", "exited"));
        publisher().publish(minute(0));
        assertEquals(Optional.of(new Failure(minute(0), 0)), checks.failure("i-1"));
    }

    @Test
    void anInstancePassesWhileItIsCapturedHoweverLongThatTakes() {
        running("i-1", "i-2");
        assertEquals("image", checks.capturing("container-of-i-1", () -> {
            for (int minute = 0; minute < 5; minute++) {
                check(minute, "i-1");
                assertEquals(Optional.empty(), checks.failure("i-1"));
            }
            return "image";
        }));
        assertEquals(List.of(0.0, 0.0, 0.0, 0.0, 0.0), samples("StatusCheckFailed", "i-1", 5));

        check(5, "i-1");
        assertEquals(Optional.of(new Failure(minute(5), 1)), checks.failure("i-1"));
    }

    @Test
    void aCaptureThatBeginsAndEndsWhileDockerAnswersIsNoFailure() {
        running("i-1", "i-2");
        List<Container> containers = containers(Map.of("i-1", "paused", "i-2", "running"));
        when(listing.exec()).thenAnswer(call -> checks.capturing("container-of-i-1", () -> containers));
        publisher().publish(minute(0));
        assertEquals(Optional.empty(), checks.failure("i-1"));
    }

    /** A commit that takes longer than Floci waits for Docker fails here, while Docker goes on with it. */
    @Test
    void anInstanceWhoseCaptureFailedPassesUntilDockerLetsItGoOn() {
        running("i-1", "i-2");
        assertThrows(IllegalStateException.class, () -> checks.capturing("container-of-i-1", () -> {
            throw new IllegalStateException("timed out");
        }));
        check(0, "i-1");
        check(1, "i-1");
        assertEquals(Optional.empty(), checks.failure("i-1"));
        check(2);
        check(3, "i-1");
        assertEquals(Optional.of(new Failure(minute(3), 1)), checks.failure("i-1"));
    }

    @Test
    void failuresWithoutAnyCheckInBetweenAreNotInARow() {
        running("i-1", "i-2");
        check(0, "i-1");
        check(1, "i-1");
        check(60, "i-1");
        assertEquals(Optional.of(new Failure(minute(0), 1)), checks.failure("i-1"));
    }

    /** Floci was restarted while Docker captured the instance, however long the capture still takes. */
    @Test
    void anInstanceThatNoCheckSawRunningPassesUntilOneDoes() {
        running("i-1", "i-2");
        check(0);
        Ec2InstanceStatusChecks restarted = new Ec2InstanceStatusChecks();
        Ec2StatusCheckPublisher publisher = new Ec2StatusCheckPublisher(ec2, restarted, docker, cloudWatch, config);
        listed(Map.of("i-1", "paused", "i-2", "running"));
        for (int minute = 1; minute < 6; minute++) {
            publisher.publish(minute(minute));
            assertEquals(Optional.empty(), restarted.failure("i-1"));
            assertTrue(restarted.isCaptured("container-of-i-1"));
        }
        listed(Map.of("i-1", "running", "i-2", "running"));
        publisher.publish(minute(6));
        assertFalse(restarted.isCaptured("container-of-i-1"));
        listed(Map.of("i-1", "paused", "i-2", "running"));
        publisher.publish(minute(7));
        assertEquals(Optional.of(new Failure(minute(7), 1)), restarted.failure("i-1"));
        assertFalse(restarted.isCaptured("container-of-i-1"));
    }

    /** Neither an instance whose container restarts or ended nor one that never had any hangs. */
    @ParameterizedTest
    @ValueSource(strings = {"restarting", "exited", "created", "removing", "dead"})
    void onlyAPausedContainerIsAFailure(String state) {
        running("i-1", "i-2");
        RunningInstance withoutContainer = new RunningInstance(ACCOUNT, REGION, "i-node", null);
        List<RunningInstance> all = Stream.concat(ec2.runningInstances().stream(), Stream.of(withoutContainer)).toList();
        when(ec2.runningInstances()).thenReturn(all);
        listed(Map.of("i-1", state, "i-2", "running"));
        for (int minute = 0; minute < 4; minute++) {
            publisher().publish(minute(minute));
        }
        assertEquals(Optional.empty(), checks.failure("i-1"));
        assertEquals(Optional.empty(), checks.failure("i-node"));
    }

    /** Docker, or Floci itself, may have stood still since: the count waits for a check that sees the instance fail. */
    @Test
    void failuresCountOnlyUntilTheNextCheckIsOverdue() {
        running("i-1", "i-2");
        assertEquals(0, checks.failedInARow("i-1", minute(0)));
        check(0, "i-1");
        check(1, "i-1");
        check(2, "i-1");
        assertEquals(3, checks.failedInARow("i-1", minute(3)));
        when(listing.exec()).thenThrow(new IllegalStateException("timed out"));
        publisher().publish(minute(3));

        assertEquals(0, checks.failedInARow("i-1", minute(4)));

        check(60, "i-1");
        assertEquals(1, checks.failedInARow("i-1", minute(60)));
    }

    @Test
    void anInstanceThatIsStoppedLosesItsFailures() {
        running("i-1");
        check(0, "i-1");
        running();
        publisher().publish(minute(1));
        assertEquals(Optional.empty(), checks.failure("i-1"));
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

    /** The running instances, whose containers an earlier check saw running. */
    private void running(String... instanceIds) {
        List<RunningInstance> running = Stream.of(instanceIds)
                .map(id -> new RunningInstance(ACCOUNT, REGION, id, "container-of-" + id)).toList();
        when(ec2.runningInstances()).thenReturn(running);
        checks.captured(Set.of(), running.stream().map(RunningInstance::containerId).collect(Collectors.toSet()));
    }

    /** The check of {@code minute}, which finds the containers of {@code paused} paused and all others running. */
    private void check(int minute, String... paused) {
        Set<String> ids = Set.of(paused);
        listed(ec2.runningInstances().stream().filter(one -> one.containerId() != null).collect(Collectors.toMap(
                RunningInstance::instanceId, one -> ids.contains(one.instanceId()) ? "paused" : "running")));
        publisher().publish(minute(minute));
    }

    private void listed(Map<String, String> stateByInstance) {
        List<Container> containers = containers(stateByInstance);
        doReturn(containers).when(listing).exec();
    }

    private static List<Container> containers(Map<String, String> stateByInstance) {
        return stateByInstance.entrySet().stream().map(one -> {
            Container container = mock(Container.class);
            when(container.getId()).thenReturn("container-of-" + one.getKey());
            when(container.getState()).thenReturn(one.getValue());
            return container;
        }).toList();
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
