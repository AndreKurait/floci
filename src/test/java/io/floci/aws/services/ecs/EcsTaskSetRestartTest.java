package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The task sets of a service are back after a restart, a second service over a copy of the first one's files. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsTaskSetRestartTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "cluster";
    private static final String SERVICE = "service";
    private static final String FAMILY = "app";

    @TempDir
    Path directory;

    private final List<EcsService> services = new ArrayList<>();
    private final List<StorageFactory> storages = new ArrayList<>();
    private EcsService first;

    @BeforeEach
    void setUp() {
        first = start(directory.resolve("first"));
        first.createCluster(CLUSTER, REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        container.setEssential(true);
        first.registerTaskDefinition(FAMILY, List.of(container), null, null, null, null, null, List.of(), REGION);
    }

    @AfterEach
    void stop() {
        services.forEach(EcsService::stopManagedContainers);
        storages.forEach(StorageFactory::shutdownAll);
    }

    @Test
    void theTaskSetsOfAnExternalServiceAreAsTheyWereLeft() {
        createService("EXTERNAL");
        TaskSet kept = first.createTaskSet(request("kept"), REGION);
        TaskSet other = first.createTaskSet(request("other"), REGION);
        TaskSet deleted = first.createTaskSet(request("deleted"), REGION);
        first.updateTaskSet(CLUSTER, SERVICE, kept.getId(), 50, "PERCENT", REGION);
        first.updateServicePrimaryTaskSet(CLUSTER, SERVICE, other.getId(), REGION);
        first.updateServicePrimaryTaskSet(CLUSTER, SERVICE, kept.getId(), REGION);
        first.tagResource(kept.getTaskSetArn(), Map.of("env", "test"));
        first.deleteTaskSet(CLUSTER, SERVICE, deleted.getId(), true, REGION);
        List<JsonNode> before = described(first);

        EcsService second = restart();

        assertEquals(before, described(second));
        TaskSet restored = second.describeTaskSets(CLUSTER, SERVICE, List.of(kept.getId()), REGION).getFirst();
        assertEquals("PRIMARY", restored.getStatus());
        assertEquals(1, restored.getComputedDesiredCount());
        assertEquals("kept", restored.getExternalId());
        assertEquals("green", restored.getLoadBalancers().getFirst().getTargetGroupArn());
        assertEquals(Map.of("team", "web", "env", "test"), second.storedTags(kept.getTaskSetArn()));
    }

    @Test
    void theTaskSetCodeDeployMadePrimaryRunsItsTasksAgain() {
        createService("CODE_DEPLOY");
        String blue = onlyTaskSet(first).getId();
        String green = first.createTaskSet(request("d-1"), REGION).getId();
        first.startTaskSetTasks(CLUSTER, SERVICE, green, REGION);
        first.updateServicePrimaryTaskSet(CLUSTER, SERVICE, green, REGION);
        first.deleteTaskSet(CLUSTER, SERVICE, blue, true, REGION);

        EcsService second = restart();

        assertEquals(green, onlyTaskSet(second).getId());
        assertEquals("PRIMARY", onlyTaskSet(second).getStatus());
        assertEquals(0, onlyTaskSet(second).getRunningCount());
        second.reconcile();
        assertEquals(2, onlyTaskSet(second).getRunningCount());
        assertEquals("STEADY_STATE", onlyTaskSet(second).getStabilityStatus());
    }

    /** Its tasks went with the restart, and only the deployment that had them started could start them again. */
    @Test
    void aTaskSetWhoseTasksCodeDeployStartedSaysThatItRunsNone() {
        createService("CODE_DEPLOY");
        String green = first.createTaskSet(request("d-1"), REGION).getId();
        first.startTaskSetTasks(CLUSTER, SERVICE, green, REGION);
        assertTrue(first.taskSetRunsItsTasks(CLUSTER, SERVICE, green, REGION));

        EcsService second = restart();
        second.reconcile();

        assertFalse(second.taskSetRunsItsTasks(CLUSTER, SERVICE, green, REGION));
        TaskSet restored = second.describeTaskSets(CLUSTER, SERVICE, List.of(green), REGION).getFirst();
        assertEquals(0, restored.getRunningCount());
        assertEquals("STABILIZING", restored.getStabilityStatus());
    }

    @Test
    void aCodeDeployServiceStoredWithoutTaskSetsGetsItsPrimaryOne() throws IOException {
        EcsServiceModel service = createService("CODE_DEPLOY");
        TaskSet before = onlyTaskSet(first);
        Path stored = copy("first", "stored");
        Files.delete(stored.resolve("ecs-task-sets.json"));

        EcsService second = restart("stored");

        TaskSet restored = onlyTaskSet(second);
        assertEquals(service.getDeploymentId(), restored.getId());
        assertEquals(before.getTaskSetArn(), restored.getTaskSetArn());
        assertEquals(before.getClusterArn(), restored.getClusterArn());
        assertEquals(before.getTaskDefinition(), restored.getTaskDefinition());
        assertEquals(before.getCreatedAt(), restored.getCreatedAt());
        assertEquals("PRIMARY", restored.getStatus());
        assertEquals(2, restored.getComputedDesiredCount());
        assertEquals(restored.getId(), onlyTaskSet(restart("stored")).getId());
    }

    /** The status of the task sets was stored, the service's new deployment was not. */
    @Test
    void aTaskSetTheServiceHadNotTakenOverIsNotPrimary() throws IOException {
        String blue = blueGreenService();
        String green = first.describeTaskSets(CLUSTER, SERVICE, null, REGION).getLast().getId();
        Path mixed = copy("first", "mixed");
        first.updateServicePrimaryTaskSet(CLUSTER, SERVICE, green, REGION);
        replace(mixed, "ecs-task-sets.json");

        EcsService second = restart("mixed");
        assertEquals(green, primary(second));

        assertFalse(second.settlePrimaryTaskSet(CLUSTER, SERVICE, green, REGION));
        assertEquals(blue, primary(second));
        assertEquals(blue, deployment(second));
    }

    @Test
    void aTaskSetTheServiceHadTakenOverIsPrimary() throws IOException {
        blueGreenService();
        String green = first.describeTaskSets(CLUSTER, SERVICE, null, REGION).getLast().getId();
        Path mixed = copy("first", "mixed");
        first.updateServicePrimaryTaskSet(CLUSTER, SERVICE, green, REGION);
        replace(mixed, "ecs-services.json");

        EcsService second = restart("mixed");

        assertTrue(second.settlePrimaryTaskSet(CLUSTER, SERVICE, green, REGION));
        assertEquals(green, primary(second));
        assertEquals(green, deployment(second));
    }

    /** With the original task set gone there is none to go back to. */
    @Test
    void aTaskSetThatIsLeftAlonePrimaryIsTakenOverByTheService() throws IOException {
        String blue = blueGreenService();
        String green = first.describeTaskSets(CLUSTER, SERVICE, null, REGION).getLast().getId();
        Path mixed = copy("first", "mixed");
        first.updateServicePrimaryTaskSet(CLUSTER, SERVICE, green, REGION);
        first.deleteTaskSet(CLUSTER, SERVICE, blue, true, REGION);
        replace(mixed, "ecs-task-sets.json");

        EcsService second = restart("mixed");
        assertEquals(blue, deployment(second));

        assertTrue(second.settlePrimaryTaskSet(CLUSTER, SERVICE, green, REGION));
        assertEquals(green, primary(second));
        assertEquals(green, deployment(second));
    }

    @Test
    void aTaskSetThatWasNotMadePrimaryLeavesTheOthersAsTheyAre() {
        String blue = blueGreenService();
        String green = first.describeTaskSets(CLUSTER, SERVICE, null, REGION).getLast().getId();

        EcsService second = restart();

        assertFalse(second.settlePrimaryTaskSet(CLUSTER, SERVICE, green, REGION));
        assertEquals(blue, primary(second));
    }

    @Test
    void theTaskSetsOfADeletedServiceStayDeleted() {
        createService("EXTERNAL");
        first.createTaskSet(request("gone"), REGION);
        first.deleteService(CLUSTER, SERVICE, true, REGION);

        EcsService second = restart();
        second.createService(CLUSTER, SERVICE, FAMILY, 2, LaunchType.FARGATE, List.of(), null, null, null,
                "EXTERNAL", null, REGION);

        assertEquals(List.of(), second.describeTaskSets(CLUSTER, SERVICE, null, REGION));
    }

    private EcsServiceModel createService(String controller) {
        return first.createService(CLUSTER, SERVICE, FAMILY, 2, LaunchType.FARGATE, List.of(), null, null, null,
                controller, null, REGION);
    }

    /** A service with its original task set, which is returned, and a later one that CodeDeploy started tasks for. */
    private String blueGreenService() {
        createService("CODE_DEPLOY");
        String blue = onlyTaskSet(first).getId();
        first.startTaskSetTasks(CLUSTER, SERVICE, first.createTaskSet(request("d-1"), REGION).getId(), REGION);
        return blue;
    }

    private static String primary(EcsService service) {
        List<String> primary = service.describeTaskSets(CLUSTER, SERVICE, null, REGION).stream()
                .filter(taskSet -> "PRIMARY".equals(taskSet.getStatus())).map(TaskSet::getId).toList();
        assertEquals(1, primary.size());
        return primary.getFirst();
    }

    private static String deployment(EcsService service) {
        return service.describeServices(CLUSTER, List.of(SERVICE), REGION).getFirst().getDeploymentId();
    }

    private static CreateTaskSetRequest request(String externalId) {
        EcsLoadBalancer loadBalancer = new EcsLoadBalancer();
        loadBalancer.setTargetGroupArn("green");
        loadBalancer.setContainerName("app");
        loadBalancer.setContainerPort(80);
        CreateTaskSetRequest request = new CreateTaskSetRequest();
        request.setCluster(CLUSTER);
        request.setService(SERVICE);
        request.setTaskDefinition(FAMILY);
        request.setLaunchType(LaunchType.FARGATE);
        request.setExternalId(externalId);
        request.setLoadBalancers(List.of(loadBalancer));
        request.setServiceRegistries(List.of(Map.of("registryArn", "registry", "containerPort", 80)));
        request.setTags(Map.of("team", "web"));
        return request;
    }

    private static TaskSet onlyTaskSet(EcsService service) {
        List<TaskSet> taskSets = service.describeTaskSets(CLUSTER, SERVICE, null, REGION);
        assertEquals(1, taskSets.size());
        return taskSets.getFirst();
    }

    private static List<JsonNode> described(EcsService service) {
        return service.describeTaskSets(CLUSTER, SERVICE, null, REGION).stream()
                .map(taskSet -> JacksonConfig.jsonMapper().<JsonNode>valueToTree(taskSet)).toList();
    }

    private EcsService restart() {
        return restart("first");
    }

    /** Floci started again on what is in the directory {@code from} now. */
    private EcsService restart(String from) {
        EcsService restarted = start(copy(from, "restart-" + services.size()));
        restarted.restorePersistedRuntime();
        return restarted;
    }

    private Path copy(String from, String to) {
        Path copy = directory.resolve(to);
        try (Stream<Path> files = Files.list(directory.resolve(from))) {
            Files.createDirectories(copy);
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, copy.resolve(file.getFileName()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return copy;
    }

    /** Puts the first Floci's present file in place of an earlier copy of it. */
    private void replace(Path copy, String file) throws IOException {
        Files.copy(directory.resolve("first").resolve(file), copy.resolve(file), StandardCopyOption.REPLACE_EXISTING);
    }

    private EcsService start(Path files) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(files.toString());
        when(config.defaultAccountId()).thenReturn(EcsServiceFixtures.ACCOUNT);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("ecs")).thenReturn("persistent");
        StorageFactory storage = new StorageFactory(config, access);
        storages.add(storage);
        EcsService service = EcsServiceFixtures.builder().storageFactory(storage).build();
        services.add(service);
        return service;
    }
}
