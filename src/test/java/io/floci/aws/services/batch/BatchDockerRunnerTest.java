package io.floci.aws.services.batch;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.batch.model.BatchContainerOverrides;
import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchKeyValue;
import io.floci.aws.services.batch.model.BatchNodeExecution;
import io.floci.aws.services.batch.model.BatchRunResult;
import io.floci.aws.services.batch.model.BatchTimeout;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.efs.EfsClientAccess;
import io.floci.aws.testing.TestTime;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BatchDockerRunnerTest {

    @Test
    void resolveEndpointHostnameUsesHostGatewayWhenFlociRunsNatively() {
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);

        assertEquals("host.docker.internal", runner(config(Optional.empty()), detector).resolveEndpointHostname());
    }

    @Test
    void resolveEndpointHostnameUsesConfiguredHostnameWhenFlociRunsInContainer() {
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);

        assertEquals("floci.internal", runner(config(Optional.of("floci.internal")), detector).resolveEndpointHostname());
    }

    @Test
    void resolveEndpointHostnameUsesEmbeddedDnsSuffixWhenContainerizedWithoutHostname() {
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);

        assertEquals(EmbeddedDnsServer.DEFAULT_SUFFIX, runner(config(Optional.empty()), detector).resolveEndpointHostname());
    }

    @Test
    void runLabelsContainerWithResourceIdentity() {
        EmulatorConfig config = batchConfig();

        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);

        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        DockerClient dockerClient =
                mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getRunning()).thenReturn(false);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);

        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), config, detector, null, null);

        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobName("my-job");
        job.setJobQueueName("my-queue");
        job.setJobDefinitionName("my-def");
        job.setContainerImage("busybox:stable");
        job.setRegion("us-east-1");
        job.setAccountId("000000000000");

        runner.run(job, 1, JobSubnet.NONE);

        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(builder).withLabels(labels.capture());
        assertEquals(Map.of(
                "io.floci", "aws",
                "io.floci.service", "batch",
                "io.floci.resource-id", "job-1",
                "io.floci.account", "000000000000",
                "io.floci.region", "us-east-1",
                "io.floci.owner", "4566"), withoutRunLabel(labels.getValue()));
        // The run label lets a later run tell this run's containers from a crash's leftovers.
        assertTrue(labels.getValue().containsKey(BatchDockerRunner.RUN_LABEL));
        // A job's JVMs trust Floci's CA as well.
        verify(builder).withJavaTrustStore();
        verify(builder).inVpcOf("000000000000", "us-east-1", null, List.of(), List.of());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aJobGetsNoPlaceholderKeysUnderIamEnforcement(boolean iamEnforced) {
        EmulatorConfig config = batchConfig();
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services().iam()).thenReturn(iam);
        when(iam.enforcementEnabled()).thenReturn(iamEnforced);
        ContainerDetector detector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getRunning()).thenReturn(false);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), config, detector, null, null);
        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobName("my-job");
        job.setJobQueueName("my-queue");
        job.setJobDefinitionName("my-def");
        job.setContainerImage("busybox:stable");
        job.setRegion("us-east-1");
        job.setAccountId("000000000000");

        runner.run(job, 1, JobSubnet.NONE);

        ArgumentCaptor<List<String>> env = ArgumentCaptor.captor();
        verify(builder).withEnv(env.capture());
        List<String> keys = env.getValue().stream().filter(entry -> entry.startsWith("AWS_ACCESS_KEY_ID=")
                || entry.startsWith("AWS_SECRET_ACCESS_KEY=") || entry.startsWith("AWS_SESSION_TOKEN=")).toList();
        assertEquals(iamEnforced ? List.of()
                : List.of("AWS_ACCESS_KEY_ID=test", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=test"), keys);
        assertTrue(env.getValue().contains("AWS_REGION=us-east-1"), env.getValue().toString());
        // With no keys, the job is kept from asking for instance metadata, which Floci does not serve for it.
        assertEquals(iamEnforced, env.getValue().contains("AWS_EC2_METADATA_DISABLED=true"), env.getValue().toString());
    }

    @Test
    void stopJobStopsAnInFlightContainer() throws Exception {
        EmulatorConfig config = batchConfig();

        CountDownLatch containerStarted = new CountDownLatch(1);
        AtomicBoolean stopped = new AtomicBoolean();
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.startCreated(eq("container-id"), any())).thenAnswer(invocation -> {
            containerStarted.countDown();
            return new ContainerLifecycleManager.ContainerInfo("container-id", Map.of());
        });
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getRunning())
                .thenAnswer(invocation -> !stopped.get());
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(137L);
        doAnswer(invocation -> {
            stopped.set(true);
            return null;
        }).when(lifecycleManager).stopAndRemove(eq("container-id"), isNull());

        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class), null, null);
        BatchJob job = job();
        AtomicReference<BatchRunResult> result = new AtomicReference<>();

        Thread runThread = Thread.startVirtualThread(() -> result.set(runner.run(job, 1, JobSubnet.NONE)));
        assertTrue(containerStarted.await(2, TimeUnit.SECONDS));
        runner.requestStop(job.getJobId());
        runner.stopJob(job.getJobId());
        runThread.join(2000);

        assertFalse(runThread.isAlive());
        assertEquals(137, result.get().exitCode());
        verify(lifecycleManager).stopAndRemove("container-id", null);
    }

    @Test
    void stopJobAfterRequestIsClearedDoesNotRecreateStopMarker() {
        EmulatorConfig config = batchConfig();

        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getRunning()).thenReturn(false);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class), null, null);

        runner.requestStop("job-1");
        runner.clearStopRequest("job-1");
        runner.stopJob("job-1");
        BatchRunResult result = runner.run(job(), 1, JobSubnet.NONE);

        assertEquals(0, result.exitCode());
        verify(lifecycleManager).create(any());
        verify(lifecycleManager).startCreated(eq("container-id"), any());
    }

    @Test
    void stopJobStopsEveryInFlightNodeContainer() throws Exception {
        EmulatorConfig config = batchConfig();

        CountDownLatch containersStarted = new CountDownLatch(2);
        AtomicInteger containerSequence = new AtomicInteger();
        Set<String> stoppedContainers = ConcurrentHashMap.newKeySet();
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenAnswer(invocation -> "container-" + containerSequence.getAndIncrement());
        when(lifecycleManager.startCreated(anyString(), any())).thenAnswer(invocation -> {
            containersStarted.countDown();
            return new ContainerLifecycleManager.ContainerInfo(invocation.getArgument(0), Map.of());
        });
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        for (int i = 0; i < 2; i++) {
            String containerId = "container-" + i;
            when(dockerClient.inspectContainerCmd(containerId).exec().getState().getRunning())
                    .thenAnswer(invocation -> !stoppedContainers.contains(containerId));
            when(dockerClient.inspectContainerCmd(containerId).exec().getState().getExitCodeLong()).thenReturn(137L);
            doAnswer(invocation -> {
                stoppedContainers.add(containerId);
                return null;
            }).when(lifecycleManager).stopAndRemove(eq(containerId), isNull());
        }
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class), null, null);
        BatchJob job = job();
        BatchNodeExecution firstNode = node(0);
        BatchNodeExecution secondNode = node(1);
        AtomicReference<BatchRunResult> firstResult = new AtomicReference<>();
        AtomicReference<BatchRunResult> secondResult = new AtomicReference<>();

        Thread firstThread = Thread.startVirtualThread(() -> 
                firstResult.set(runner.run(job, 1, firstNode, JobSubnet.NONE)));
        Thread secondThread = Thread.startVirtualThread(() -> 
                secondResult.set(runner.run(job, 1, secondNode, JobSubnet.NONE)));
        assertTrue(containersStarted.await(2, TimeUnit.SECONDS));
        runner.requestStop(job.getJobId());
        runner.stopJob(job.getJobId());
        firstThread.join(2000);
        secondThread.join(2000);

        assertFalse(firstThread.isAlive());
        assertFalse(secondThread.isAlive());
        assertEquals(137, firstResult.get().exitCode());
        assertEquals(137, secondResult.get().exitCode());
        verify(lifecycleManager).stopAndRemove("container-0", null);
        verify(lifecycleManager).stopAndRemove("container-1", null);
    }

    @Test
    void anAttemptStillRunningPastItsTimeoutIsPolledAtTheLimitAndThenTimedOut() {
        TestTime time = TestTime.create();
        Instant started = time.now();
        AtomicInteger polls = new AtomicInteger();
        AtomicReference<Instant> lastPoll = new AtomicReference<>();
        BatchDockerRunner runner = timedRunner(new TimelineRunTimer(time), () -> {
            polls.incrementAndGet();
            lastPoll.set(time.now());
            return true;
        });

        BatchRunResult result = runner.run(jobWithTimeout(60), 1, JobSubnet.NONE);

        assertTrue(result.timedOut());
        assertEquals(137, result.exitCode());
        assertEquals("Job timed out", result.reason());
        // The container is looked at every 250 ms, the last time at the 60 s limit itself.
        assertEquals(started.plusSeconds(60), lastPoll.get());
        assertEquals(241, polls.get());
        assertEquals(started.toEpochMilli(), result.startedAt());
        assertEquals(started.plusSeconds(60).plusMillis(250).toEpochMilli(), result.stoppedAt());
    }

    @Test
    void aContainerThatExitsAtItsTimeoutLimitIsNotTimedOut() {
        TestTime time = TestTime.create();
        Instant limit = time.now().plusSeconds(60);
        BatchDockerRunner runner = timedRunner(new TimelineRunTimer(time), () -> time.now().isBefore(limit));

        BatchRunResult result = runner.run(jobWithTimeout(60), 1, JobSubnet.NONE);

        assertFalse(result.timedOut());
        assertEquals(0, result.exitCode());
        assertEquals(limit.toEpochMilli(), result.stoppedAt());
    }

    @Test
    void steppingTheWallClockDuringAnAttemptDoesNotShortenItsTimeout() {
        TestTime time = TestTime.create();
        Instant started = time.now();
        TimelineRunTimer timer = new TimelineRunTimer(time);
        BatchDockerRunner runner = timedRunner(timer, () -> {
            if (!time.now().isBefore(started.plusSeconds(1))) {
                // The host's clock is set an hour ahead one second into the attempt.
                timer.wallClockAhead = Duration.ofHours(1);
            }
            return time.now().isBefore(started.plusSeconds(30));
        });

        BatchRunResult result = runner.run(jobWithTimeout(60), 1, JobSubnet.NONE);

        assertFalse(result.timedOut());
        assertEquals(0, result.exitCode());
        assertEquals(started.plusSeconds(30), time.now());
    }

    /** A runner on {@code timer} whose one container is running for as long as {@code running} says. */
    private BatchDockerRunner timedRunner(BatchDockerRunner.RunTimer timer, BooleanSupplier running) {
        EmulatorConfig config = batchConfig();
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.startCreated(eq("container-id"), any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getRunning())
                .thenAnswer(invocation -> running.getAsBoolean());
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return new BatchDockerRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                config, mock(ContainerDetector.class), timer);
    }

    private BatchJob jobWithTimeout(int attemptDurationSeconds) {
        BatchJob job = job();
        BatchTimeout timeout = new BatchTimeout();
        timeout.setAttemptDurationSeconds(attemptDurationSeconds);
        job.setTimeout(timeout);
        return job;
    }

    /**
     * A run timer on a {@link TestTime} timeline for a run on the test's own thread: each sleep moves
     * the timeline on. The wall clock can be set ahead of the timeline, as a host's clock can be.
     */
    private static final class TimelineRunTimer implements BatchDockerRunner.RunTimer {
        private final TestTime time;
        private volatile Duration wallClockAhead = Duration.ZERO;

        TimelineRunTimer(TestTime time) {
            this.time = time;
        }

        @Override
        public long currentTimeMillis() {
            return time.currentTimeMillis() + wallClockAhead.toMillis();
        }

        @Override
        public long nanoTime() {
            return time.nanoTime();
        }

        @Override
        public void sleepMillis(long millis) {
            time.sleepAdvancing(Duration.ofMillis(millis));
        }
    }

    @Test
    void aJobContainerIsCreatedWithTheCredentialsOfTheJobsImagePull() {
        AuthConfig credentials = new AuthConfig().withRegistryAddress("registry.example").withPassword("per-pull");
        Supplier<AuthConfig> source = () -> credentials;
        BatchImagePullService imagePulls = mock(BatchImagePullService.class);
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerSpec spec = new ContainerSpec("test-image");
        when(lifecycleManager.createWithCredentials(spec, null, source)).thenReturn("container-id");
        BatchJob job = job();
        when(imagePulls.pull(eq(job), isNull(), eq("test-image"), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, String> create = invocation.getArgument(3);
            return create.apply(source);
        });

        BatchRunResult result = pullingRunner(lifecycleManager, spec, imagePulls).run(job, 1, JobSubnet.NONE);

        assertEquals(0, result.exitCode());
        verify(lifecycleManager).createWithCredentials(spec, null, source);
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void theContainerOfAJobAndOfANodeGetsWhatTheJobDefinitionSaysAboutIt() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        when(lifecycleManager.create(any())).thenReturn("container-id");
        BatchDockerRunner runner = settingsRunner(lifecycleManager, builder);
        BatchJob job = job();
        job.setContainerProperties(user("1000"));
        BatchNodeExecution node = node(0);
        node.setContainerProperties(user("2000"));

        assertEquals(0, runner.run(job, 1, JobSubnet.NONE).exitCode());
        assertEquals(0, runner.run(job, 1, node, JobSubnet.NONE).exitCode());

        InOrder users = inOrder(builder);
        users.verify(builder).withUser("1000");
        users.verify(builder).withUser("2000");
    }

    @Test
    void aJobWhoseContainerTheOperatorDoesNotAllowFailsWithTheReasonAndCreatesNone() {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        BatchDockerRunner runner = settingsRunner(lifecycleManager,
                mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        BatchJob job = job();
        BatchContainerProperties privileged = new BatchContainerProperties();
        privileged.setPrivileged(true);
        job.setContainerProperties(privileged);

        BatchRunResult result = runner.run(job, 1, JobSubnet.NONE);

        assertEquals(1, result.exitCode());
        assertTrue(result.reason().contains("floci.services.batch.allow-privileged-containers"), result.reason());
        verify(lifecycleManager, never()).create(any());
    }

    private BatchDockerRunner settingsRunner(ContainerLifecycleManager lifecycleManager,
                                             ContainerBuilder.Builder builder) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return new BatchDockerRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                batchConfig(), mock(ContainerDetector.class), null, null);
    }

    private static BatchContainerProperties user(String user) {
        BatchContainerProperties container = new BatchContainerProperties();
        container.setUser(user);
        return container;
    }

    @Test
    void anImageNeedingNoCredentialIsCreatedAsBefore() {
        BatchImagePullService imagePulls = mock(BatchImagePullService.class);
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerSpec spec = new ContainerSpec("test-image");
        when(lifecycleManager.create(spec)).thenReturn("container-id");
        BatchJob job = job();
        when(imagePulls.pull(eq(job), isNull(), eq("test-image"), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, String> create = invocation.getArgument(3);
            return create.apply(null);
        });

        BatchRunResult result = pullingRunner(lifecycleManager, spec, imagePulls).run(job, 1, JobSubnet.NONE);

        assertEquals(0, result.exitCode());
        verify(lifecycleManager).create(spec);
        verify(lifecycleManager, never()).createWithCredentials(any(), any(), any());
    }

    @Test
    void aDeniedImagePullFailsTheAttemptWithTheReasonAndCreatesNoContainer() {
        BatchImagePullService imagePulls = mock(BatchImagePullService.class);
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerSpec spec = new ContainerSpec("test-image");
        BatchJob job = job();
        when(imagePulls.pull(eq(job), isNull(), eq("test-image"), any())).thenThrow(new AwsException(
                "AccessDeniedException", "Unable to pull job image: The job's execution role is unavailable", 403));

        BatchRunResult result = pullingRunner(lifecycleManager, spec, imagePulls).run(job, 1, JobSubnet.NONE);

        assertEquals(1, result.exitCode());
        assertEquals("CannotPullContainerError: Unable to pull job image: The job's execution role is unavailable",
                result.reason());
        assertEquals("Task failed to start", result.statusReason());
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).createWithCredentials(any(), any(), any());
        verify(lifecycleManager, never()).startCreated(anyString(), any());
    }

    @Test
    void anImageThatCannotBePulledIsToldFromAContainerThatCannotBeCreated() {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerSpec spec = new ContainerSpec("test-image");
        when(lifecycleManager.create(spec)).thenThrow(new IllegalStateException("it failed"));
        BatchDockerRunner runner = pullingRunner(lifecycleManager, spec, null);

        BatchRunResult notCreated = runner.run(job(), 1, JobSubnet.NONE);
        when(lifecycleManager.needsImagePull("test-image")).thenReturn(true);
        BatchRunResult notPulled = runner.run(job(), 1, JobSubnet.NONE);

        assertEquals("it failed", notCreated.reason());
        assertEquals("CannotPullContainerError: it failed", notPulled.reason());
        assertEquals("Task failed to start", notCreated.statusReason());
        assertEquals("Task failed to start", notPulled.statusReason());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aContainerThatFailsSaysWhetherItRanOutOfMemory(boolean outOfMemory) {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerSpec spec = new ContainerSpec("test-image");
        when(lifecycleManager.create(spec)).thenReturn("container-id");
        InspectContainerResponse exited = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(exited.getState().getRunning()).thenReturn(false);
        when(exited.getState().getExitCodeLong()).thenReturn(137L);
        when(exited.getState().getOOMKilled()).thenReturn(outOfMemory);
        when(lifecycleManager.getDockerClient().inspectContainerCmd("container-id").exec()).thenReturn(exited);

        BatchRunResult result = pullingRunner(lifecycleManager, spec, null).run(job(), 1, JobSubnet.NONE);

        assertEquals(137, result.exitCode());
        assertEquals("Essential container in task exited", result.statusReason());
        assertEquals(outOfMemory ? "OutOfMemoryError: Container killed due to memory usage" : null, result.reason());
    }

    @Test
    void eachNodeOfAMultiNodeJobPullsWithItsOwnExecutionRole() {
        BatchImagePullService imagePulls = mock(BatchImagePullService.class);
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerSpec spec = new ContainerSpec("test-image");
        when(lifecycleManager.create(spec)).thenReturn("container-id");
        BatchJob job = job();
        BatchNodeExecution node = node(1);
        node.setExecutionRoleArn("arn:aws:iam::000000000000:role/node-one");
        when(imagePulls.pull(eq(job), eq("arn:aws:iam::000000000000:role/node-one"), eq("test-image"), any()))
                .thenAnswer(invocation -> {
                    Function<Supplier<AuthConfig>, String> create = invocation.getArgument(3);
                    return create.apply(null);
                });

        pullingRunner(lifecycleManager, spec, imagePulls).run(job, 1, node, JobSubnet.NONE);

        verify(imagePulls).pull(eq(job), eq("arn:aws:iam::000000000000:role/node-one"), eq("test-image"), any());
    }

    @Test
    void aJobsOutputGoesToTheLogsOfItsOwnAccount() {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        when(logStreamer.generateLogStreamName(anyString())).thenReturn("stream");
        BatchJob job = job();
        job.setAccountId("111111111111");

        loggingRunner(pullingLifecycleManager(), logStreamer, batchConfig(), mock(BatchImagePullService.class))
                .run(job, 1, JobSubnet.NONE);

        verify(logStreamer).attachForAccount("111111111111", "container-id", "/aws/batch/job", "stream", "us-east-1",
                "batch:my-job:job-1");
        verify(logStreamer, never()).writingAs(any());
    }

    /** With IAM enforcement on, the job's stream is opened as its role before the container starts. */
    @Test
    void aJobsLogIsWrittenAsItsRoleWhichOpensTheStreamBeforeTheContainerStarts() {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        ContainerLogStreamer jobLogs = mock(ContainerLogStreamer.class);

        BatchRunResult result = enforcedRun(lifecycleManager, logStreamer, jobLogs);

        assertEquals(0, result.exitCode());
        InOrder order = inOrder(logStreamer, jobLogs, lifecycleManager);
        order.verify(logStreamer).ensureLogGroupForAccount("000000000000", "/aws/batch/job", "us-east-1");
        order.verify(jobLogs).openLogStreamForAccount("000000000000", "/aws/batch/job", "stream", "us-east-1");
        order.verify(lifecycleManager).startCreated(eq("container-id"), any());
        order.verify(jobLogs).attachForAccount("000000000000", "container-id", "/aws/batch/job", "stream",
                "us-east-1", "batch:my-job:job-1");
    }

    /** The log group is not AWS Batch's own, so the job's role has to be allowed to create it where it is missing. */
    @Test
    void aJobsLogGoesToTheGroupAndRegionItsOptionsNameAsItsRole() {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        ContainerLogStreamer jobLogs = mock(ContainerLogStreamer.class);
        BatchJob job = jobLoggingWith(Map.of("logDriver", "awslogs", "options", Map.of("awslogs-group", "own-group",
                "awslogs-region", "eu-west-1", "awslogs-stream-prefix", "own-prefix")));

        BatchRunResult result = enforcedRun(job, lifecycleManager, logStreamer, jobLogs);

        assertEquals(0, result.exitCode());
        assertEquals("own-prefix/default/job-1", result.logStreamName());
        InOrder order = inOrder(jobLogs, lifecycleManager);
        order.verify(jobLogs).openLogStreamForAccount("000000000000", "own-group", "own-prefix/default/job-1",
                "eu-west-1");
        order.verify(lifecycleManager).startCreated(eq("container-id"), any());
        order.verify(jobLogs).attachForAccount("000000000000", "container-id", "own-group",
                "own-prefix/default/job-1", "eu-west-1", "batch:my-job:job-1");
        verify(logStreamer, never()).ensureLogGroupForAccount(any(), any(), any());
    }

    @Test
    void aJobWithAnotherLogDriverWritesNothingToCloudWatchLogsAndNeedsNoRole() {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        ContainerLogStreamer jobLogs = mock(ContainerLogStreamer.class);

        BatchRunResult result = enforcedRun(jobLoggingWith(Map.of("logDriver", "json-file")),
                pullingLifecycleManager(), logStreamer, jobLogs);

        assertEquals(0, result.exitCode());
        assertNull(result.logStreamName());
        verify(logStreamer).attachConsoleOnly("container-id", "batch:my-job:job-1");
        verify(logStreamer, never()).writingAs(any());
        verify(logStreamer, never()).attachForAccount(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(jobLogs);
    }

    private BatchJob jobLoggingWith(Map<String, Object> logConfiguration) {
        BatchContainerProperties container = new BatchContainerProperties();
        container.setLogConfiguration(logConfiguration);
        BatchJob job = job();
        job.setContainerProperties(container);
        return job;
    }

    @Test
    void aJobWhoseRoleMayNotOpenTheStreamFailsBeforeItsContainerStarts() {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        ContainerLogStreamer jobLogs = mock(ContainerLogStreamer.class);
        doThrow(new AwsException("AccessDeniedException", "not authorized", 400)).when(jobLogs)
                .openLogStreamForAccount(anyString(), anyString(), anyString(), anyString());

        BatchRunResult result = enforcedRun(lifecycleManager, mock(ContainerLogStreamer.class), jobLogs);

        assertEquals("ResourceInitializationError: failed to initialize logging driver: failed to create Cloudwatch "
                + "log stream: AccessDeniedException: not authorized", result.statusReason());
        verify(lifecycleManager, never()).startCreated(anyString(), any());
        verify(lifecycleManager).stopAndRemove("container-id", null);
    }

    private BatchRunResult enforcedRun(ContainerLifecycleManager lifecycleManager, ContainerLogStreamer logStreamer,
                                       ContainerLogStreamer jobLogs) {
        return enforcedRun(job(), lifecycleManager, logStreamer, jobLogs);
    }

    private BatchRunResult enforcedRun(BatchJob job, ContainerLifecycleManager lifecycleManager,
                                       ContainerLogStreamer logStreamer, ContainerLogStreamer jobLogs) {
        EmulatorConfig config = batchConfig();
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        BatchImagePullService roles = mock(BatchImagePullService.class);
        ContainerLogSink.Writer writer = new ContainerLogSink.Writer("000000000000",
                "arn:aws:iam::000000000000:role/execution", "ecs-tasks.amazonaws.com", null);
        when(roles.logWriter(job, null)).thenReturn(writer);
        when(logStreamer.generateLogStreamName(anyString())).thenReturn("stream");
        when(logStreamer.writingAs(writer)).thenReturn(jobLogs);
        return loggingRunner(lifecycleManager, logStreamer, config, roles).run(job, 1, JobSubnet.NONE);
    }

    private BatchDockerRunner loggingRunner(ContainerLifecycleManager lifecycleManager,
                                            ContainerLogStreamer logStreamer, EmulatorConfig config,
                                            BatchImagePullService roles) {
        when(roles.pull(any(), any(), any(), any())).thenReturn("container-id");
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return new BatchDockerRunner(containerBuilder, lifecycleManager, logStreamer, config,
                mock(ContainerDetector.class), null, null, BatchDockerRunner.RunTimer.SYSTEM, roles, null,
                null, null, null);
    }

    private ContainerLifecycleManager pullingLifecycleManager() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.startCreated(eq("container-id"), any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getRunning()).thenReturn(false);
        when(dockerClient.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);
        return lifecycleManager;
    }

    private BatchDockerRunner pullingRunner(ContainerLifecycleManager lifecycleManager, ContainerSpec spec,
                                            BatchImagePullService imagePulls) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        return new BatchDockerRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                batchConfig(), mock(ContainerDetector.class), null, null, BatchDockerRunner.RunTimer.SYSTEM,
                imagePulls, null, null, null, null);
    }

    private BatchJob job() {
        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobName("my-job");
        job.setJobQueueName("my-queue");
        job.setJobDefinitionName("my-def");
        job.setContainerImage("busybox:stable");
        job.setRegion("us-east-1");
        job.setAccountId("000000000000");
        return job;
    }

    private BatchNodeExecution node(int nodeIndex) {
        BatchNodeExecution node = new BatchNodeExecution();
        node.setNodeIndex(nodeIndex);
        node.setContainerImage("busybox:stable");
        return node;
    }

    @Test
    void aJobInAVpcJoinsItsSubnetsNetworkAndGivesTheAddressBackOnceItsContainerIsGone() {
        Ec2Service ec2 = mock(Ec2Service.class);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(1).run();
            return null;
        }).when(ec2).runWithSubnetReferencesHeld(eq("us-east-1"), any());
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-a");
        subnet.setVpcId("vpc-1");
        when(ec2.describeSubnets("us-east-1", List.of("subnet-a"), Map.of())).thenReturn(List.of(subnet));
        when(ec2.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("10.0.1.30"));
        when(ec2.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-id", "10.0.1.30"))
                .thenReturn(Optional.of("10.0.1.30"));
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");

        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        InspectContainerResponse exited = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(exited.getState().getRunning()).thenReturn(false);
        when(exited.getState().getExitCodeLong()).thenReturn(0L);
        AtomicBoolean removed = new AtomicBoolean();
        AtomicBoolean heldWhileRunning = new AtomicBoolean();
        BatchDockerRunner[] runnerRef = new BatchDockerRunner[1];
        when(dockerClient.inspectContainerCmd("container-id").exec()).thenAnswer(invocation -> {
            if (removed.get()) {
                throw new NotFoundException("gone");
            }
            heldWhileRunning.compareAndSet(false, runnerRef[0].hasSubnetDependency("us-east-1", "subnet-a"));
            return exited;
        });
        doAnswer(invocation -> {
            removed.set(true);
            return null;
        }).when(lifecycleManager).stopAndRemove(eq("container-id"), any());
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), batchConfig(), mock(ContainerDetector.class), regionResolver, ec2);
        runnerRef[0] = runner;

        BatchRunResult result = runner.run(job(), 1, JobSubnet.in("subnet-a", List.of("sg-1")));

        assertEquals(0, result.exitCode());
        verify(builder).inVpcOf("000000000000", "us-east-1", null, List.of("subnet-a"), List.of("sg-1"));
        // The job's command is the entrypoint, so the container is on the VPC network before it starts.
        InOrder order = inOrder(ec2, lifecycleManager);
        order.verify(ec2).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-id", "10.0.1.30");
        order.verify(lifecycleManager).startCreated(eq("container-id"), any());
        assertTrue(heldWhileRunning.get(), "the job's address holds its subnet while it runs");
        verify(ec2).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "10.0.1.30");
        assertFalse(runner.hasSubnetDependency("us-east-1", "subnet-a"));
    }

    @Test
    void aJobsContainerSaysWhenItsVpcCannotBeTold() {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenThrow(new IllegalStateException("told"));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), batchConfig(), mock(ContainerDetector.class),
                new RegionResolver("us-east-1", "000000000000"), mock(Ec2Service.class));

        runner.run(job(), 1, JobSubnet.UNKNOWN);

        verify(builder).inVpc(VpcNetworkOwner.UNKNOWN);
        verify(builder, never()).inVpcOf(any(), any(), any(), any(), any());
        runner.run(job(), 1, JobSubnet.NONE);
        verify(builder).inVpcOf("000000000000", "us-east-1", null, List.of(), List.of());
    }

    @Test
    void aSecretReplacesAVariableOfTheDefinitionAndOneTheJobIsSubmittedWithReplacesASecret() {
        BatchJobSecrets secrets = mock(BatchJobSecrets.class);
        BatchJob job = jobWithSecrets();
        job.setResolvedEnvironment(List.of(new BatchKeyValue("LEVEL", "of-the-definition"),
                new BatchKeyValue("MODE", "of-the-job")));
        BatchContainerOverrides overrides = new BatchContainerOverrides();
        overrides.setEnvironment(List.of(new BatchKeyValue("MODE", "of-the-job")));
        job.setContainerOverrides(overrides);
        when(secrets.environment(job, job.getContainerProperties().getSecrets(), null)).thenReturn(
                List.of("AWS_ACCESS_KEY_ID=of-the-secret", "LEVEL=of-the-secret=", "MODE=of-the-secret"));
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        BatchRunResult result = secretsRunner(pulledContainer(), builder, secrets).run(job, 1, JobSubnet.NONE);

        assertEquals(0, result.exitCode());
        List<String> env = environmentOf(builder);
        assertEquals("AWS_ACCESS_KEY_ID=of-the-secret", only(env, "AWS_ACCESS_KEY_ID"));
        assertEquals("LEVEL=of-the-secret=", only(env, "LEVEL"));
        assertEquals("MODE=of-the-job", only(env, "MODE"));
    }

    @Test
    void aNodesSecretsAreReadAsTheRoleOfItsContainer() {
        BatchJobSecrets secrets = mock(BatchJobSecrets.class);
        BatchJob job = job();
        BatchNodeExecution node = node(1);
        node.setExecutionRoleArn("arn:aws:iam::000000000000:role/node");
        node.setContainerProperties(jobWithSecrets().getContainerProperties());
        node.setResolvedEnvironment(List.of(new BatchKeyValue("TOKEN", "of-the-definition"),
                new BatchKeyValue("MODE", "of-the-job")));
        node.setOverriddenEnvironment(List.of(new BatchKeyValue("MODE", "of-the-job")));
        when(secrets.environment(job, node.getContainerProperties().getSecrets(),
                "arn:aws:iam::000000000000:role/node"))
                .thenReturn(List.of("TOKEN=of-the-node", "MODE=of-the-secret"));
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        secretsRunner(pulledContainer(), builder, secrets).run(job, 1, node, JobSubnet.NONE);

        List<String> env = environmentOf(builder);
        assertEquals("TOKEN=of-the-node", only(env, "TOKEN"));
        assertEquals("MODE=of-the-job", only(env, "MODE"));
    }

    @Test
    void aJobWhoseSecretCannotBeReadFailsWithTheReasonAndGetsNoContainer() {
        BatchJobSecrets secrets = mock(BatchJobSecrets.class);
        when(secrets.environment(any(), any(), any())).thenThrow(new AwsException("ResourceInitializationError",
                "ResourceInitializationError: unable to pull secrets or registry auth: token: refused", 400));
        ContainerLifecycleManager lifecycleManager = pulledContainer();

        BatchRunResult result = secretsRunner(lifecycleManager, mock(ContainerBuilder.Builder.class, RETURNS_SELF),
                secrets).run(jobWithSecrets(), 1, JobSubnet.NONE);

        assertEquals(1, result.exitCode());
        assertEquals("ResourceInitializationError: unable to pull secrets or registry auth: token: refused",
                result.statusReason());
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void aJobWithSecretsDoesNotRunWithoutThem() {
        ContainerLifecycleManager lifecycleManager = pulledContainer();

        BatchRunResult result = secretsRunner(lifecycleManager, mock(ContainerBuilder.Builder.class, RETURNS_SELF),
                null).run(jobWithSecrets(), 1, JobSubnet.NONE);

        assertEquals(1, result.exitCode());
        verify(lifecycleManager, never()).create(any());
    }

    private BatchJob jobWithSecrets() {
        BatchContainerProperties container = new BatchContainerProperties();
        container.setSecrets(List.of(Map.of("name", "TOKEN", "valueFrom", "token")));
        BatchJob job = job();
        job.setContainerProperties(container);
        return job;
    }

    private ContainerLifecycleManager pulledContainer() {
        ContainerLifecycleManager lifecycleManager = pullingLifecycleManager();
        when(lifecycleManager.create(any())).thenReturn("container-id");
        return lifecycleManager;
    }

    private BatchDockerRunner secretsRunner(ContainerLifecycleManager lifecycleManager,
                                            ContainerBuilder.Builder builder, BatchJobSecrets secrets) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return new BatchDockerRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                batchConfig(), mock(ContainerDetector.class), null, null, BatchDockerRunner.RunTimer.SYSTEM, null,
                secrets, null, null, null);
    }

    @Test
    void aJobWithAJobRoleGetsItsSessionInPlaceOfThePlaceholderKeysUntilItsContainerIsGone() {
        BatchJobRoleCredentials roles = mock(BatchJobRoleCredentials.class);
        ContainerLifecycleManager lifecycleManager = removedAfterItsRun();
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        BatchRunResult result = roleRunner(lifecycleManager, builder, roles).run(jobWithRole(), 1, JobSubnet.NONE);

        assertEquals(0, result.exitCode());
        List<String> env = environmentOf(builder);
        assertEquals("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI=/v2/credentials/1",
                only(env, "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI"));
        assertTrue(env.stream().noneMatch(entry -> entry.startsWith("AWS_ACCESS_KEY_ID=")), env.toString());
        verify(builder).withLinkLocalIp("169.254.170.3");
        InOrder end = inOrder(lifecycleManager, roles);
        end.verify(lifecycleManager).stopAndRemove(eq("container-id"), any());
        end.verify(roles).revoke(anyString());
        end.verify(roles).releaseAddress(anyString());
    }

    @Test
    void aContainerThatDockerStillHasKeepsItsAddress() {
        BatchJobRoleCredentials roles = mock(BatchJobRoleCredentials.class);

        roleRunner(pulledContainer(), mock(ContainerBuilder.Builder.class, RETURNS_SELF), roles)
                .run(jobWithRole(), 1, JobSubnet.NONE);

        verify(roles).revoke(anyString());
        verify(roles, never()).releaseAddress(anyString());
    }

    /** The session token of one identity isn't put beside another's keys. */
    @Test
    void keysOfAJobsOwnAreNotMixedWithItsRoles() {
        BatchJobRoleCredentials roles = mock(BatchJobRoleCredentials.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        BatchJob job = jobWithRole();
        job.setResolvedEnvironment(List.of(new BatchKeyValue("AWS_ACCESS_KEY_ID", "own"),
                new BatchKeyValue("AWS_SECRET_ACCESS_KEY", "own")));
        BatchDockerRunner runner = roleRunner(pulledContainer(), builder, roles);
        Map<String, String> keys = Map.of("AWS_ACCESS_KEY_ID", "role", "AWS_SECRET_ACCESS_KEY", "role",
                "AWS_SESSION_TOKEN", "role");
        when(roles.provision(any(), anyString(), any(), any()))
                .thenReturn(new BatchJobRoleCredentials.JobCredentials(keys, null));

        runner.run(job, 1, JobSubnet.NONE);

        List<String> env = environmentOf(builder);
        assertEquals("AWS_ACCESS_KEY_ID=own", only(env, "AWS_ACCESS_KEY_ID"));
        assertTrue(env.stream().noneMatch(entry -> entry.startsWith("AWS_SESSION_TOKEN=")), env.toString());
    }

    @Test
    void aJobWhoseRoleCannotBeAssumedFailsWithTheReasonAndGetsNoContainer() {
        BatchJobRoleCredentials roles = mock(BatchJobRoleCredentials.class);
        ContainerLifecycleManager lifecycleManager = pulledContainer();
        BatchDockerRunner runner = roleRunner(lifecycleManager,
                mock(ContainerBuilder.Builder.class, RETURNS_SELF), roles);
        when(roles.provision(any(), anyString(), any(), any()))
                .thenThrow(new AwsException("ClientException", "ECS was unable to assume the role 'r'", 400));

        BatchRunResult result = runner.run(jobWithRole(), 1, JobSubnet.NONE);

        assertEquals(1, result.exitCode());
        assertEquals("ECS was unable to assume the role 'r'", result.statusReason());
        verify(lifecycleManager, never()).create(any());
    }

    /** The file system is asked for the job's own account, Region, role and VPC, and a refusal is the job's reason. */
    @Test
    void aJobWhoseFileSystemRefusesItFailsWithTheReasonAndGetsNoContainer() throws Exception {
        Ec2Service ec2 = mock(Ec2Service.class);
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-a");
        subnet.setVpcId("vpc-1");
        when(ec2.describeSubnets("eu-west-1", List.of("subnet-a"), Map.of())).thenReturn(List.of(subnet));
        EfsClientAccess access = mock(EfsClientAccess.class);
        AtomicReference<String> vpc = new AtomicReference<>();
        ArgumentCaptor<EfsClientAccess.Client> client = ArgumentCaptor.captor();
        when(access.require(client.capture(), eq("fs-1"), isNull())).thenAnswer(invocation -> {
            vpc.set(client.getValue().vpcId().get());
            throw new EfsClientAccess.MountRefusedException("mount.nfs4: access denied by server");
        });
        ContainerLifecycleManager lifecycleManager = pulledContainer();
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(
                mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        EmulatorConfig config = batchConfig();
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        BatchJobRoleCredentials roles = mock(BatchJobRoleCredentials.class);
        when(roles.provision(any(), anyString(), any(), any())).thenReturn(
                new BatchJobRoleCredentials.JobCredentials(Map.of(), null));
        BatchDockerRunner runner = new BatchDockerRunner(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class),
                new RegionResolver("us-east-1", "000000000000"), ec2, BatchDockerRunner.RunTimer.SYSTEM, null, null,
                roles, null, access);
        BatchJob job = jobWithRole();
        job.setAccountId("111122223333");
        job.setRegion("eu-west-1");
        job.getContainerProperties().setVolumes(List.of(Map.of("name", "shared", "efsVolumeConfiguration",
                Map.of("fileSystemId", "fs-1", "transitEncryption", "ENABLED", "authorizationConfig",
                        Map.of("iam", "ENABLED")))));
        job.getContainerProperties().setMountPoints(List.of(
                Map.of("sourceVolume", "shared", "containerPath", "/shared")));

        BatchRunResult result = runner.run(job, 1, JobSubnet.in("subnet-a", List.of()));

        assertEquals("ResourceInitializationError: failed to invoke EFS utils commands to set up EFS volumes: "
                + "mount.nfs4: access denied by server", result.statusReason());
        assertEquals(1, result.exitCode());
        assertEquals("111122223333", client.getValue().account());
        assertEquals("eu-west-1", client.getValue().region());
        assertEquals("arn:aws:iam::000000000000:role/job", client.getValue().roleArn());
        assertTrue(client.getValue().iam());
        assertEquals("vpc-1", vpc.get());
        verify(lifecycleManager, never()).create(any());
    }

    private BatchJob jobWithRole() {
        BatchContainerProperties container = new BatchContainerProperties();
        container.setJobRoleArn("arn:aws:iam::000000000000:role/job");
        BatchJob job = job();
        job.setContainerProperties(container);
        return job;
    }

    /** A container that Docker has until it is removed. */
    private ContainerLifecycleManager removedAfterItsRun() {
        ContainerLifecycleManager lifecycleManager = pulledContainer();
        DockerClient docker = lifecycleManager.getDockerClient();
        doAnswer(invocation -> {
            when(docker.inspectContainerCmd("container-id").exec()).thenThrow(new NotFoundException("gone"));
            return null;
        }).when(lifecycleManager).stopAndRemove(eq("container-id"), any());
        return lifecycleManager;
    }

    private BatchDockerRunner roleRunner(ContainerLifecycleManager lifecycleManager,
                                         ContainerBuilder.Builder builder, BatchJobRoleCredentials roles) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.of("jobs"));
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        when(roles.provision(any(), anyString(), eq("arn:aws:iam::000000000000:role/job"), eq(Optional.of("jobs"))))
                .thenReturn(new BatchJobRoleCredentials.JobCredentials(Map.of("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI",
                        "/v2/credentials/1"), "169.254.170.3"));
        return new BatchDockerRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                batchConfig(), mock(ContainerDetector.class), null, null, BatchDockerRunner.RunTimer.SYSTEM, null,
                null, roles, null, null);
    }

    private static List<String> environmentOf(ContainerBuilder.Builder builder) {
        ArgumentCaptor<List<String>> env = ArgumentCaptor.captor();
        verify(builder).withEnv(env.capture());
        return env.getValue();
    }

    private static String only(List<String> env, String name) {
        List<String> entries = env.stream().filter(entry -> entry.startsWith(name + "=")).toList();
        assertEquals(1, entries.size(), entries.toString());
        return entries.getFirst();
    }

    // Catches: a closed account's job runs on after the purge, another account's purge stops it, or a container of
    // another account, of another Floci or one Floci did not label goes with it.
    @Test
    void purgingAnAccountStopsItsJobAndRemovesItsContainersOnly() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager lifecycle = purgeLifecycle(docker);
        BatchDockerRunner runner = purgeRunner(lifecycle);
        AtomicBoolean stopped = new AtomicBoolean();
        doAnswer(invocation -> {
            stopped.set(true);
            return null;
        }).when(lifecycle).stopAndRemove(eq("container-id"), isNull());
        when(docker.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(137L);
        Container unlabeled = mock(Container.class);
        when(unlabeled.getId()).thenReturn("unlabeled");
        when(unlabeled.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "batch"));
        String owner = ContainerStorageHelper.ownerIdentity(batchConfig());
        Container stray = accountContainer("stray", "000000000000", owner);
        Container ofAnotherAccount = accountContainer("others", "111111111111", owner);
        Container ofAnotherFloci = accountContainer("another-floci", "000000000000", "another-floci/1");
        List<Container> listed = List.of(stray, ofAnotherAccount, ofAnotherFloci, unlabeled);
        when(docker.inspectContainerCmd("container-id").exec().getState().getRunning()).thenAnswer(look -> {
            // Listed only now: a container of a previous run would have been removed when this job started.
            listing(docker, listed);
            runner.purgeAccount("111111111111");
            verify(lifecycle, never()).stopAndRemove(anyString(), any());
            verify(lifecycle, never()).removeIfExistsStrict(anyString(), anyBoolean());
            runner.purgeAccount("000000000000");
            return !stopped.get();
        });

        BatchRunResult result = runner.run(job(), 1, JobSubnet.NONE);

        assertEquals(137, result.exitCode());
        verify(lifecycle).stopAndRemove("container-id", null);
        verify(lifecycle).removeIfExistsStrict("stray", true);
        verify(lifecycle, never()).removeIfExistsStrict(eq("others"), anyBoolean());
        verify(lifecycle, never()).removeIfExistsStrict(eq("another-floci"), anyBoolean());
        verify(lifecycle, never()).removeIfExistsStrict(eq("unlabeled"), anyBoolean());
    }

    // Catches: a purge while a job's container is being created is taken for finished, or the job goes on running.
    @Test
    void aPurgeWhileAJobsContainerIsBeingCreatedFailsAndIsDoneOnceTheJobHasStopped() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager lifecycle = purgeLifecycle(docker);
        BatchDockerRunner runner = purgeRunner(lifecycle);
        listing(docker, List.of());
        when(lifecycle.create(any())).thenAnswer(creating -> {
            assertThrows(IllegalStateException.class, () -> runner.purgeAccount("000000000000"));
            return "container-id";
        });

        BatchRunResult result = runner.run(job(), 1, JobSubnet.NONE);

        assertEquals(137, result.exitCode());
        assertEquals("Job terminated", result.reason());
        verify(lifecycle).stopAndRemove("container-id", null);
        runner.purgeAccount("000000000000");
        // A job handed over late starts no container either.
        BatchJob late = job();
        late.setJobId("job-2");
        assertEquals(137, runner.run(late, 1, JobSubnet.NONE).exitCode());
        verify(lifecycle, times(1)).create(any());
    }

    // Catches: a container that stays after the purge is taken for removed, so the purge is never tried again.
    @Test
    void aContainerThatCannotBeRemovedFailsThePurgeUntilItIsGone() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager lifecycle = purgeLifecycle(docker);
        BatchDockerRunner runner = purgeRunner(lifecycle);
        when(docker.inspectContainerCmd("container-id").exec().getState().getRunning()).thenReturn(false);
        when(docker.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);
        runner.run(job(), 1, JobSubnet.NONE);
        Container left = accountContainer("left", "000000000000", ContainerStorageHelper.ownerIdentity(batchConfig()));
        listing(docker, List.of(left));
        doThrow(new IllegalStateException("daemon busy")).doNothing().when(lifecycle)
                .removeIfExistsStrict("left", true);

        assertThrows(IllegalStateException.class, () -> runner.purgeAccount("000000000000"));
        runner.purgeAccount("000000000000");

        verify(lifecycle, times(2)).removeIfExistsStrict("left", true);
    }

    // Catches: a job handed to the runner after its account's purge starts a container nothing will ever remove.
    @Test
    void aJobOfAPurgedAccountStartsNoContainerUntilTheNextReset() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager lifecycle = purgeLifecycle(docker);
        BatchDockerRunner runner = purgeRunner(lifecycle);
        when(docker.inspectContainerCmd("container-id").exec().getState().getRunning()).thenReturn(false);
        when(docker.inspectContainerCmd("container-id").exec().getState().getExitCodeLong()).thenReturn(0L);

        runner.purgeAccount("000000000000");

        assertEquals(137, runner.run(job(), 1, JobSubnet.NONE).exitCode());
        verify(lifecycle, never()).create(any());
        runner.stopManagedContainers();
        assertEquals(0, runner.run(job(), 1, JobSubnet.NONE).exitCode());
        verify(lifecycle).create(any());
    }

    // Catches: a purge in a deployment that runs no Batch jobs asks for Docker, and never finishes without it.
    @Test
    void purgingAnAccountThatRanNoJobAsksNothingOfDocker() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        BatchDockerRunner runner = purgeRunner(purgeLifecycle(docker));

        runner.purgeAccount("000000000000");

        verify(docker, never()).listContainersCmd();
    }

    // Catches: a purge stops one node of a multi-node job and leaves the others running.
    @Test
    void purgingAnAccountStopsEveryNodeOfItsMultiNodeJob() throws Exception {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager lifecycle = purgeLifecycle(docker);
        BatchDockerRunner runner = purgeRunner(lifecycle);
        CountDownLatch containersStarted = new CountDownLatch(2);
        AtomicInteger containerSequence = new AtomicInteger();
        Set<String> stoppedContainers = ConcurrentHashMap.newKeySet();
        when(lifecycle.create(any())).thenAnswer(invocation -> "container-" + containerSequence.getAndIncrement());
        when(lifecycle.startCreated(anyString(), any())).thenAnswer(invocation -> {
            containersStarted.countDown();
            return new ContainerLifecycleManager.ContainerInfo(invocation.getArgument(0), Map.of());
        });
        for (int i = 0; i < 2; i++) {
            String containerId = "container-" + i;
            when(docker.inspectContainerCmd(containerId).exec().getState().getRunning())
                    .thenAnswer(invocation -> !stoppedContainers.contains(containerId));
            when(docker.inspectContainerCmd(containerId).exec().getState().getExitCodeLong()).thenReturn(137L);
            doAnswer(invocation -> {
                stoppedContainers.add(containerId);
                return null;
            }).when(lifecycle).stopAndRemove(eq(containerId), isNull());
        }
        BatchJob job = job();
        AtomicReference<BatchRunResult> firstResult = new AtomicReference<>();
        AtomicReference<BatchRunResult> secondResult = new AtomicReference<>();
        Thread firstThread = Thread.startVirtualThread(() ->
                firstResult.set(runner.run(job, 1, node(0), JobSubnet.NONE)));
        Thread secondThread = Thread.startVirtualThread(() ->
                secondResult.set(runner.run(job, 1, node(1), JobSubnet.NONE)));
        assertTrue(containersStarted.await(2, TimeUnit.SECONDS));

        runner.purgeAccount("000000000000");
        firstThread.join(2000);
        secondThread.join(2000);

        assertFalse(firstThread.isAlive());
        assertFalse(secondThread.isAlive());
        assertEquals(137, firstResult.get().exitCode());
        assertEquals(137, secondResult.get().exitCode());
        verify(lifecycle).stopAndRemove("container-0", null);
        verify(lifecycle).stopAndRemove("container-1", null);
    }

    private ContainerLifecycleManager purgeLifecycle(DockerClient docker) {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        return lifecycleManager;
    }

    private BatchDockerRunner purgeRunner(ContainerLifecycleManager lifecycleManager) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return new BatchDockerRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                batchConfig(), mock(ContainerDetector.class), null, null);
    }

    // A listing of its own: a deep stub chain that ran before (the job's leftover sweep) keeps answering for it.
    private static void listing(DockerClient docker, List<Container> containers) {
        ListContainersCmd command = mock(ListContainersCmd.class, RETURNS_SELF);
        when(command.exec()).thenReturn(containers);
        when(docker.listContainersCmd()).thenReturn(command);
    }

    private Container accountContainer(String id, String accountId, String owner) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.SERVICE_LABEL, "batch",
                ContainerStorageHelper.OWNER_LABEL, owner,
                ContainerStorageHelper.ACCOUNT_LABEL, accountId));
        return container;
    }

    private static Map<String, String> withoutRunLabel(Map<String, String> labels) {
        Map<String, String> rest = new HashMap<>(labels);
        rest.remove(BatchDockerRunner.RUN_LABEL);
        return rest;
    }

    private static EmulatorConfig batchConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.BatchServiceConfig batch = mock(EmulatorConfig.BatchServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.batch()).thenReturn(batch);
        when(batch.dockerNetwork()).thenReturn(Optional.empty());
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        when(services.iam()).thenReturn(iam);
        when(config.port()).thenReturn(4566);
        when(config.hostname()).thenReturn(Optional.empty());
        return config;
    }

    private BatchDockerRunner runner(EmulatorConfig config, ContainerDetector detector) {
        return new BatchDockerRunner(
                mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class),
                config,
                detector,
                null,
                null);
    }

    private EmulatorConfig config(Optional<String> hostname) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(hostname);
        return config;
    }
}
