package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsTask;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * The ECS task metadata endpoint, version 2, for the tasks with the network mode {@code awsvpc}. Its paths name no
 * container: the address a request comes from tells the task. So it is served at {@code 169.254.170.2} alone, where
 * Floci's proxy says who asks ({@code EcsTaskRoleCredentialsServer}), and not on Floci's own port as the later versions
 * are. No variable points at it, since programs that read it have the address written in.
 *
 * <p>Each document is the version 3 one of {@link EcsTaskMetadataV3Controller}. A request that belongs to no task, or
 * asks for a container of another task, gets the 400 the ECS agent gives it.
 */
@ApplicationScoped
public class EcsTaskMetadataV2 {

    private final EcsService service;
    private final EcsContainerManager containerManager;
    private final EcsTaskMetadataV3Controller v3;

    @Inject
    public EcsTaskMetadataV2(EcsService service, EcsContainerManager containerManager,
                             EcsTaskMetadataV3Controller v3) {
        this.service = service;
        this.containerManager = containerManager;
        this.v3 = v3;
    }

    /** The document of the task at {@code client}, the address a request came from. */
    public Response task(String client) {
        return ofTask(client, v3::task);
    }

    public Response taskWithTags(String client) {
        return ofTask(client, v3::taskWithTags);
    }

    public Response taskStats(String client) {
        return ofTask(client, v3::taskStats);
    }

    /** The document of a container of the task at {@code client}, by its Docker id. */
    public Response container(String client, String dockerId) {
        return ofContainer(client, dockerId, v3::container,
                "Unable to generate metadata for container '" + dockerId + "'");
    }

    public Response containerStats(String client, String dockerId) {
        return ofContainer(client, dockerId, v3::containerStats, "Unable to get container stats for: " + dockerId);
    }

    private Response ofTask(String client, Function<String, Response> document) {
        return taskAt(client).flatMap(this::metadataId).map(document).orElseGet(() -> unknown(client));
    }

    private Response ofContainer(String client, String dockerId, Function<String, Response> document,
                                 String unknownContainer) {
        Optional<EcsTask> task = taskAt(client);
        if (task.isEmpty()) {
            return unknown(client);
        }
        return containers(task.get()).stream().filter(container -> dockerId.equals(container.getDockerId()))
                .map(Container::getMetadataId).filter(Objects::nonNull).findFirst()
                .map(document).orElseGet(() -> refused(unknownContainer));
    }

    private Optional<EcsTask> taskAt(String client) {
        return service.awsvpcTaskOf(containerManager.tasksAt(client));
    }

    /**
     * The metadata id of one of the task's containers. A container asks as soon as it runs, which can be before the
     * launch has listed it: then it is the id of the launch's first container, which version 3 waits for.
     */
    private Optional<String> metadataId(EcsTask task) {
        // Read before the containers: a launch that ends in between has listed them.
        Optional<String> launching = containerManager.firstMetadataIdOfLaunch(task.getTaskArn());
        return containers(task).stream().map(Container::getMetadataId).filter(Objects::nonNull).findFirst()
                .or(() -> launching);
    }

    private static List<Container> containers(EcsTask task) {
        return task.getContainers() == null ? List.of() : task.getContainers();
    }

    private static Response unknown(String client) {
        return refused("Unable to get task arn from request: unable to associate '" + client + "' with task");
    }

    private static Response refused(String why) {
        return Response.status(Response.Status.BAD_REQUEST).entity(why).build();
    }
}
