package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointConfigResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Training jobs stored as going on when Floci stopped, and what becomes of them once it is started again. */
class SageMakerTrainingJobRestartTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String JOB = "forecast";
    private static final String KEY = REGION + "::" + JOB;
    private static final String NO_CONTAINER =
            "Floci has no container of the training job any more, so its exit code is not known";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = StateDirectories.config();
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class, RETURNS_SELF);
    private final ServiceRoleS3Access s3 = mock(ServiceRoleS3Access.class);
    private final List<String> storedStatuses = new CopyOnWriteArrayList<>();
    private final AccountAwareStorageBackend<TrainingJobResource> jobs = new AccountAwareStorageBackend<>(
            new InMemoryStorage<String, TrainingJobResource>() {
                @Override
                public void put(String key, TrainingJobResource job) {
                    storedStatuses.add(job.trainingJobStatus);
                    super.put(key, job);
                }
            }, null, ACCOUNT);
    private final SageMakerTrainingRunner runner;
    private final SageMakerService service;
    private DockerClient docker;

    SageMakerTrainingJobRestartTest() {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString()))
                .thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        runner = new SageMakerTrainingRunner(containerBuilder, lifecycle, logStreamer, config,
                mock(ContainerDetector.class), s3, mapper, mock(SageMakerGpuResolver.class));
        service = new SageMakerService(new InMemoryStorage<String, ModelResource>(),
                new InMemoryStorage<String, EndpointConfigResource>(), new InMemoryStorage<String, EndpointResource>(),
                jobs, new RegionResolver(REGION, ACCOUNT), mapper, mock(SageMakerEndpointManager.class), runner);
    }

    @AfterEach
    void stopRuns() {
        runner.stopManagedContainers();
    }

    // Catches: a job whose container ended while Floci was down staying InProgress for ever.
    @ParameterizedTest
    @CsvSource({
            "0, Completed, , s3://artifacts/runs/forecast/output/model.tar.gz",
            "3, Failed, out of memory, "})
    void aJobWhoseContainerHasEndedEndsAsItsExitCodeSays(long exitCode, String status, String reason,
                                                         String artifacts) throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(ACCOUNT);
        when(container.getRunning()).thenReturn(false);
        when(container.getExitCodeLong()).thenReturn(exitCode);
        TrainingJobResource job = training(ACCOUNT);

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals(status, ended.trainingJobStatus, ended.failureReason);
        assertEquals(status, ended.secondaryStatus);
        assertEquals(reason, ended.failureReason);
        assertEquals(artifacts, ended.modelArtifactsS3ModelArtifacts);
        assertTrue(ended.trainingEndTime >= job.trainingStartTime);
        verify(lifecycle).stopAndRemove(eq(SharedDaemon.HELD_ID), any());
    }

    // Catches: a job whose container is gone staying InProgress for ever, or taken for one that exited.
    @Test
    void aJobWhoseContainerIsGoneFailsAndSaysSo() throws Exception {
        daemon(SharedDaemon.holding("someone-elses", Map.of()));
        training(ACCOUNT);

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Failed", ended.trainingJobStatus);
        assertEquals(NO_CONTAINER, ended.failureReason);
        verify(lifecycle, never()).create(any());
    }

    // Catches: a job reported failed because Floci stopped after removing its container and before storing its end.
    @ParameterizedTest
    @CsvSource({"s3://artifacts/model.tar.gz, , Completed", ", out of memory, Failed"})
    void aJobWhoseRunStoredHowItEndedBeforeItsContainerWentEndsThatWay(String artifacts, String reason,
                                                                       String status) throws Exception {
        daemon(SharedDaemon.holding("someone-elses", Map.of()));
        TrainingJobResource job = training(ACCOUNT);
        job.modelArtifactsS3ModelArtifacts = artifacts;
        job.failureReason = reason;

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals(status, ended.trainingJobStatus);
        assertEquals(reason, ended.failureReason);
    }

    // Catches: a job whose container still trains being ended or trained anew, or its later end being missed.
    @Test
    void aJobWhoseContainerStillRunsIsFollowedToItsEndInItsOwnAccount() throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(OTHER_ACCOUNT);
        when(container.getRunning()).thenReturn(true, true, false);
        when(container.getExitCodeLong()).thenReturn(0L);
        TrainingJobResource job = training(OTHER_ACCOUNT);
        // A record saved before jobs carried their account: the account it is stored under owns it.
        job.accountId = null;
        long started = job.trainingStartTime;

        service.restorePersistedRuntime();

        verify(logStreamer, timeout(5000)).attachFromNowForAccount(OTHER_ACCOUNT, SharedDaemon.HELD_ID,
                "/aws/sagemaker/TrainingJobs", JOB + "/algo-1", REGION, "sagemaker:" + JOB);
        TrainingJobResource ended = awaitEnd(OTHER_ACCOUNT);
        assertEquals("Completed", ended.trainingJobStatus, ended.failureReason);
        assertEquals(started, ended.trainingStartTime);
        verify(lifecycle, never()).create(any());
    }

    // Catches: a restart giving a job its whole MaxRuntimeInSeconds again.
    @Test
    void theTimeOfAJobCountsFromItsFirstStart() throws Exception {
        when(ownContainer(ACCOUNT).getRunning()).thenReturn(true);
        TrainingJobResource job = training(ACCOUNT);
        job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 30);
        job.trainingStartTime = System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(31);

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Failed", ended.trainingJobStatus);
        assertEquals("Training job exceeded StoppingCondition.MaxRuntimeInSeconds", ended.failureReason);
        verify(lifecycle).stopAndRemove(eq(SharedDaemon.HELD_ID), any());
    }

    // Catches: a job ended because Docker did not answer at once, or no longer followed after that.
    @Test
    void aJobStaysAsItIsUntilDockerSaysHowItsContainerIs() throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(ACCOUNT);
        when(container.getRunning()).thenReturn(false);
        when(container.getExitCodeLong()).thenReturn(0L);
        InspectContainerCmd inspection = docker.inspectContainerCmd(SharedDaemon.HELD_ID);
        InspectContainerResponse answer = inspection.exec();
        AtomicReference<String> meanwhile = new AtomicReference<>();
        TrainingJobResource job = training(ACCOUNT);
        when(inspection.exec()).thenThrow(new IllegalStateException("connection refused")).thenAnswer(second -> {
            meanwhile.set(job.trainingJobStatus);
            return answer;
        });

        service.restorePersistedRuntime();

        assertEquals("Completed", awaitEnd(ACCOUNT).trainingJobStatus);
        assertEquals("InProgress", meanwhile.get());
    }

    // Catches: Floci stopping again while Docker does not answer ending the job, which its next start can still follow.
    @Test
    void aJobDockerSaidNothingOfStaysForTheNextStart() throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(ACCOUNT);
        when(container.getRunning()).thenReturn(false);
        when(container.getExitCodeLong()).thenReturn(0L);
        InspectContainerCmd inspection = docker.inspectContainerCmd(SharedDaemon.HELD_ID);
        InspectContainerResponse answer = inspection.exec();
        CountDownLatch asked = new CountDownLatch(1);
        training(ACCOUNT);
        when(inspection.exec()).thenAnswer(first -> {
            asked.countDown();
            throw new IllegalStateException("connection refused");
        });
        service.restorePersistedRuntime();
        assertTrue(asked.await(5, TimeUnit.SECONDS));

        runner.stopManagedContainers();
        awaitNoRun();

        assertEquals(List.of("InProgress"), storedStatuses);
        assertEquals("InProgress", jobs.getForAccount(ACCOUNT, KEY).orElseThrow().trainingJobStatus);
        doReturn(answer).when(inspection).exec();
        runner.afterReset();
        service.restorePersistedRuntime();
        assertEquals("Completed", awaitEnd(ACCOUNT).trainingJobStatus);
    }

    // Catches: a job whose container Floci's own stop removes, as docker restart does, giving no word of why it failed.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aJobThatFlociStopsWithItsContainerFailsAndSaysSo(boolean takenUp) throws Exception {
        // A run removes what has the job's name before it creates its container.
        when(ownContainer(ACCOUNT, takenUp ? containerName(ACCOUNT) : "created-by-the-run").getRunning())
                .thenReturn(true);
        TrainingJobResource job = training(ACCOUNT);
        if (takenUp) {
            service.restorePersistedRuntime();
            verify(logStreamer, timeout(5000)).attachFromNowForAccount(any(), any(), any(), any(), any(), any());
        } else {
            doReturn(SharedDaemon.HELD_ID).when(lifecycle).create(any());
            runner.runAsync(job, service);
            verify(logStreamer, timeout(5000)).attachForAccount(any(), any(), any(), any(), any(), any());
        }

        runner.stopManagedContainers();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Failed", ended.trainingJobStatus);
        assertEquals("Floci stopped while the training job was running", ended.failureReason);
        verify(lifecycle, atLeastOnce()).stopAndRemove(SharedDaemon.HELD_ID, null);
        int stored = storedStatuses.size();
        runner.afterReset();
        service.restorePersistedRuntime();
        assertFalse(runner.isRunning(ACCOUNT));
        assertEquals(stored, storedStatuses.size());
    }

    // Catches: a copied data directory letting one Floci end, or wait for, the container of another.
    @Test
    void theContainerOfAnotherFlociIsLeftAlone() throws Exception {
        daemon(SharedDaemon.holdingAnotherFlocis(containerName(ACCOUNT), "sagemaker"));
        training(ACCOUNT);

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Failed", ended.trainingJobStatus);
        assertEquals(NO_CONTAINER, ended.failureReason);
        verify(lifecycle, never()).stopAndRemove(any(), any());
    }

    // Catches: StopTrainingJob reaching another Floci's container by the ID a copied record names.
    @Test
    void aStopLeavesTheContainerOfAnotherFlociAlone() throws Exception {
        daemon(SharedDaemon.holdingAnotherFlocis(containerName(ACCOUNT), "sagemaker"));
        training(ACCOUNT);

        service.stopTrainingJob(mapper.createObjectNode().put("TrainingJobName", JOB), REGION);

        assertEquals("Stopped", jobs.getForAccount(ACCOUNT, KEY).orElseThrow().trainingJobStatus);
        verify(lifecycle, never()).stopAndRemove(any(), any());
    }

    // Catches: a memory run on the files of a state directory ending the training a Floci on that directory takes up.
    @Test
    void theContainerOfAJobReadFromSeedFilesStaysForTheFlociOfItsDirectory() throws Exception {
        when(config.storage().mode()).thenReturn("memory");
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.ownedIdentityLabels(config, "sagemaker", JOB,
                ACCOUNT, REGION));
        labels.put(ContainerStorageHelper.STATE_LABEL, "the-directory");
        daemon(SharedDaemon.holding(containerName(ACCOUNT), labels));
        TrainingJobResource job = training(ACCOUNT);
        runner.stop(job);
        runner.clear();

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Failed", ended.trainingJobStatus);
        assertEquals(NO_CONTAINER, ended.failureReason);
        verify(lifecycle, never()).stopAndRemove(any(), any());
        verify(docker, never()).logContainerCmd(any());
    }

    // Catches: a job that had not begun to train staying InProgress for ever, or being run long after it was asked for.
    @Test
    void aJobThatHadNotBegunToTrainFailsAndSaysSo() throws Exception {
        daemon(SharedDaemon.holding("someone-elses", Map.of()));
        starting();

        service.restorePersistedRuntime();

        assertNotBegun(awaitEnd(ACCOUNT));
        verify(lifecycle, never()).stopAndRemove(any(), any());
    }

    // Catches: a container that was created and never started, whose exit code is 0, taken for a finished training.
    @Test
    void theContainerOfAJobThatHadNotBegunToTrainIsRemoved() throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(ACCOUNT);
        when(container.getStatus()).thenReturn("created");
        when(container.getRunning()).thenReturn(false);
        when(container.getExitCodeLong()).thenReturn(0L);
        starting();

        service.restorePersistedRuntime();

        assertNotBegun(awaitEnd(ACCOUNT));
        verify(lifecycle).stopAndRemove(SharedDaemon.HELD_ID, null);
    }

    private void assertNotBegun(TrainingJobResource ended) {
        assertEquals("Failed", ended.trainingJobStatus);
        assertEquals("Floci stopped before the training began", ended.failureReason);
        assertEquals(0, ended.trainingStartTime);
        verify(lifecycle, never()).create(any());
    }

    // Catches: a second container beside one that was started just before Floci stopped, which no record names yet.
    @Test
    void aContainerItsRecordDoesNotNameYetIsFoundByItsName() throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(ACCOUNT);
        when(container.getStatus()).thenReturn("running");
        when(container.getStartedAt()).thenReturn("2026-12-30T10:00:00.5Z");
        when(container.getRunning()).thenReturn(true, false);
        when(container.getExitCodeLong()).thenReturn(0L);
        starting();

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Completed", ended.trainingJobStatus, ended.failureReason);
        assertEquals(Instant.parse("2026-12-30T10:00:00.5Z").toEpochMilli(), ended.trainingStartTime);
        assertEquals(SharedDaemon.HELD_ID, ended.containerId);
        verify(lifecycle, never()).create(any());
    }

    // Catches: a stop that Floci's own stop cut short leaving the container training, or the job failed or stopping.
    @Test
    void aJobThatWasBeingStoppedIsStopped() throws Exception {
        when(ownContainer(ACCOUNT).getRunning()).thenReturn(true);
        training(ACCOUNT);
        service.stopTrainingJob(mapper.createObjectNode().put("TrainingJobName", JOB), REGION);
        assertEquals(List.of("InProgress", "Stopping", "Stopped"), storedStatuses);
        TrainingJobResource job = jobs.getForAccount(ACCOUNT, KEY).orElseThrow();
        job.trainingJobStatus = "Stopping";
        job.secondaryStatus = "Stopping";
        runner.clear();

        service.restorePersistedRuntime();

        TrainingJobResource ended = awaitEnd(ACCOUNT);
        assertEquals("Stopped", ended.trainingJobStatus);
        assertNull(ended.failureReason);
        verify(lifecycle, times(2)).stopAndRemove(SharedDaemon.HELD_ID, null);
    }

    // Catches: a stop asked for while Docker does not answer leaving the container training.
    @Test
    void theContainerOfAJobStoppedWhileDockerWasSilentIsRemovedOnceItAnswers() throws Exception {
        when(ownContainer(ACCOUNT).getRunning()).thenReturn(true);
        InspectContainerCmd inspection = docker.inspectContainerCmd(SharedDaemon.HELD_ID);
        InspectContainerResponse answer = inspection.exec();
        training(ACCOUNT);
        doThrow(new IllegalStateException("connection refused")).when(inspection).exec();
        service.restorePersistedRuntime();

        service.stopTrainingJob(mapper.createObjectNode().put("TrainingJobName", JOB), REGION);
        verify(lifecycle, never()).stopAndRemove(any(), any());
        doReturn(answer).when(inspection).exec();

        assertEquals("Stopped", awaitEnd(ACCOUNT).trainingJobStatus);
        verify(lifecycle).stopAndRemove(SharedDaemon.HELD_ID, null);
        assertFalse(runner.stopPending(jobs.getForAccount(ACCOUNT, KEY).orElseThrow()));
    }

    // Catches: StopTrainingJob not reaching the container of a job that was taken up again.
    @Test
    void aJobTakenUpAgainCanBeStopped() throws Exception {
        InspectContainerResponse.ContainerState container = ownContainer(ACCOUNT);
        when(container.getRunning()).thenReturn(true);
        training(ACCOUNT);
        doAnswer(stop -> {
            when(container.getRunning()).thenReturn(false);
            when(container.getExitCodeLong()).thenReturn(143L);
            return null;
        }).when(lifecycle).stopAndRemove(SharedDaemon.HELD_ID, null);
        service.restorePersistedRuntime();
        verify(logStreamer, timeout(5000)).attachFromNowForAccount(any(), any(), any(), any(), any(), any());

        service.stopTrainingJob(mapper.createObjectNode().put("TrainingJobName", JOB), REGION);
        awaitNoRun();

        TrainingJobResource stopped = jobs.getForAccount(ACCOUNT, KEY).orElseThrow();
        assertEquals("Stopped", stopped.trainingJobStatus);
        assertNull(stopped.failureReason);
    }

    // Catches: a job that ended before the restart being run, or written, again.
    @ParameterizedTest
    @ValueSource(strings = {"Completed", "Failed", "Stopped"})
    void aJobThatHadEndedStaysAsItIs(String status) {
        daemon(SharedDaemon.holding("someone-elses", Map.of()));
        training(ACCOUNT).trainingJobStatus = status;

        service.restorePersistedRuntime();

        assertEquals(1, storedStatuses.size());
        assertFalse(runner.isRunning(ACCOUNT));
        assertEquals(status, jobs.getForAccount(ACCOUNT, KEY).orElseThrow().trainingJobStatus);
    }

    private void daemon(DockerClient daemon) {
        docker = daemon;
        when(lifecycle.getDockerClient()).thenReturn(daemon);
        SharedDaemon.asks(lifecycle, daemon);
        when(daemon.copyArchiveFromContainerCmd(SharedDaemon.HELD_ID, "/opt/ml/model").exec())
                .thenReturn(new ByteArrayInputStream(new byte[1024]));
        LogContainerCmd log = mock(LogContainerCmd.class, RETURNS_SELF);
        when(daemon.logContainerCmd(SharedDaemon.HELD_ID)).thenReturn(log);
        when(log.exec(any())).thenAnswer(reading -> {
            ResultCallback<Frame> lines = reading.getArgument(0);
            lines.onNext(new Frame(StreamType.STDERR, "out of memory\n".getBytes(StandardCharsets.UTF_8)));
            lines.onComplete();
            return lines;
        });
    }

    /** The state of the container this Floci started for the job of {@code account}, which the daemon still has. */
    private InspectContainerResponse.ContainerState ownContainer(String account) {
        return ownContainer(account, containerName(account));
    }

    private InspectContainerResponse.ContainerState ownContainer(String account, String name) {
        daemon(SharedDaemon.holding(name, ContainerStorageHelper.ownedIdentityLabels(config, "sagemaker", JOB, account,
                REGION)));
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        InspectContainerResponse held = docker.inspectContainerCmd(SharedDaemon.HELD_ID).exec();
        when(held.getState()).thenReturn(state);
        when(state.getStatus()).thenReturn("running");
        return state;
    }

    private String containerName(String account) {
        return SageMakerTrainingRunner.containerName(config, account, REGION, JOB);
    }

    /** Stores the job as a run that trains leaves it. */
    private TrainingJobResource training(String account) {
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = JOB;
        job.trainingJobArn = "arn:aws:sagemaker:us-east-1:" + account + ":training-job/" + JOB;
        job.roleArn = "arn:aws:iam::" + account + ":role/train";
        job.region = REGION;
        job.accountId = account;
        job.trainingJobStatus = "InProgress";
        job.secondaryStatus = "Training";
        job.algorithmSpecification = Map.of("TrainingImage", "example/train:1");
        job.outputDataConfig = Map.of("S3OutputPath", "s3://artifacts/runs");
        job.creationTime = System.currentTimeMillis() - 2000;
        job.trainingStartTime = job.creationTime + 1000;
        job.containerId = SharedDaemon.HELD_ID;
        jobs.putForAccount(account, KEY, job);
        return job;
    }

    /** Stores the job as one that waits for its container leaves it. */
    private void starting() {
        TrainingJobResource job = training(ACCOUNT);
        job.containerId = null;
        job.trainingStartTime = 0;
        job.secondaryStatus = "Starting";
    }

    private TrainingJobResource awaitEnd(String account) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            TrainingJobResource job = jobs.getForAccount(account, KEY).orElseThrow();
            if (List.of("Completed", "Failed", "Stopped").contains(job.trainingJobStatus)) {
                awaitNoRun();
                return job;
            }
            assertTrue(System.nanoTime() < deadline, "the job is still " + job.trainingJobStatus);
            Thread.sleep(5);
        }
    }

    private void awaitNoRun() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (runner.isRunning(ACCOUNT) || runner.isRunning(OTHER_ACCOUNT)) {
            assertTrue(System.nanoTime() < deadline, "the run did not end");
            Thread.sleep(5);
        }
    }
}
