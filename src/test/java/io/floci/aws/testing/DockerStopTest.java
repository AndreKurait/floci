package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.Container;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class DockerStopTest {

    @Test
    void aStoppedContainerThatDockerStillListsAsRunningIsWaitedFor() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ListContainersCmd list = docker.listContainersCmd().withIdFilter(List.of("c1"));
        when(list.exec()).thenReturn(List.of(mock(Container.class)), List.of(mock(Container.class)), List.of());

        DockerStop.stopAndAwaitListed(docker, "c1");

        InOrder order = inOrder(docker.stopContainerCmd("c1").withTimeout(0), list);
        order.verify(docker.stopContainerCmd("c1").withTimeout(0)).exec();
        order.verify(list, times(3)).exec();
    }
}
