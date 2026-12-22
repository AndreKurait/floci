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
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EksTestNodeTest {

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
}
