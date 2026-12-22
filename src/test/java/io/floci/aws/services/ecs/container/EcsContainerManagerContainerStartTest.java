package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.ContainerRestartPolicy;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.HealthCheck;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.Closeable;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * When a task's container starts, as the ECS agent decides it: behind the containers it depends on, and again by its
 * restart policy. Docker is mocked: {@code sidecar} starts first, then {@code app}, which depends on it.
 */
class EcsContainerManagerContainerStartTest {

    private static final String REGION = "us-east-1";
    private static final HealthCheck CHECK = new HealthCheck(List.of("CMD-SHELL", "true"), null, null, null, null);

    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
    private final InspectContainerCmd inspect = mock(InspectContainerCmd.class);
    private final ContainerDefinition sidecar = container("sidecar");
    private final ContainerDefinition app = container("app");
    private final EcsTask task = new EcsTask();
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        DockerClient docker = mock(DockerClient.class);
        when(docker.inspectContainerCmd(anyString())).thenReturn(inspect);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        when(lifecycleManager.createAndStartEphemeral(any(), any()))
                .thenReturn(new ContainerInfo("sidecar-id", Map.of()), new ContainerInfo("app-id", Map.of()));
        when(lifecycleManager.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenReturn(true);
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(any(), any(), any())).thenReturn(List.of());
        EcrRegistryManager ecrRegistryManager = mock(EcrRegistryManager.class);
        when(ecrRegistryManager.rewriteImageUri(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        manager = new EcsContainerManager(containerBuilder, lifecycleManager, logStreamer,
                mock(ContainerDetector.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(RegionResolver.class), awsEnv, mock(SsmService.class), mock(SecretsManagerService.class),
                mock(S3Service.class), ecrRegistryManager, mock(HostVolumePolicy.class));
        task.setTaskArn("arn:aws:ecs:us-east-1:000000000000:task/test-cluster/abc123");
        task.setDesiredStatus("RUNNING");
    }

    @Test
    void aContainerStartsOnceTheOneItWaitsForIsHealthy() {
        sidecar.setHealthCheck(CHECK);
        dependsOn(ContainerDependency.HEALTHY);
        Instant started = Instant.now();
        // A container can get healthy after its check has failed too often: the ECS agent waits on.
        states(running(started, "starting"), running(started, "unhealthy"), running(started, "healthy"));

        launch();

        verify(lifecycleManager, times(2)).createAndStartEphemeral(any(), any());
    }

    @ParameterizedTest
    @CsvSource({
        "COMPLETE, 0", "COMPLETE, 3", "SUCCESS, 0",
    })
    void aContainerThatHasToExitIsWaitedForHoweverLongItRuns(String condition, long exitCode) {
        dependsOn(condition);
        Instant anHourAgo = Instant.now().minusSeconds(3600);
        states(running(anHourAgo, null), running(anHourAgo, null), exited(anHourAgo, Instant.now(), exitCode));

        launch();

        verify(lifecycleManager, times(2)).createAndStartEphemeral(any(), any());
    }

    @Test
    void onlyTheAwaitedContainersStartTimeoutBoundsTheWait() {
        sidecar.setHealthCheck(CHECK);
        dependsOn(ContainerDependency.HEALTHY);
        app.setStartTimeout(1);
        Instant aMinuteAgo = Instant.now().minusSeconds(60);
        states(running(aMinuteAgo, "starting"), running(aMinuteAgo, "healthy"));
        launch();
        verify(lifecycleManager, times(2)).createAndStartEphemeral(any(), any());

        sidecar.setStartTimeout(30);
        states(running(aMinuteAgo, "starting"));
        assertUnmet("within its startTimeout of 30 seconds");
    }

    @Test
    void aConditionThatCannotBeMetAnyMoreFailsTheTaskAtOnce() {
        dependsOn(ContainerDependency.HEALTHY);
        Instant started = Instant.now();
        states(running(started, null));
        assertUnmet("because it has no health check");

        sidecar.setHealthCheck(CHECK);
        states(running(started, "starting"), exited(started, started, 7L));
        assertUnmet("because it exited with code 7");

        dependsOn(ContainerDependency.SUCCESS);
        assertUnmet("because it exited with code 7");
    }

    @Test
    void aStopRequestEndsTheWait() {
        dependsOn(ContainerDependency.COMPLETE);
        states(running(Instant.now(), null));
        task.setDesiredStatus("STOPPED");

        assertUnmet("before the task was stopped");
    }

    @ParameterizedTest(name = "policy {0}, ignoring {1}, period {2}: exit {3} after {4} s restarts: {5}")
    @CsvSource(nullValues = "none", value = {
        "true,  none, 60,   1,   60,  true",
        "true,  none, 60,   1,   59,  false",
        "true,  0,    60,   0,   600, false",
        "true,  0,    60,   137, 600, true",
        "true,  none, none, 0,   300, true",
        "true,  none, none, 0,   299, false",
        "false, none, 60,   1,   600, false",
    })
    void anExitedContainerIsStartedAgainByItsRestartPolicy(boolean enabled, Integer ignored, Integer period,
                                                           int exitCode, long ranSeconds, boolean restarts) {
        app.setRestartPolicy(new ContainerRestartPolicy(enabled, ignored == null ? null : List.of(ignored), period));
        Closeable firstLog = mock(Closeable.class);
        Closeable secondLog = mock(Closeable.class);
        when(logStreamer.attachConsoleOnly(eq("app-id"), anyString())).thenReturn(firstLog);
        when(logStreamer.attachConsoleOnly(eq("app-id"), anyString(), any())).thenReturn(secondLog);
        Instant started = Instant.parse("2026-01-01T12:00:00Z");
        states(running(started, null));
        EcsTaskHandle handle = launch();
        assertEquals(enabled ? 0 : null, restartCount());

        states(exited(started, started.plusSeconds(ranSeconds), exitCode));
        assertEquals(restarts, manager.restartByPolicy(task, handle, app, exitCode, REGION));

        verify(lifecycleManager, times(restarts ? 1 : 0)).startContainer("app-id");
        verify(lifecycleManager, times(restarts ? 1 : 0)).closeLogStreamAfterContainerStop(firstLog);
        assertEquals(restarts ? secondLog : firstLog, handle.getLogStreamsByContainerId().get("app-id"));
        assertEquals(restarts ? Integer.valueOf(1) : enabled ? Integer.valueOf(0) : null, restartCount());
    }

    @Test
    void aContainerDockerCannotStartAgainCountsAsExited() {
        app.setRestartPolicy(new ContainerRestartPolicy(true, null, 60));
        Instant started = Instant.parse("2026-01-01T12:00:00Z");
        states(running(started, null));
        EcsTaskHandle handle = launch();
        states(exited(started, started.plusSeconds(61), 1L));
        doThrow(new IllegalStateException("no space left")).when(lifecycleManager).startContainer("app-id");

        assertFalse(manager.restartByPolicy(task, handle, app, 1, REGION));
        assertEquals(0, restartCount());
    }

    @Test
    void aContainerWithoutARestartPolicyIsNeverStartedAgain() {
        Instant started = Instant.parse("2026-01-01T12:00:00Z");
        states(running(started, null));
        EcsTaskHandle handle = launch();
        states(exited(started, started.plusSeconds(3600), 1L));

        assertFalse(manager.restartByPolicy(task, handle, app, 1, REGION));
        verify(lifecycleManager, never()).startContainer(anyString());
        assertNull(restartCount());
    }

    private EcsTaskHandle launch() {
        TaskDefinition definition = new TaskDefinition();
        definition.setFamily("starts");
        definition.setContainerDefinitions(List.of(sidecar, app));
        return manager.startTask(task, definition, List.of(), REGION);
    }

    private void assertUnmet(String reason) {
        doReturn(new ContainerInfo("sidecar-id", Map.of())).doThrow(new AssertionError("app must not start"))
                .when(lifecycleManager).createAndStartEphemeral(any(), any());
        AwsException failure = assertThrows(AwsException.class, this::launch);
        assertTrue(failure.getMessage().endsWith(reason + "."), failure.getMessage());
    }

    private Integer restartCount() {
        return task.getContainers().stream().filter(container -> "app".equals(container.getName()))
                .findFirst().orElseThrow().getRestartCount();
    }

    private void dependsOn(String condition) {
        app.setDependsOn(List.of(new ContainerDependency("sidecar", condition)));
    }

    private static ContainerDefinition container(String name) {
        ContainerDefinition definition = new ContainerDefinition();
        definition.setName(name);
        definition.setImage("busybox:latest");
        return definition;
    }

    /**
     * What Docker says about a container each 200 ms of a wait. One look can take several inspects, so the answer changes
     * with the time rather than with their number.
     */
    private void states(InspectContainerResponse... looks) {
        long first = System.nanoTime();
        when(inspect.exec()).thenAnswer(invocation ->
                looks[(int) Math.min(looks.length - 1, (System.nanoTime() - first) / 100_000_000L)]);
    }

    private static InspectContainerResponse running(Instant started, String health) {
        InspectContainerResponse response = state(started);
        when(response.getState().getRunning()).thenReturn(true);
        if (health == null) {
            when(response.getState().getHealth()).thenReturn(null);
        } else {
            when(response.getState().getHealth().getStatus()).thenReturn(health);
        }
        return response;
    }

    private static InspectContainerResponse exited(Instant started, Instant finished, long exitCode) {
        InspectContainerResponse response = state(started);
        when(response.getState().getRunning()).thenReturn(false);
        when(response.getState().getExitCodeLong()).thenReturn(exitCode);
        when(response.getState().getFinishedAt()).thenReturn(finished.toString());
        when(response.getState().getHealth()).thenReturn(null);
        return response;
    }

    private static InspectContainerResponse state(Instant started) {
        InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(response.getState().getStartedAt()).thenReturn(started.toString());
        return response;
    }
}
