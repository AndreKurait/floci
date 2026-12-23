package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.services.eks.EksClusterManager;
import io.floci.aws.services.eks.EksNodeLogTail;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksTestNodeTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POLL = Duration.ofMillis(20);

    private final DockerClient docker = mock(DockerClient.class);
    private final EksClusterManager manager = mock(EksClusterManager.class);
    private final Cluster cluster = EksTestNode.cluster("000000000000", "probe");

    /** A node whose container stays down fails the wait with its exit code and filtered lines, long before the timeout. */
    @Test
    void aNodeThatStaysDownFailsTheWaitAtOnceWithItsExitCodeAndFilteredLastLines() {
        cluster.setContainerId("cid-1");
        stateOf("cid-1", false, 255L);
        logsOf("cid-1", "Starting k3s\nUsing join token K10abc123::server:s3cr3t\nfatal: apiserver exited");
        long started = System.nanoTime();

        AssertionFailedError failure = assertThrows(AssertionFailedError.class,
                () -> EksTestNode.of(docker, manager, cluster).awaitApiServer(Duration.ofSeconds(60), Duration.ZERO));

        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0,
                "the wait must not run out its timeout");
        String message = failure.getMessage();
        assertTrue(message.contains("cid-1") && message.contains("status exited, exit code 255"), message);
        assertTrue(message.contains("Starting k3s\n" + EksNodeLogTail.WITHHELD + "\nfatal: apiserver exited"), message);
        assertFalse(message.contains("s3cr3t"), message);
    }

    /** A container down for less than the grace, as Floci starts a recorded cluster's node again, isn't a failure. */
    @Test
    void aNodeDownForLessThanTheGraceKeepsTheWaitGoing() {
        cluster.setContainerId("cid-1");
        AtomicInteger polls = new AtomicInteger();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("cid-1")).thenReturn(inspect);
        when(inspect.exec()).thenAnswer(ignored -> state(polls.incrementAndGet() > 1, 0L));
        when(manager.isReady(cluster)).thenAnswer(ignored -> polls.get() > 2);

        EksTestNode.of(docker, manager, cluster).awaitApiServer(Duration.ofSeconds(30), Duration.ofSeconds(10));

        assertTrue(polls.get() > 2);
    }

    /** k3s quits by itself early in its start: the node is made again, its exit code and lines logged, and the wait goes on. */
    @Test
    void aNodeThatExitsBeforeItsApiServerWasReadyIsStartedAgainAndTheWaitSucceeds() {
        cluster.setContainerId("cid-1");
        stateOf("cid-1", false, 0L);
        stateOf("cid-2", true, 0L);
        logsOf("cid-1", "Starting k3s\nfatal: cloud-controller-manager exited");
        when(manager.restartExitedNode(any(), any())).thenAnswer(ignored -> {
            cluster.setContainerId("cid-2");
            return EksClusterManager.NodeExitOutcome.RECREATED;
        });
        when(manager.isReady(cluster)).thenAnswer(ignored -> "cid-2".equals(cluster.getContainerId()));

        List<String> logged = logged(() -> EksTestNode.started(docker, manager, cluster)
                .awaitApiServer(TIMEOUT, Duration.ZERO, POLL));

        verify(manager, times(1)).restartExitedNode(any(), any());
        verify(manager).restartExitedNode(new EksClusterManager.NodeExit(cluster, "cid-1", 0), cluster);
        assertTrue(logged.stream().anyMatch(line -> line.contains("cid-1") && line.contains("exited")
                && line.contains("fatal: cloud-controller-manager exited")), logged.toString());
    }

    /** A node that keeps exiting is started again twice at most, then fails the wait with its last lines. */
    @Test
    void aNodeThatKeepsExitingIsStartedAgainTwiceAndThenFailsTheWaitWithItsLastLines() {
        cluster.setContainerId("cid-1");
        for (String id : List.of("cid-1", "cid-2", "cid-3")) {
            stateOf(id, false, 1L);
            logsOf(id, "Starting k3s\nfatal: " + id + " exited");
        }
        AtomicInteger made = new AtomicInteger(1);
        when(manager.restartExitedNode(any(), any())).thenAnswer(ignored -> {
            cluster.setContainerId("cid-" + made.incrementAndGet());
            return EksClusterManager.NodeExitOutcome.RECREATED;
        });

        AssertionFailedError failure = assertThrows(AssertionFailedError.class,
                () -> EksTestNode.started(docker, manager, cluster).awaitApiServer(TIMEOUT, Duration.ZERO, POLL));

        verify(manager, times(2)).restartExitedNode(any(), any());
        String message = failure.getMessage();
        assertTrue(message.contains("cid-3") && message.contains("status exited, exit code 1"), message);
        assertTrue(message.contains("fatal: cid-3 exited"), message);
    }

    /** A node left stopped by the restart fails the wait with its last lines, without further restarts. */
    @Test
    void aNodeThatTheRestartLeavesStoppedFailsTheWaitWithItsLastLines() {
        cluster.setContainerId("cid-1");
        stateOf("cid-1", false, 2L);
        logsOf("cid-1", "Starting k3s\nfatal: apiserver exited");
        when(manager.restartExitedNode(any(), any())).thenReturn(EksClusterManager.NodeExitOutcome.LEFT_STOPPED);

        AssertionFailedError failure = assertThrows(AssertionFailedError.class,
                () -> EksTestNode.started(docker, manager, cluster).awaitApiServer(TIMEOUT, Duration.ZERO, POLL));

        verify(manager, times(1)).restartExitedNode(any(), any());
        assertTrue(failure.getMessage().contains("exit code 2")
                && failure.getMessage().contains("fatal: apiserver exited"), failure.getMessage());
    }

    /** An exit after the API server answered is a failure of the test's cluster, not a start to be tried again. */
    @Test
    void aNodeThatExitsAfterItsApiServerWasReadyIsNotStartedAgainAndFailsTheWait() {
        cluster.setContainerId("cid-1");
        AtomicBoolean exited = new AtomicBoolean();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("cid-1")).thenReturn(inspect);
        when(inspect.exec()).thenAnswer(ignored -> state(!exited.get(), 137L));
        logsOf("cid-1", "Starting k3s\nfatal: killed");
        AtomicBoolean answers = new AtomicBoolean(true);
        when(manager.isReady(cluster)).thenAnswer(ignored -> answers.get());
        EksTestNode node = EksTestNode.started(docker, manager, cluster);
        node.awaitApiServer(TIMEOUT, Duration.ZERO, POLL);
        exited.set(true);
        answers.set(false);
        long started = System.nanoTime();

        AssertionFailedError failure = assertThrows(AssertionFailedError.class,
                () -> node.awaitApiServer(TIMEOUT, Duration.ZERO, POLL));

        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0,
                "the wait must not run out its timeout");
        verify(manager, never()).restartExitedNode(any(), any());
        assertTrue(failure.getMessage().contains("exit code 137"), failure.getMessage());
    }

    /** A node that was started some other way is started again by that way, never by the test. */
    @Test
    void aNodeOfAClusterStartedSomeOtherWayIsNeverStartedAgain() {
        cluster.setContainerId("cid-1");
        stateOf("cid-1", false, 0L);
        logsOf("cid-1", "Starting k3s\nfatal: apiserver exited");

        assertThrows(AssertionFailedError.class,
                () -> EksTestNode.of(docker, manager, cluster).awaitApiServer(TIMEOUT, Duration.ZERO, POLL));

        verify(manager, never()).restartExitedNode(any(), any());
    }

    /** As EksService records a cluster being created: a node never ready is then made again on fresh data. */
    @Test
    void startRecordsAClusterWithoutStatusAsBeingCreatedBeforeItsNodeStarts() {
        AtomicReference<ClusterStatus> statusWhenTheNodeStarts = new AtomicReference<>();
        doAnswer(ignored -> {
            statusWhenTheNodeStarts.set(cluster.getStatus());
            throw new IllegalStateException("stop after the start");
        }).when(manager).startCluster(cluster);

        assertThrows(IllegalStateException.class, () -> EksTestNode.start(docker, manager, cluster, TIMEOUT));

        assertEquals(ClusterStatus.CREATING, statusWhenTheNodeStarts.get());
    }

    @Test
    void startKeepsTheStatusAClusterAlreadyHas() {
        cluster.setStatus(ClusterStatus.ACTIVE);
        doAnswer(ignored -> {
            throw new IllegalStateException("stop after the start");
        }).when(manager).startCluster(cluster);

        assertThrows(IllegalStateException.class, () -> EksTestNode.start(docker, manager, cluster, TIMEOUT));

        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
    }

    private void stateOf(String containerId, boolean running, long exitCode) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd(containerId)).thenReturn(inspect);
        InspectContainerResponse response = state(running, exitCode);
        when(inspect.exec()).thenReturn(response);
    }

    private static InspectContainerResponse state(boolean running, long exitCode) {
        InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(response.getState().getRunning()).thenReturn(running);
        when(response.getState().getStatus()).thenReturn(running ? "running" : "exited");
        when(response.getState().getExitCodeLong()).thenReturn(exitCode);
        return response;
    }

    private void logsOf(String containerId, String output) {
        LogContainerCmd logs = mock(LogContainerCmd.class, RETURNS_SELF);
        when(docker.logContainerCmd(containerId)).thenReturn(logs);
        when(logs.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> reader = invocation.getArgument(0);
            reader.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            reader.onComplete();
            return reader;
        });
    }

    private static List<String> logged(Runnable action) {
        List<String> lines = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(EksTestNode.class.getName());
        Level level = logger.getLevel();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getMessage() + " " + Arrays.toString(record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            action.run();
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(level);
        }
        return lines;
    }
}
