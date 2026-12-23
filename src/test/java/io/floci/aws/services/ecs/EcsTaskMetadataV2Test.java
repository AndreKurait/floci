package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsTask;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Version 2 of the task metadata endpoint: the client's address tells the task, and the documents are version 3's. */
class EcsTaskMetadataV2Test {

    private static final String TASK_ARN = "arn:aws:ecs:us-east-1:000000000000:task/metadata-cluster/abc123";
    private static final String CLIENT = "172.18.0.9";

    private final EcsService service = mock(EcsService.class);
    private final EcsContainerManager containerManager = mock(EcsContainerManager.class);
    private final EcsTaskMetadataV3Controller v3 = mock(EcsTaskMetadataV3Controller.class);
    private final EcsTaskMetadataV2 v2 = new EcsTaskMetadataV2(service, containerManager, v3);
    private final EcsTask task = new EcsTask();
    private final Response document = Response.ok().build();

    @BeforeEach
    void aTaskWithTwoContainersAtTheClientsAddress() {
        task.setTaskArn(TASK_ARN);
        task.setContainers(List.of(container("docker-1", "id-1"), container("docker-2", "id-2")));
        when(containerManager.tasksAt(any())).thenReturn(Set.of());
        when(containerManager.tasksAt(CLIENT)).thenReturn(Set.of(TASK_ARN));
        when(service.awsvpcTaskOf(any())).thenReturn(Optional.empty());
        when(service.awsvpcTaskOf(Set.of(TASK_ARN))).thenReturn(Optional.of(task));
    }

    private static Container container(String dockerId, String metadataId) {
        Container container = new Container();
        container.setDockerId(dockerId);
        container.setMetadataId(metadataId);
        return container;
    }

    @Test
    void theTasksDocumentsAreVersion3s() {
        when(v3.task("id-1")).thenReturn(document);
        when(v3.taskWithTags("id-1")).thenReturn(document);
        when(v3.taskStats("id-1")).thenReturn(document);

        assertSame(document, v2.task(CLIENT));
        assertSame(document, v2.taskWithTags(CLIENT));
        assertSame(document, v2.taskStats(CLIENT));
    }

    @Test
    void aContainerIsNamedByItsDockerId() {
        when(v3.container("id-2")).thenReturn(document);
        when(v3.containerStats("id-2")).thenReturn(document);

        assertSame(document, v2.container(CLIENT, "docker-2"));
        assertSame(document, v2.containerStats(CLIENT, "docker-2"));
    }

    /** The ECS agent's answers, down to their words. */
    @Test
    void aContainerOfAnotherTaskIsRefused() {
        assertRefused("Unable to generate metadata for container 'docker-3'", v2.container(CLIENT, "docker-3"));
        assertRefused("Unable to get container stats for: docker-3", v2.containerStats(CLIENT, "docker-3"));
    }

    @Test
    void anAddressOfNoTaskIsRefused() {
        String why = "Unable to get task arn from request: unable to associate '172.18.0.4' with task";

        assertRefused(why, v2.task("172.18.0.4"));
        assertRefused(why, v2.taskStats("172.18.0.4"));
        assertRefused(why, v2.container("172.18.0.4", "docker-1"));
        verify(v3, never()).container(anyString());
    }

    /** Before the launch has listed any container, version 3 waits for the first one, which may be the one that asks. */
    @Test
    void aTaskStillLaunchingIsReadThroughItsFirstContainer() {
        task.setContainers(List.of(container(null, null), container(null, null)));
        when(containerManager.firstMetadataIdOfLaunch(TASK_ARN)).thenReturn(Optional.of("id-1"));
        when(v3.task("id-1")).thenReturn(document);

        assertSame(document, v2.task(CLIENT));
    }

    private static void assertRefused(String why, Response response) {
        assertEquals(400, response.getStatus());
        assertEquals(why, response.getEntity());
    }
}
