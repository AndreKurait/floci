package io.floci.aws.services.ecs;

import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Version 3 of the task metadata endpoint: the version 4 documents cut down to the members AWS
 * documents for version 3, which a client such as aws-for-fluent-bit's cloudwatch output reads.
 */
class EcsTaskMetadataV3ControllerTest {

    private static final String ID = "9e2b1f0c4d5e4a1b8c7d6e5f4a3b2c1d";
    private static final String CLUSTER = "arn:aws:ecs:us-east-1:000000000000:cluster/metadata-cluster";
    private static final String TASK_ARN = "arn:aws:ecs:us-east-1:000000000000:task/metadata-cluster/abc123";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private EcsTaskMetadataController v4;
    private EcsTaskMetadataV3Controller controller;

    @BeforeEach
    void setUp() {
        v4 = mock(EcsTaskMetadataController.class);
        controller = new EcsTaskMetadataV3Controller(v4);
    }

    @Test
    void taskKeepsTheVersion3MembersAndDropsVersion4Ones() throws Exception {
        ObjectNode v4Task = v4Task();
        when(v4.task(ID)).thenReturn(Response.ok(v4Task).build());

        Response response = controller.task(ID);

        assertEquals(200, response.getStatus());
        JsonNode task = (JsonNode) response.getEntity();
        assertEquals(CLUSTER, task.get("Cluster").asString());
        assertEquals(TASK_ARN, task.get("TaskARN").asString());
        assertEquals("metadata-family", task.get("Family").asString());
        assertEquals("3", task.get("Revision").asString());
        assertEquals("us-east-1a", task.get("AvailabilityZone").asString());
        assertEquals(List.of("Cluster", "TaskARN", "Family", "Revision", "DesiredStatus", "KnownStatus",
                "AvailabilityZone", "Containers"), List.copyOf(task.propertyNames()));
        for (String v4Only : List.of("AvailabilityZoneID", "ClockDrift", "EphemeralStorageMetrics",
                "FaultInjectionEnabled", "Group", "LaunchType", "ServiceName", "VPCID")) {
            assertFalse(task.has(v4Only), v4Only + " is a version 4 member");
        }
        JsonNode container = task.get("Containers").get(0);
        assertEquals(List.of("DockerId", "Name", "Image", "Labels", "Type", "Networks"),
                List.copyOf(container.propertyNames()));
        assertEquals(List.of("NetworkMode", "IPv4Addresses"),
                List.copyOf(container.get("Networks").get(0).propertyNames()));
        assertTrue(v4Task.has("LaunchType") && v4Task.get("Containers").get(0).has("ContainerARN"),
                "the version 4 document itself is left as it was");
    }

    @Test
    void containerKeepsTheVersion3Members() {
        when(v4.container(ID)).thenReturn(Response.ok(v4Container()).build());

        JsonNode container = (JsonNode) controller.container(ID).getEntity();

        assertEquals("app", container.get("Name").asString());
        assertEquals(List.of("DockerId", "Name", "Image", "Labels", "Type", "Networks"),
                List.copyOf(container.propertyNames()));
    }

    @Test
    void anUnknownIdIsTheVersion4NotFound() {
        Response notFound = Response.status(404).entity(mapper.createObjectNode().put("error", "nope")).build();
        when(v4.task("missing")).thenReturn(notFound);
        when(v4.container("missing")).thenReturn(notFound);

        assertSame(notFound, controller.task("missing"));
        assertSame(notFound, controller.container("missing"));
    }

    @Test
    void statsLeaveOutTheVersion4NetworkRates() {
        ObjectNode sample = mapper.createObjectNode();
        sample.put("read", "2026-01-01T00:00:00Z");
        sample.putObject("network_rate_stats").put("rx_bytes_per_sec", 1.0);
        when(v4.containerStats(ID)).thenReturn(Response.ok(sample.deepCopy()).build());
        ObjectNode taskStats = mapper.createObjectNode();
        taskStats.set("docker-1", sample.deepCopy());
        when(v4.taskStats(ID)).thenReturn(Response.ok(taskStats).build());

        JsonNode container = (JsonNode) controller.containerStats(ID).getEntity();
        JsonNode task = (JsonNode) controller.taskStats(ID).getEntity();

        assertEquals(List.of("read"), List.copyOf(container.propertyNames()));
        assertEquals(List.of("read"), List.copyOf(task.get("docker-1").propertyNames()));
    }

    private ObjectNode v4Task() {
        ObjectNode task = mapper.createObjectNode();
        task.put("Cluster", CLUSTER);
        task.put("TaskARN", TASK_ARN);
        task.put("Family", "metadata-family");
        task.put("Revision", "3");
        task.put("DesiredStatus", "RUNNING");
        task.put("KnownStatus", "RUNNING");
        task.put("AvailabilityZone", "us-east-1a");
        task.put("ServiceName", "web");
        task.put("LaunchType", "FARGATE");
        task.putArray("Containers").add(v4Container());
        task.putObject("ClockDrift").put("ClockSynchronizationStatus", "SYNCHRONIZED");
        task.putObject("EphemeralStorageMetrics").put("Utilized", 0);
        task.put("AvailabilityZoneID", "use1-az1");
        task.put("FaultInjectionEnabled", false);
        task.put("Group", "family:metadata-family");
        return task;
    }

    private ObjectNode v4Container() {
        ObjectNode container = mapper.createObjectNode();
        container.put("DockerId", "docker-1");
        container.put("Name", "app");
        container.put("Image", "busybox");
        container.putObject("Labels").put("com.amazonaws.ecs.cluster", CLUSTER);
        container.put("Type", "NORMAL");
        container.put("ContainerARN", "arn:aws:ecs:us-east-1:000000000000:container/metadata-cluster/abc123/c1");
        container.put("LogDriver", "awslogs");
        container.put("Snapshotter", "overlayfs");
        ObjectNode network = container.putArray("Networks").addObject();
        network.put("NetworkMode", "awsvpc");
        network.putArray("IPv4Addresses").add("10.0.1.10");
        network.put("MACAddress", "0a:00:00:00:00:01");
        network.put("IPv4SubnetCIDRBlock", "10.0.1.0/24");
        return container;
    }
}
