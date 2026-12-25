package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TimedExecTest {

    private static final String CONTAINER_ID = "container-1";
    private static final String EXEC_ID = "exec-1";
    private static final String[] CMD = {"sh", "-c", "true"};

    private DockerClient dockerClient;
    private ExecStartCmd execStartCmd;
    private InspectExecResponse inspectResponse;

    @BeforeEach
    void setUp() {
        dockerClient = mock(DockerClient.class);
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn(EXEC_ID);
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd(CONTAINER_ID)).thenReturn(createCmd);

        execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd(EXEC_ID)).thenReturn(execStartCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd(EXEC_ID)).thenReturn(inspectCmd);
    }

    @Test
    void theCreatedExecIdIsHandedOutBeforeTheExecStarts() {
        completeWith(List.of());
        List<String> seen = new ArrayList<>();
        when(dockerClient.execStartCmd(EXEC_ID)).thenAnswer(call -> {
            assertEquals(List.of(EXEC_ID), seen, "The id must be known before the command can run");
            return execStartCmd;
        });

        TimedExec.run(dockerClient, CONTAINER_ID, CMD, List.of("FLOCI_EXEC_TEST=value"), Duration.ofSeconds(5),
                OutputStream.nullOutputStream(), OutputStream.nullOutputStream(), seen::add);

        assertEquals(List.of(EXEC_ID), seen);
        verify(dockerClient.execCreateCmd(CONTAINER_ID)).withEnv(List.of("FLOCI_EXEC_TEST=value"));
    }

    @Test
    void isRunningReadsTheExecStateAndTreatsAnUnknownExecAsEnded() {
        when(inspectResponse.isRunning()).thenReturn(true, false, null);
        assertTrue(TimedExec.isRunning(dockerClient, EXEC_ID));
        assertFalse(TimedExec.isRunning(dockerClient, EXEC_ID));
        assertFalse(TimedExec.isRunning(dockerClient, EXEC_ID));

        when(dockerClient.inspectExecCmd("gone")).thenThrow(
                new NotFoundException("No such exec instance"));
        assertFalse(TimedExec.isRunning(dockerClient, "gone"));

        RuntimeException unreachable = new RuntimeException("docker unreachable");
        when(dockerClient.inspectExecCmd("unknown")).thenThrow(unreachable);
        assertSame(unreachable, assertThrows(RuntimeException.class,
                () -> TimedExec.isRunning(dockerClient, "unknown")));
    }

    @Test
    void subsecondTimeoutClosesAttachWithoutInspectingExit() throws IOException {
        Closeable attach = mock(Closeable.class);
        startWith(callback -> callback.onStart(attach));

        ContainerExec.Result result = TimedExec.run(dockerClient, CONTAINER_ID, CMD,
                Duration.ofNanos(1), OutputStream.nullOutputStream(), OutputStream.nullOutputStream());

        assertTrue(result.timedOut());
        assertEquals("Timed out after PT0.000000001S", result.stderr());
        verify(attach).close();
        verify(dockerClient, never()).inspectExecCmd(EXEC_ID);
    }

    @Test
    void aFinishedCommandGivesItsExitCodeAndBothStreams() {
        completeWith(List.of(frame(StreamType.STDOUT, "out"), frame(StreamType.STDERR, "err")));
        when(inspectResponse.getExitCodeLong()).thenReturn(3L, (Long) null);
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();

        ContainerExec.Result result = TimedExec.run(dockerClient, CONTAINER_ID, CMD, Duration.ofSeconds(5), stdout, stderr);

        assertEquals(new ContainerExec.Result(3, "", "", false), result);
        assertEquals("out", stdout.toString(StandardCharsets.UTF_8));
        assertEquals("err", stderr.toString(StandardCharsets.UTF_8));
        assertEquals(-1, TimedExec.run(dockerClient, CONTAINER_ID, CMD, Duration.ofSeconds(5), stdout, stderr).exitCode());
    }

    @Test
    void anInterruptIsRaisedAndTheInterruptFlagKept() throws IOException {
        Closeable attach = mock(Closeable.class);
        startWith(callback -> callback.onStart(attach));
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> TimedExec.run(dockerClient, CONTAINER_ID, CMD,
                    Duration.ofSeconds(5), OutputStream.nullOutputStream(), OutputStream.nullOutputStream()));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(attach).close();
        } finally {
            Thread.interrupted();
        }
    }

    private void completeWith(List<Frame> frames) {
        startWith(callback -> {
            frames.forEach(callback::onNext);
            callback.onComplete();
        });
    }

    private void startWith(Consumer<ResultCallback.Adapter<Frame>> behaviour) {
        when(execStartCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            behaviour.accept(callback);
            return callback;
        });
    }

    private static Frame frame(StreamType type, String payload) {
        return new Frame(type, payload.getBytes(StandardCharsets.UTF_8));
    }
}
