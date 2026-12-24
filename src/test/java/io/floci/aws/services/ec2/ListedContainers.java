package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A mocked Docker that, asked for some containers by their ids, lists those that run by its own inspections. */
public final class ListedContainers {

    private ListedContainers() {
    }

    public static DockerClient of(DockerClient docker) {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_DEEP_STUBS);
        doReturn(list).when(docker).listContainersCmd();
        when(list.withIdFilter(any())).thenAnswer(call -> {
            Collection<String> ids = call.getArgument(0);
            ListContainersCmd some = mock(ListContainersCmd.class);
            when(some.exec()).thenAnswer(ignored -> running(docker, ids));
            return some;
        });
        return docker;
    }

    private static List<Container> running(DockerClient docker, Collection<String> ids) {
        List<Container> running = new ArrayList<>();
        for (String id : ids) {
            InspectContainerResponse inspection;
            try {
                inspection = docker.inspectContainerCmd(id).exec();
            } catch (NotFoundException gone) {
                continue;
            }
            if (inspection.getState() != null && Boolean.FALSE.equals(inspection.getState().getRunning())) {
                continue;
            }
            Map<String, ContainerNetwork> networks = inspection.getNetworkSettings().getNetworks();
            Container container = mock(Container.class, RETURNS_DEEP_STUBS);
            when(container.getId()).thenReturn(id);
            when(container.getNetworkSettings().getNetworks()).thenReturn(networks);
            running.add(container);
        }
        return running;
    }
}
