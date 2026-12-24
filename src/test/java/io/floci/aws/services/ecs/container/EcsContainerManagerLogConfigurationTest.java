package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A container's output reaches CloudWatch Logs only through the {@code awslogs} driver, in the
 * group and stream its log configuration names. Other non-FireLens containers stay on the console.
 * Docker is mocked, so no daemon is needed.
 */
class EcsContainerManagerLogConfigurationTest {

    private static final String TASK_ARN = "arn:aws:ecs:us-east-1:000000000000:task/test-cluster/abc123";

    private ContainerLogStreamer logStreamer;
    private ContainerLifecycleManager lifecycleManager;
    private EmulatorConfig config;
    private EcsImagePullService roles;
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        when(lifecycleManager.createAndStartEphemeral(any(), any()))
                .thenReturn(new ContainerInfo("docker-id", Map.of()));

        logStreamer = mock(ContainerLogStreamer.class);
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(any(), any(), any())).thenReturn(List.of());
        EcrRegistryManager ecrRegistryManager = mock(EcrRegistryManager.class);
        when(ecrRegistryManager.rewriteImageUri(anyString())).thenAnswer(inv -> inv.getArgument(0));

        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        roles = mock(EcsImagePullService.class);
        manager = new EcsContainerManager(containerBuilder, lifecycleManager, logStreamer,
                mock(ContainerDetector.class), config,
                mock(RegionResolver.class), awsEnv, mock(SsmService.class), mock(SecretsManagerService.class),
                mock(S3Service.class), ecrRegistryManager, mock(HostVolumePolicy.class), null, null, null, null, null,
                null, null, roles);
    }

    @Test
    void awslogsSendsToTheConfiguredGroupAndPrefixedStream() {
        startTask(new LogConfiguration("awslogs", Map.of(
                "awslogs-group", "my-app",
                "awslogs-region", "us-east-1",
                "awslogs-stream-prefix", "web"), null));

        verify(logStreamer).attachForAccount(eq("000000000000"), eq("docker-id"), eq("my-app"), eq("web/main/abc123"),
                eq("us-east-1"), anyString());
    }

    @Test
    void awslogsWithoutStreamPrefixNamesTheStreamAfterTheDockerContainer() {
        startTask(new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null));

        verify(logStreamer).attachForAccount(eq("000000000000"), eq("docker-id"), eq("my-app"), eq("docker-id"),
                eq("us-east-1"), anyString());
    }

    @Test
    void awslogsRegionOptionChoosesTheLogsRegion() {
        startTask(new LogConfiguration("awslogs", Map.of(
                "awslogs-group", "my-app",
                "awslogs-region", "eu-west-1",
                "awslogs-stream-prefix", "web"), null));

        verify(logStreamer).attachForAccount(eq("000000000000"), eq("docker-id"), eq("my-app"), eq("web/main/abc123"),
                eq("eu-west-1"), anyString());
    }

    @Test
    void awslogsSendsToTheGroupInTheAccountOfTheTask() {
        // Docker's log threads have no request context, so the account comes from the task.
        startTask("arn:aws:ecs:us-east-1:111111111111:task/test-cluster/abc123",
                new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null));

        verify(logStreamer).attachForAccount(eq("111111111111"), eq("docker-id"), eq("my-app"), eq("docker-id"),
                eq("us-east-1"), anyString());
    }

    @Test
    void containerWithoutLogConfigurationOnlyStreamsToTheConsole() {
        startTask(null);

        verify(logStreamer).attachConsoleOnly("docker-id", "ecs:logs-family:main");
        verify(logStreamer, never()).attachForAccount(any(), any(), any(), any(), any(), any());
    }

    @Test
    void otherLogDriverOnlyStreamsToTheConsole() {
        startTask(new LogConfiguration("splunk", Map.of("splunk-url", "https://splunk.example.com"), null));

        verify(logStreamer).attachConsoleOnly("docker-id", "ecs:logs-family:main");
        verify(logStreamer, never()).attachForAccount(any(), any(), any(), any(), any(), any());
    }

    @Test
    void awslogsWithoutGroupOnlyStreamsToTheConsole() {
        startTask(new LogConfiguration("awslogs", Map.of("awslogs-stream-prefix", "web"), null));

        verify(logStreamer).attachConsoleOnly("docker-id", "ecs:logs-family:main");
        verify(logStreamer, never()).attachForAccount(any(), any(), any(), any(), any(), any());
    }

    /** With IAM enforcement on, the stream is opened as the task's log-writing role before the container starts. */
    @Test
    void awslogsOpensTheStreamAsTheTasksRoleBeforeTheContainerStarts() {
        ContainerLogStreamer taskLogs = enforcedTaskLogs();
        List<String> order = new ArrayList<>();
        doAnswer(opened -> order.add("stream")).when(taskLogs).openLogStreamForAccount(any(), any(), any(), any());
        when(lifecycleManager.createAndStartEphemeral(any(), any(), any())).thenAnswer(call -> {
            call.<Consumer<String>>getArgument(2).accept("docker-id");
            order.add("start");
            return new ContainerInfo("docker-id", Map.of());
        });

        startTask(new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null));

        assertEquals(List.of("stream", "start"), order);
        verify(taskLogs).openLogStreamForAccount("000000000000", "my-app", "docker-id", "us-east-1");
        verify(taskLogs).attachForAccount(eq("000000000000"), eq("docker-id"), eq("my-app"), eq("docker-id"),
                eq("us-east-1"), anyString());
        verify(logStreamer, never()).attachForAccount(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aContainerWhoseRoleMayNotOpenTheStreamDoesNotStart() {
        ContainerLogStreamer taskLogs = enforcedTaskLogs();
        doThrow(new AwsException("AccessDeniedException", "not authorized", 400)).when(taskLogs)
                .openLogStreamForAccount(any(), any(), any(), any());
        AtomicBoolean started = new AtomicBoolean();
        when(lifecycleManager.createAndStartEphemeral(any(), any(), any())).thenAnswer(call -> {
            call.<Consumer<String>>getArgument(2).accept("docker-id");
            started.set(true);
            return new ContainerInfo("docker-id", Map.of());
        });

        AwsException refused = assertThrows(AwsException.class, () -> startTask(
                new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null)));

        assertEquals("ResourceInitializationError", refused.getErrorCode());
        assertEquals("ResourceInitializationError: failed to initialize logging driver: failed to create Cloudwatch "
                + "log stream: AccessDeniedException: not authorized", refused.getMessage());
        assertFalse(started.get());
    }

    /** A task with nobody's permissions to write its logs with runs, and writes none. */
    @Test
    void aTaskWithoutALogWriterStartsAndWritesNoLogs() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(roles.logWriter(any(), any(), any())).thenReturn(Optional.empty());
        when(lifecycleManager.createAndStartEphemeral(any(), any(), any())).thenAnswer(call -> {
            call.<Consumer<String>>getArgument(2).accept("docker-id");
            return new ContainerInfo("docker-id", Map.of());
        });

        startTask(new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null));

        verify(logStreamer).attachConsoleOnly("docker-id", "ecs:logs-family:main");
        verify(logStreamer, never()).writingAs(any());
        verify(logStreamer, never()).attachForAccount(any(), any(), any(), any(), any(), any());
    }

    /** A task none of whose containers uses the driver has no role asked for its logs. */
    @Test
    void anotherLogDriverAsksNoRole() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        startTask(new LogConfiguration("json-file", Map.of(), null));

        verifyNoInteractions(roles);
        verify(logStreamer).attachConsoleOnly("docker-id", "ecs:logs-family:main");
    }

    private ContainerLogStreamer enforcedTaskLogs() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ContainerLogSink.Writer writer = new ContainerLogSink.Writer("000000000000",
                "arn:aws:iam::000000000000:role/execution", "ecs-tasks.amazonaws.com", TASK_ARN);
        when(roles.logWriter(any(), any(), any())).thenReturn(Optional.of(writer));
        ContainerLogStreamer taskLogs = mock(ContainerLogStreamer.class);
        when(logStreamer.writingAs(writer)).thenReturn(taskLogs);
        return taskLogs;
    }

    private void startTask(LogConfiguration logConfiguration) {
        startTask(TASK_ARN, logConfiguration);
    }

    private void startTask(String taskArn, LogConfiguration logConfiguration) {
        ContainerDefinition main = new ContainerDefinition();
        main.setName("main");
        main.setImage("busybox:latest");
        main.setLogConfiguration(logConfiguration);

        TaskDefinition taskDef = new TaskDefinition();
        taskDef.setFamily("logs-family");
        taskDef.setContainerDefinitions(List.of(main));

        EcsTask task = new EcsTask();
        task.setTaskArn(taskArn);

        manager.startTask(task, taskDef, List.of(), "us-east-1");
    }
}
