package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.VolumeFrom;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * When a task's container is stopped, as the ECS agent decides it: together with the others, but behind those that
 * depend on it. Docker is mocked: a container ends as soon as the test lets it.
 */
class EcsContainerManagerContainerStopTest {

    private final Map<String, CountDownLatch> mayEnd = Map.of("sidecar", new CountDownLatch(1),
            "app", new CountDownLatch(1));
    /** The containers Docker was asked to stop, in that order. */
    private final BlockingQueue<String> asked = new LinkedBlockingQueue<>();
    private final ContainerDefinition sidecar = container("sidecar");
    private final ContainerDefinition app = container("app");
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        DockerClient docker = mock(DockerClient.class);
        when(docker.stopContainerCmd(anyString())).thenAnswer(invocation -> stopOf(invocation.getArgument(0)));
        when(docker.removeContainerCmd(anyString())).thenAnswer(ignored -> mock(RemoveContainerCmd.class, RETURNS_SELF));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse ended = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(ended.getState().getRunning()).thenReturn(false);
        when(ended.getState().getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(ended);
        when(docker.inspectContainerCmd(anyString())).thenReturn(inspect);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        manager = new EcsContainerManager(mock(ContainerBuilder.class), lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(RegionResolver.class),
                mock(LaunchedContainerAwsEnv.class), mock(SsmService.class), mock(SecretsManagerService.class),
                mock(S3Service.class), mock(EcrRegistryManager.class), mock(HostVolumePolicy.class));
    }

    @AfterEach
    void endEveryContainer() {
        mayEnd.values().forEach(CountDownLatch::countDown);
        executor.close();
    }

    @Test
    void containersThatDoNotDependOnEachOtherStopTogether() throws Exception {
        Future<Map<String, Integer>> stop = stopTask();

        assertEquals(Set.of("sidecar", "app"), Set.of(nextAsked(), nextAsked()));

        mayEnd.values().forEach(CountDownLatch::countDown);
        assertEquals(Map.of("sidecar", 0, "app", 0), stop.get(5, TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dependsOn", "volumesFrom", "awsfirelens"})
    void aContainerStopsBehindTheOneThatDependsOnIt(String dependency) throws Exception {
        switch (dependency) {
            case "dependsOn" ->
                    app.setDependsOn(List.of(new ContainerDependency("sidecar", ContainerDependency.HEALTHY)));
            case "volumesFrom" -> app.setVolumesFrom(List.of(new VolumeFrom("sidecar", false)));
            default -> {
                sidecar.setFirelensConfiguration(new FirelensConfiguration("fluentbit", Map.of()));
                app.setLogConfiguration(new LogConfiguration("awsfirelens", Map.of(), null));
            }
        }
        Future<Map<String, Integer>> stop = stopTask();

        assertEquals("app", nextAsked());
        assertNull(asked.poll(300, TimeUnit.MILLISECONDS), "the sidecar has to run until the application has ended");
        mayEnd.get("app").countDown();
        assertEquals("sidecar", nextAsked());

        mayEnd.get("sidecar").countDown();
        assertEquals(Map.of("sidecar", 0, "app", 0), stop.get(5, TimeUnit.SECONDS));
    }

    /** Stops a task whose containers were launched in the order sidecar, app. A Docker id is the container's name. */
    private Future<Map<String, Integer>> stopTask() {
        TaskDefinition definition = new TaskDefinition();
        definition.setContainerDefinitions(List.of(sidecar, app));
        Map<String, String> containerIds = new LinkedHashMap<>();
        containerIds.put("sidecar", "sidecar");
        containerIds.put("app", "app");
        EcsTaskHandle handle = new EcsTaskHandle("task-arn", containerIds, Map.of());
        handle.recordDependents(manager.dependents(definition));
        return executor.submit(() -> manager.stopTaskAndCollectExitCodes(handle));
    }

    private String nextAsked() throws InterruptedException {
        String name = asked.poll(5, TimeUnit.SECONDS);
        assertTrue(name != null, "Docker was not asked to stop another container");
        return name;
    }

    private StopContainerCmd stopOf(String name) {
        StopContainerCmd stop = mock(StopContainerCmd.class);
        when(stop.withTimeout(anyInt())).thenReturn(stop);
        doAnswer(ignored -> {
            asked.add(name);
            assertTrue(mayEnd.get(name).await(30, TimeUnit.SECONDS));
            return null;
        }).when(stop).exec();
        return stop;
    }

    private static ContainerDefinition container(String name) {
        ContainerDefinition definition = new ContainerDefinition();
        definition.setName(name);
        return definition;
    }
}
