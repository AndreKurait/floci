package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.stubbing.OngoingStubbing;
import org.mockito.stubbing.Stubber;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DockerRemovalTest {
    private static final Duration LIMIT = Duration.ofMillis(300);
    private static final Duration PAUSE = Duration.ofMillis(5);

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final InspectContainerResponse present = mock(InspectContainerResponse.class);
    private final NotFoundException gone = new NotFoundException("no such container");
    private final RuntimeException timedOut = new RuntimeException(new SocketTimeoutException("Read timed out"));

    private void remove(String id, Throwable first, Throwable... then) {
        RemoveContainerCmd command = removal(id);
        Stubber stub = first == null ? doNothing() : doThrow(first);
        for (Throwable next : then) {
            stub = next == null ? stub.doNothing() : stub.doThrow(next);
        }
        stub.when(command).exec();
    }

    private RemoveContainerCmd removal(String id) {
        return docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true);
    }

    private InspectContainerResponse inspection(String id) {
        return docker.inspectContainerCmd(id).exec();
    }

    private void inspect(String id, boolean... existsThenGone) {
        OngoingStubbing<InspectContainerResponse> stub = when(inspection(id));
        for (boolean exists : existsThenGone) {
            stub = exists ? stub.thenReturn(present) : stub.thenThrow(gone);
        }
    }

    private void removeAndAwaitGone(String id) {
        DockerRemoval.removeAndAwaitGone(docker, id, LIMIT, PAUSE);
    }

    @Test
    void aRemovedContainerThatDockerNoLongerKnowsIsDoneAfterOneRemoval() {
        remove("c1", null);
        inspect("c1", false);

        removeAndAwaitGone("c1");

        verify(docker.removeContainerCmd("c1").withForce(true).withRemoveVolumes(true), times(1)).exec();
    }

    @Test
    void aRemovalOfAnUnknownContainerIsDoneAtOnce() {
        remove("c1", gone);

        removeAndAwaitGone("c1");

        verify(docker, never()).inspectContainerCmd("c1");
    }

    @Test
    void aRemovalThatTimedOutIsDoneWhenTheDaemonFinishedIt() {
        remove("c1", timedOut);
        inspect("c1", false);

        removeAndAwaitGone("c1");

        verify(docker.removeContainerCmd("c1").withForce(true).withRemoveVolumes(true), times(1)).exec();
    }

    @Test
    void aRemovalThatTimedOutIsAskedAgainWhileTheContainerIsStillThere() {
        remove("c1", timedOut, timedOut, null);
        inspect("c1", true, true, false);

        removeAndAwaitGone("c1");

        verify(docker.removeContainerCmd("c1").withForce(true).withRemoveVolumes(true), times(3)).exec();
    }

    @Test
    void aRemovalAlreadyInProgressIsWaitedOutUntilTheContainerIsGone() {
        remove("c1", new ConflictException("removal of container c1 is already in progress"));
        inspect("c1", true, true, false);

        removeAndAwaitGone("c1");

        verify(docker.removeContainerCmd("c1").withForce(true).withRemoveVolumes(true), times(3)).exec();
    }

    @Test
    void aRemovedContainerStillListedIsWaitedForUntilDockerForgetsIt() {
        remove("c1", null);
        inspect("c1", true, true, false);

        removeAndAwaitGone("c1");

        verify(docker.inspectContainerCmd("c1"), times(3)).exec();
    }

    @Test
    void aContainerThatStaysNamesItAndTheLastFailureWithinTheLimit() {
        remove("c1", timedOut);
        inspect("c1", true);
        long start = System.nanoTime();

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> removeAndAwaitGone("c1"));

        assertTrue(failure.getMessage().contains("c1"), failure.getMessage());
        assertSame(timedOut, failure.getCause());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0);
    }

    @Test
    void theCleanupRemovesTheLastCreatedFirstAndKeepsGoingAfterAFailure() {
        remove("a", null);
        inspect("a", false);
        remove("b", timedOut);
        inspect("b", true);
        remove("c", null);
        inspect("c", false);
        List<String> created = new ArrayList<>(List.of("a", "b"));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            try (DockerRemoval.Cleanup cleanup = DockerRemoval.ofContainers(docker, created, LIMIT, PAUSE)) {
                created.add("c");
            }
        });

        assertTrue(failure.getMessage().contains("b"), failure.getMessage());
        InOrder order = inOrder(docker);
        order.verify(docker).removeContainerCmd("c");
        order.verify(docker, atLeastOnce()).removeContainerCmd("b");
        order.verify(docker).removeContainerCmd("a");
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void aFailureOfTheCleanupIsSuppressedUnderTheFailureOfTheTest() {
        remove("a", timedOut);
        inspect("a", true);
        List<String> created = new ArrayList<>(List.of("a"));

        IllegalStateException testFailure = assertThrows(IllegalStateException.class, () -> {
            try (DockerRemoval.Cleanup cleanup = DockerRemoval.ofContainers(docker, created, LIMIT, PAUSE)) {
                throw new IllegalStateException("the listener forwarded too early");
            }
        });

        assertEquals("the listener forwarded too early", testFailure.getMessage());
        assertEquals(1, testFailure.getSuppressed().length);
        assertTrue(testFailure.getSuppressed()[0].getMessage().contains("a"));
    }
}
