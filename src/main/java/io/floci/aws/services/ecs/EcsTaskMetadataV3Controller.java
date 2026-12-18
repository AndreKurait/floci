package io.floci.aws.services.ecs;

import io.floci.aws.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The ECS task metadata endpoint, version 3, which {@code ECS_CONTAINER_METADATA_URI} points at.
 *
 * <p>Version 4 extends version 3 with members of its own, so each document here is the version 4
 * document of {@link EcsTaskMetadataController} cut down to the members AWS documents for version 3:
 * no {@code LaunchType}, {@code ServiceName}, {@code VPCID}, {@code ClockDrift} or
 * {@code EphemeralStorageMetrics} on the task (a Fargate task's version 3 document has no clock drift;
 * its version 4 one does), no {@code ContainerARN}, log configuration or {@code Snapshotter} on a container, only
 * {@code NetworkMode} and the addresses in a network, and no {@code network_rate_stats} in the stats,
 * which the version 4 agent computes. Clients that still read version 3, such as the
 * aws-for-fluent-bit {@code cloudwatch} output, take the cluster and task ARN from {@code /task}.
 */
@Path("/v3")
@ApplicationScoped
public class EcsTaskMetadataV3Controller {

    static final List<String> TASK_MEMBERS = List.of("Cluster", "TaskARN", "Family", "Revision", "DesiredStatus",
            "KnownStatus", "Limits", "PullStartedAt", "PullStoppedAt", "ExecutionStoppedAt", "AvailabilityZone",
            "Containers", "TaskTags", "ContainerInstanceTags", "Errors");
    static final List<String> CONTAINER_MEMBERS = List.of("DockerId", "Name", "DockerName", "Image", "ImageID",
            "Ports", "Labels", "DesiredStatus", "KnownStatus", "ExitCode", "Limits", "CreatedAt", "StartedAt",
            "FinishedAt", "Type", "Health", "Networks");
    static final List<String> NETWORK_MEMBERS = List.of("NetworkMode", "IPv4Addresses", "IPv6Addresses");
    private static final String NETWORK_RATE_STATS = "network_rate_stats";

    private final EcsTaskMetadataController v4;

    @Inject
    public EcsTaskMetadataV3Controller(EcsTaskMetadataController v4) {
        this.v4 = v4;
    }

    @GET
    @Path("/{id}")
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response container(@PathParam("id") String id) {
        return project(v4.container(id), EcsTaskMetadataV3Controller::container);
    }

    @GET
    @Path("/{id}/task")
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response task(@PathParam("id") String id) {
        return project(v4.task(id), EcsTaskMetadataV3Controller::task);
    }

    /** As in version 4, the container agent's path: an EC2 task's, and a 404 for a Fargate one. */
    @GET
    @Path("/{id}/taskWithTags")
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response taskWithTags(@PathParam("id") String id) {
        return project(v4.taskWithTags(id), EcsTaskMetadataV3Controller::task);
    }

    @GET
    @Path("/{id}/stats")
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response containerStats(@PathParam("id") String id) {
        return project(v4.containerStats(id), EcsTaskMetadataV3Controller::stats);
    }

    @GET
    @Path("/{id}/task/stats")
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response taskStats(@PathParam("id") String id) {
        return project(v4.taskStats(id), node -> {
            node.properties().forEach(entry -> {
                if (entry.getValue() instanceof ObjectNode sample) {
                    stats(sample);
                }
            });
            return node;
        });
    }

    /** A successful version 4 answer cut down to version 3; an error, such as a 404, is passed on unchanged. */
    private static Response project(Response v4Response, UnaryOperator<ObjectNode> projection) {
        if (v4Response.getStatus() != Response.Status.OK.getStatusCode()
                || !(v4Response.getEntity() instanceof ObjectNode document)) {
            return v4Response;
        }
        return Response.ok(projection.apply(document.deepCopy())).build();
    }

    static ObjectNode task(ObjectNode task) {
        task.retain(TASK_MEMBERS);
        if (task.get("Containers") != null) {
            for (JsonNode container : task.get("Containers")) {
                if (container instanceof ObjectNode node) {
                    container(node);
                }
            }
        }
        return task;
    }

    static ObjectNode container(ObjectNode container) {
        container.retain(CONTAINER_MEMBERS);
        if (container.get("Networks") != null) {
            for (JsonNode network : container.get("Networks")) {
                if (network instanceof ObjectNode node) {
                    node.retain(NETWORK_MEMBERS);
                }
            }
        }
        return container;
    }

    static ObjectNode stats(ObjectNode stats) {
        stats.remove(NETWORK_RATE_STATS);
        return stats;
    }
}
