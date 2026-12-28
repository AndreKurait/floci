package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerCommands;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.BuildPhase;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A build is never seen complete without its final status, its end time and its last phase, however it ends. */
class CodeBuildBuildEndTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BUILD_ARN = "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":build/project:7";
    private static final String COMMAND = "echo build";
    private static final End RUNNING = new End(false, "IN_PROGRESS", false, false);

    private final CodeBuildRoleCredentials roleCredentials = mock(CodeBuildRoleCredentials.class);
    private CodeBuildRunner runner;

    /** What a reader sees of a build's end. */
    private record End(boolean complete, String status, boolean endTime, boolean lastPhase) {
        static End of(Build build) {
            return new End(Boolean.TRUE.equals(build.getBuildComplete()), build.getBuildStatus(),
                    build.getEndTime() != null, "COMPLETED".equals(build.getCurrentPhase()));
        }

        static End ended(String status) {
            return new End(true, status, true, true);
        }
    }

    /** Hands out what a reader sees at the moment the build becomes complete. */
    private static final class WatchedBuild extends Build {
        private final CompletableFuture<End> end = new CompletableFuture<>();

        @Override
        public void setBuildComplete(Boolean buildComplete) {
            super.setBuildComplete(buildComplete);
            if (Boolean.TRUE.equals(buildComplete)) {
                end.complete(End.of(this));
            }
        }
    }

    @BeforeEach
    void setUp() {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.empty());
        when(specBuilder.build()).thenReturn(new ContainerSpec("alpine:latest"));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container", Map.of()));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class, RETURNS_SELF);
        when(logStreamer.generateLogStreamName(anyString())).thenReturn("stream");
        when(logStreamer.attachForAccount(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString())).thenReturn(mock(Closeable.class));
        EmulatorConfig config = StateDirectories.config();
        when(config.services().codebuild().dockerNetwork()).thenReturn(Optional.empty());
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.port()).thenReturn(4566);

        runner = spy(new CodeBuildRunner(null, null, containerBuilder, lifecycle, logStreamer, null, null, null,
                config, mock(ContainerDetector.class), regionResolver, endpoint, mock(Ec2Service.class),
                roleCredentials));
        doReturn(ContainerCommands.Result.ofSuccess()).when(runner)
                .runPhase(anyString(), anyString(), anyList(), anyList(), anyInt(), any(AtomicBoolean.class), any());
        provisioning(invocation -> new CodeBuildRoleCredentials.BuildCredentials(Map.of(), null));
    }

    @Test
    void aBuildThatSucceedsIsCompleteWithItsStatus() throws Exception {
        assertEquals(End.ended("SUCCEEDED"), endOfABuild());
    }

    @Test
    void aBuildWhoseCommandFailsIsCompleteWithItsStatus() throws Exception {
        doReturn(ContainerCommands.Result.ofFailure("exit status 1")).when(runner)
                .runPhase(anyString(), anyString(), anyList(), eq(List.of(COMMAND)), anyInt(),
                        any(AtomicBoolean.class), any());

        assertEquals(End.ended("FAILED"), endOfABuild());
    }

    @Test
    void aBuildThatFailsBeforeItsContainerIsCompleteWithItsStatus() throws Exception {
        provisioning(invocation -> {
            throw new CodeBuildRoleCredentials.RoleNotFoundException("no such role");
        });

        assertEquals(End.ended("FAILED"), endOfABuild());
    }

    @Test
    void aStoppedBuildIsCompleteWithItsStatus() throws Exception {
        provisioning(invocation -> {
            runner.stopBuild(BUILD_ARN);
            return new CodeBuildRoleCredentials.BuildCredentials(Map.of(), null);
        });

        assertEquals(End.ended("STOPPED"), endOfABuild());
    }

    @Test
    void aBuildThatEndsInAnErrorIsCompleteWithItsStatus() throws Exception {
        provisioning(invocation -> {
            throw new IllegalStateException("broken");
        });

        assertEquals(End.ended("FAULT"), endOfABuild());
    }

    // Catches: BatchGetBuilds handing out the stored build itself, which its own thread ends between the status and
    // the completion that a response is written from.
    @Test
    void aBuildReadBeforeItsEndStaysAsItWasRead() {
        CodeBuildRunner idle = mock(CodeBuildRunner.class);
        CodeBuildService service = serviceWithAProject(idle);
        String id = startBuild(service).getId();
        Build one = service.getBuild(REGION, ACCOUNT, id);
        Build listed = service.batchGetBuilds(REGION, ACCOUNT, List.of(id)).getFirst();

        end(stored(idle), "SUCCEEDED");

        assertEquals(List.of(RUNNING, RUNNING), List.of(End.of(one), End.of(listed)));
        assertEquals(End.ended("SUCCEEDED"), End.of(service.getBuild(REGION, ACCOUNT, id)));
        assertEquals(End.ended("SUCCEEDED"),
                End.of(service.batchGetBuilds(REGION, ACCOUNT, List.of(id)).getFirst()));
    }

    // Catches: a read in the middle of the end, which finds the last phase of a build that is still in progress.
    @Test
    void aBuildReadInTheMiddleOfItsEndIsReadOnceItHasEnded() throws Exception {
        CodeBuildRunner idle = mock(CodeBuildRunner.class);
        CodeBuildService service = serviceWithAProject(idle);
        String id = startBuild(service).getId();
        List<CompletableFuture<Build>> reads = new ArrayList<>();
        stored(idle).setPhases(new CopyOnWriteArrayList<>() {
            @Override
            public boolean add(BuildPhase phase) {
                boolean added = super.add(phase);
                reads.add(readUntilDoneOrBlocked(() -> service.getBuild(REGION, ACCOUNT, id)));
                reads.add(readUntilDoneOrBlocked(
                        () -> service.batchGetBuilds(REGION, ACCOUNT, List.of(id)).getFirst()));
                return added;
            }
        });

        end(stored(idle), "FAILED");

        assertEquals(2, reads.size());
        for (CompletableFuture<Build> read : reads) {
            Build build = read.get(10, TimeUnit.SECONDS);
            assertEquals(1, build.getPhases().size());
            assertEquals(End.ended("FAILED"), End.of(build));
        }
    }

    /** Reads on another thread, and returns when that thread has its result or waits for the build's lock. */
    private static CompletableFuture<Build> readUntilDoneOrBlocked(Supplier<Build> read) {
        CompletableFuture<Build> result = new CompletableFuture<>();
        Thread reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                result.complete(read.get());
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        while (reader.isAlive() && reader.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }
        return result;
    }

    private static void end(Build build, String status) {
        BuildPhase completed = new BuildPhase();
        completed.setPhaseType("COMPLETED");
        completed.setPhaseStatus(status);
        build.finish(status, 1000.0, completed);
    }

    private End endOfABuild() throws Exception {
        WatchedBuild build = new WatchedBuild();
        build.setId("project:7");
        build.setArn(BUILD_ARN);
        build.setBuildNumber(7L);
        build.setBuildStatus("IN_PROGRESS");
        build.setPhases(new CopyOnWriteArrayList<>());
        Project project = new Project();
        project.setName("project");
        project.setArn("arn:aws:codebuild:us-east-1:" + ACCOUNT + ":project/project");
        project.setServiceRole("arn:aws:iam::" + ACCOUNT + ":role/build-role");
        project.setSource(source());
        project.setEnvironment(environment());

        runner.startBuild(REGION, build, project, null);

        return build.end.get(10, TimeUnit.SECONDS);
    }

    private void provisioning(Answer<CodeBuildRoleCredentials.BuildCredentials> answer) {
        when(roleCredentials.provision(any(), anyString(), anyString(), nullable(String.class), anyString(), any()))
                .thenAnswer(answer);
    }

    private static CodeBuildService serviceWithAProject(CodeBuildRunner runner) {
        CodeBuildService service = new CodeBuildService(runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                inMemoryStorage());
        service.initializeStorage();
        ProjectArtifacts artifacts = new ProjectArtifacts();
        artifacts.setType("NO_ARTIFACTS");
        service.createProject(REGION, ACCOUNT, "project", null, source(), null, null, artifacts, null,
                environment(), "arn:aws:iam::" + ACCOUNT + ":role/build-role", null, null, null, null, null, null,
                null);
        return service;
    }

    private static StorageFactory inMemoryStorage() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        return storage;
    }

    private static Build startBuild(CodeBuildService service) {
        return service.startBuild(REGION, ACCOUNT, "project", null, null, null, null, null, null, null);
    }

    /** The build the service keeps and its runner works on. */
    private static Build stored(CodeBuildRunner runner) {
        ArgumentCaptor<Build> build = ArgumentCaptor.forClass(Build.class);
        verify(runner).startBuild(any(), build.capture(), any(), any());
        return build.getValue();
    }

    private static ProjectSource source() {
        ProjectSource source = new ProjectSource();
        source.setType("NO_SOURCE");
        source.setBuildspec("version: 0.2\nphases:\n  build:\n    commands:\n      - " + COMMAND + "\n");
        return source;
    }

    private static ProjectEnvironment environment() {
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setImage("alpine:latest");
        return environment;
    }
}
