package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.iam.RunningTaskLookup.RunningTask;
import io.floci.aws.testing.EcsTaskWaits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.ecs.EcsServiceFixtures.ACCOUNT;
import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which tasks a task-role session is good for, {@link EcsService#runningTask}, and which one an address means,
 * {@link EcsService#awsvpcTaskOf}.
 */
class EcsServiceRunningTaskTest {

    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/web-task";
    private static final String OTHER_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/other-task";

    private final EcsService service = EcsServiceFixtures.mockModeService();

    @BeforeEach
    void setUp() {
        service.createCluster("cluster", REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:latest");
        service.registerTaskDefinition("web", List.of(app), NetworkMode.bridge, null, null, ROLE, null, null, REGION);
    }

    private EcsTask run(String group, TaskOverride overrides) {
        RunTaskRequest request = EcsService.runTaskRequest("cluster", "web", 1, LaunchType.FARGATE, group, null, null,
                null);
        request.setOverrides(overrides);
        String taskArn = service.runTask(request, REGION).getFirst().getTaskArn();
        return EcsTaskWaits.awaitLastStatus(
                () -> service.describeTasks("cluster", List.of(taskArn), REGION).getFirst(), EcsTask::getLastStatus,
                Duration.ofSeconds(5), "RUNNING");
    }

    @Test
    void aServicesTaskNamesItsService() {
        String serviceArn = service.createService("cluster", "api", "web", 1, LaunchType.FARGATE, List.of(), null,
                REGION).getServiceArn();
        service.reconcileServices();
        String taskArn = service.listTasks("cluster", null, null, "api", REGION).getFirst();

        assertEquals("arn:aws:ecs:us-east-1:" + ACCOUNT + ":service/cluster/api", serviceArn);
        assertEquals(Optional.of(new RunningTask(serviceArn)), service.runningTask(taskArn, ROLE));
    }

    @Test
    void aTaskOfNoServiceNamesNoneWhateverGroupItsCallerGaveIt() {
        service.createService("cluster", "api", "web", 0, LaunchType.FARGATE, List.of(), null, REGION);

        assertEquals(Optional.of(new RunningTask(null)), service.runningTask(run("service:api", null).getTaskArn(), ROLE));
    }

    @Test
    void aTaskRunsAsTheRoleItWasLaunchedWithOnly() {
        TaskOverride overrides = new TaskOverride();
        overrides.setTaskRoleArn(OTHER_ROLE);
        String overridden = run(null, overrides).getTaskArn();
        String defined = run(null, null).getTaskArn();

        assertEquals(Optional.of(new RunningTask(null)), service.runningTask(defined, ROLE));
        assertEquals(Optional.empty(), service.runningTask(defined, OTHER_ROLE));
        assertEquals(Optional.of(new RunningTask(null)), service.runningTask(overridden, OTHER_ROLE));
        assertEquals(Optional.empty(), service.runningTask(overridden, ROLE));
    }

    @Test
    void anUnknownTaskOrAnotherServicesWorkloadIsNoTask() {
        String taskArn = run(null, null).getTaskArn();

        assertEquals(Optional.empty(), service.runningTask(taskArn + "0", ROLE));
        assertEquals(Optional.empty(),
                service.runningTask("arn:aws:codebuild:us-east-1:" + ACCOUNT + ":build/project:1", ROLE));
    }

    /** A stop is recorded in the desired status first: a running task still serves then, a launching one never will. */
    @ParameterizedTest
    @CsvSource({"PROVISIONING, RUNNING, true", "PENDING, RUNNING, true", "ACTIVATING, RUNNING, true",
            "PROVISIONING, STOPPED, false", "PENDING, STOPPED, false", "ACTIVATING, STOPPED, false",
            "RUNNING, RUNNING, true", "RUNNING, STOPPED, true", "DEACTIVATING, STOPPED, true",
            "STOPPING, STOPPED, false", "DEPROVISIONING, STOPPED, false", "STOPPED, STOPPED, false"})
    void aTaskRunsUntilItsContainersAreStopped(String lastStatus, String desiredStatus, boolean running) {
        EcsTask task = run(null, null);
        task.setDesiredStatus(desiredStatus);
        task.setLastStatus(lastStatus);

        assertEquals(running, service.runningTask(task.getTaskArn(), ROLE).isPresent());
    }

    @Test
    void aStoppedTaskIsNoLongerRunning() {
        EcsTask task = run(null, null);
        service.stopTask("cluster", task.getTaskArn(), null, REGION);

        assertEquals(Optional.empty(), service.runningTask(task.getTaskArn(), ROLE));
    }

    @Test
    void anAddressMeansTheOneTaskWithAnInterfaceOfItsOwn() {
        EcsTask bridge = run(null, null);
        EcsTask awsvpc = run(null, null);
        EcsTask other = run(null, null);
        awsvpc.setNetworkInterfaceId("eni-1");
        other.setNetworkInterfaceId("eni-2");
        String build = "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":build/project:1";
        Set<String> two = Set.of(awsvpc.getTaskArn(), other.getTaskArn());

        assertEquals(Optional.of(awsvpc),
                service.awsvpcTaskOf(Set.of(bridge.getTaskArn(), awsvpc.getTaskArn(), build)));
        assertEquals(Optional.empty(), service.awsvpcTaskOf(Set.of(bridge.getTaskArn(), build)));
        assertEquals(Optional.empty(), service.awsvpcTaskOf(two), "nothing tells which of two is meant");

        other.setLastStatus("STOPPED");
        assertEquals(Optional.of(awsvpc), service.awsvpcTaskOf(two));
    }

    @Test
    void aTaskOutlivesItsTaskDefinitionsDeletion() {
        String taskArn = run(null, null).getTaskArn();
        service.deregisterTaskDefinition("web:1", REGION);
        service.deleteTaskDefinitions(List.of("web:1"), REGION);

        assertEquals(Optional.of(new RunningTask(null)), service.runningTask(taskArn, ROLE));
    }
}
