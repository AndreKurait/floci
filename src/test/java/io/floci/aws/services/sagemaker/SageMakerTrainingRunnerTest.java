package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testing.DockerArchiveUploadFixture;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.UnenforcedS3Access;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A state reset runs the container teardown, which shuts the worker pool down, then
 * {@code clear()}, and {@code afterReset()} last, even when the wipe or a {@code clear()}
 * failed. Shutdown runs only the teardown.
 */
class SageMakerTrainingRunnerTest {

    @Test
    void teardownStopsThePoolAndAfterResetRestoresIt() {
        SageMakerTrainingRunner runner = runner();
        assertTrue(runner.acceptsWork());

        runner.stopManagedContainers();
        assertFalse(runner.acceptsWork());

        // A reset whose wipe threw skips clear(); afterReset() alone must bring the pool back.
        runner.afterReset();
        assertTrue(runner.acceptsWork());
        runner.afterReset();
        assertTrue(runner.acceptsWork());

        runner.stopManagedContainers();
    }

    @Test
    void trainingJobsSubmittedAfterAResetStillRun() throws InterruptedException {
        SageMakerTrainingRunner runner = runner();
        runner.stopManagedContainers();
        runner.clear();
        runner.afterReset();

        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "after-reset";
        job.region = "us-east-1";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");

        // The mocked Docker helpers fail the run at once, and every run that executes reports its
        // outcome, so the report proves the new pool accepted and ran the work.
        runAndAwait(runner, job);
    }

    @Test
    void environmentOfTheRequestReachesTheContainerAndKeepsFlocisOwnVariables() throws InterruptedException {
        EmulatorConfig config = StateDirectories.config();
        when(config.port()).thenReturn(4566);
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.services().sagemaker().dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.create(any(ContainerSpec.class))).thenThrow(new IllegalStateException("not started"));
        SageMakerTrainingRunner runner = new SageMakerTrainingRunner(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)), lifecycle,
                mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class), mock(ServiceRoleS3Access.class),
                JacksonConfig.jsonMapper(), mock(SageMakerGpuResolver.class));
        String arn = "arn:aws:sagemaker:us-east-1:000000000000:training-job/env-job";
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "env-job";
        job.trainingJobArn = arn;
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
        job.environment = Map.of("MODE", "dev", "TRAINING_JOB_NAME", "other", "AWS_ENDPOINT_URL", "http://other");

        runAndAwait(runner, job);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).create(spec.capture());
        String endpoint = "http://host.docker.internal:4566";
        assertEquals(List.of("AWS_ACCESS_KEY_ID=test", "AWS_DEFAULT_REGION=us-east-1", "AWS_ENDPOINT_URL=" + endpoint,
                "AWS_REGION=us-east-1", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=test",
                "FLOCI_ENDPOINT=" + endpoint, "MODE=dev", "SAGEMAKER_REGION=us-east-1", "TRAINING_JOB_ARN=" + arn,
                "TRAINING_JOB_NAME=env-job"), spec.getValue().env().stream().sorted().toList());
    }

    @Test
    void aTrainingImageIsPulledWithTheJobsRoleAndCreatedWithTheCredentials() throws InterruptedException {
        AuthConfig credentials = new AuthConfig().withRegistryAddress("registry.example").withPassword("per-pull");
        Supplier<AuthConfig> source = () -> credentials;
        ContainerSpec spec = new ContainerSpec("example/train:1");
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createWithCredentials(spec, null, source)).thenThrow(new IllegalStateException("stop"));
        SageMakerImagePullService imagePulls = mock(SageMakerImagePullService.class);
        TrainingJobResource job = pullingJob();
        when(imagePulls.pull(eq("000000000000"), eq("arn:aws:iam::000000000000:role/train"), eq(job.trainingJobArn),
                eq("example/train:1"), any())).thenAnswer(invocation -> {
                    Function<Supplier<AuthConfig>, String> create = invocation.getArgument(4);
                    return create.apply(source);
                });

        runAndAwait(pullingRunner(lifecycleManager, spec, imagePulls), job);

        verify(lifecycleManager).createWithCredentials(spec, null, source);
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void aTrainingJobWhoseImagePullIsDeniedFailsWithTheReasonAndCreatesNoContainer() throws InterruptedException {
        ContainerSpec spec = new ContainerSpec("example/train:1");
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        SageMakerImagePullService imagePulls = mock(SageMakerImagePullService.class);
        TrainingJobResource job = pullingJob();
        when(imagePulls.pull(anyString(), any(), anyString(), anyString(), any())).thenThrow(new AwsException(
                "AccessDeniedException", "Unable to pull image: The execution role is unavailable", 403));

        runAndAwait(pullingRunner(lifecycleManager, spec, imagePulls), job);

        assertEquals("Failed", job.trainingJobStatus);
        assertTrue(job.failureReason.contains("execution role is unavailable"), job.failureReason);
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).createWithCredentials(any(), any(), any());
    }

    // Catches: a training job in a VPC taken for one in none, which every VPC's private listeners admit.
    @Test
    void aTrainingContainerSaysWhichVpcItsJobIsIn() throws InterruptedException {
        ContainerSpec spec = new ContainerSpec("example/train:1");
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        TrainingJobResource job = pullingJob();
        job.vpcConfig = Map.of("Subnets", List.of("subnet-1"), "SecurityGroupIds", List.of("sg-1"));

        runAndAwait(new SageMakerTrainingRunner(containerBuilder, mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), StateDirectories.config(),
                mock(ContainerDetector.class), mock(ServiceRoleS3Access.class), JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class), mock(SageMakerImagePullService.class)), job);

        verify(builder).inVpcOf("000000000000", "us-east-1", null, List.of("subnet-1"), List.of("sg-1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTrainingContainerGetsNoPlaceholderKeysAndNoInstanceMetadataUnderIamEnforcement(boolean iamEnforced)
            throws InterruptedException {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        EmulatorConfig config = StateDirectories.config();
        when(config.services().iam().enforcementEnabled()).thenReturn(iamEnforced);
        SageMakerTrainingRunner runner = new SageMakerTrainingRunner(containerBuilder,
                mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class), config,
                mock(ContainerDetector.class), mock(ServiceRoleS3Access.class), JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class));
        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch reported = new CountDownLatch(1);
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "keyless";
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
        job.environment = Map.of("AWS_ACCESS_KEY_ID", "OWN", "AWS_EC2_METADATA_DISABLED", "false");
        doAnswer(invocation -> {
            reported.countDown();
            return true;
        }).when(service).updateTrainingJob(job);

        runner.runAsync(job, service);

        assertTrue(reported.await(5, TimeUnit.SECONDS));
        ArgumentCaptor<List<String>> env = ArgumentCaptor.captor();
        verify(specBuilder).withEnv(env.capture());
        assertEquals(!iamEnforced, env.getValue().contains("AWS_ACCESS_KEY_ID=test"), env.getValue().toString());
        assertEquals(!iamEnforced, env.getValue().contains("AWS_SESSION_TOKEN=test"), env.getValue().toString());
        assertEquals(iamEnforced, env.getValue().contains("AWS_EC2_METADATA_DISABLED=true"), env.getValue().toString());
        // The keys a request gives its container are its owner's choice.
        assertEquals(iamEnforced, env.getValue().contains("AWS_ACCESS_KEY_ID=OWN"), env.getValue().toString());
        runner.stopManagedContainers();
    }

    // Catches: a closed account's training containers stay up, or another account's, another Floci's, an endpoint's or
    // an unlabelled container goes with them.
    @Test
    void purgingAnAccountRemovesItsTrainingContainersOnly() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        fixture.run(fixture.job(ACCOUNT));
        String owner = ContainerStorageHelper.ownerIdentity(fixture.config);
        Container unlabelled = mock(Container.class);
        when(unlabelled.getId()).thenReturn("unlabelled");
        when(unlabelled.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "sagemaker"));
        fixture.listing(List.of(
                container("own", ACCOUNT, owner, "training"),
                container("of-another-account", "111111111111", owner, "training"),
                container("of-another-floci", ACCOUNT, "another-floci/1", "training"),
                container("endpoint", ACCOUNT, owner, "endpoint"),
                unlabelled));

        fixture.runner.purgeAccount(ACCOUNT);

        verify(fixture.lifecycle).removeIfExistsStrict("own", true);
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("of-another-account"), anyBoolean());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("of-another-floci"), anyBoolean());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("endpoint"), anyBoolean());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("unlabelled"), anyBoolean());
        fixture.runner.stopManagedContainers();
    }

    // Catches: the labels a run gives its container are not the ones a purge looks for, so nothing is ever removed.
    @Test
    void aContainerATrainingRunLabelledIsTheOneAPurgeOfItsAccountRemoves() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        fixture.run(fixture.job(ACCOUNT));
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(fixture.specBuilder).withLabels(labels.capture());
        Container created = mock(Container.class);
        when(created.getId()).thenReturn("created");
        when(created.getLabels()).thenReturn(labels.getValue());
        fixture.listing(List.of(created));

        fixture.runner.purgeAccount(ACCOUNT);

        verify(fixture.lifecycle).removeIfExistsStrict("created", true);
        fixture.runner.stopManagedContainers();
    }

    // Catches: a container that stays after the purge is taken for removed, so the purge is never tried again.
    @Test
    void aContainerThatCannotBeRemovedFailsThePurgeUntilItIsGone() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        fixture.run(fixture.job(ACCOUNT));
        fixture.listing(List.of(container("left", ACCOUNT, ContainerStorageHelper.ownerIdentity(fixture.config),
                "training")));
        doThrow(new IllegalStateException("daemon busy")).doNothing().when(fixture.lifecycle)
                .removeIfExistsStrict("left", true);

        assertThrows(IllegalStateException.class, () -> fixture.runner.purgeAccount(ACCOUNT));
        fixture.runner.purgeAccount(ACCOUNT);

        verify(fixture.lifecycle, times(2)).removeIfExistsStrict("left", true);
        fixture.runner.stopManagedContainers();
    }

    // Catches: a purge while a training job's container is being created is taken for finished, and the run goes on
    // to train in a container nothing will remove.
    @Test
    void aPurgeWhileATrainingJobIsRunningFailsAndTheRunBringsUpNothingMore() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        fixture.listing(List.of());
        AtomicReference<IllegalStateException> purgeFailure = new AtomicReference<>();
        when(fixture.lifecycle.create(any())).thenAnswer(creating -> {
            try {
                fixture.runner.purgeAccount(ACCOUNT);
            } catch (IllegalStateException expected) {
                // This run is still going, so the purge has to fail and be tried again.
                purgeFailure.set(expected);
            }
            return "container-id";
        });
        TrainingJobResource job = fixture.job(ACCOUNT);

        fixture.run(job);

        assertNotNull(purgeFailure.get());
        assertEquals("Failed", job.trainingJobStatus);
        assertTrue(job.failureReason.contains("closed"), job.failureReason);
        verify(fixture.lifecycle).stopAndRemove("container-id", null);
        verify(fixture.lifecycle, never()).startCreated(any(), any());
        fixture.runner.purgeAccount(ACCOUNT);
        fixture.runner.stopManagedContainers();
    }

    // Catches: a run ends while the purge lists the containers and its own container stays, so neither the listing nor
    // a look at the runs after it shows anything left, and the purge is never tried again.
    @Test
    void aRunThatEndsWhileThePurgeListsTheContainersFailsThePurge() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch listed = new CountDownLatch(1);
        when(fixture.lifecycle.create(any())).thenAnswer(create -> {
            creating.countDown();
            assertTrue(listed.await(5, TimeUnit.SECONDS));
            return "late";
        });
        fixture.listing(() -> {
            listed.countDown();
            fixture.awaitEnd(ACCOUNT);
            return List.of();
        });
        fixture.runner.runAsync(fixture.job(ACCOUNT), fixture.service);
        assertTrue(creating.await(5, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, () -> fixture.runner.purgeAccount(ACCOUNT));

        // The mocked removal by the run left it there: the purge that is tried again finds it.
        fixture.listing(List.of(container("late", ACCOUNT, ContainerStorageHelper.ownerIdentity(fixture.config),
                "training")));
        fixture.runner.purgeAccount(ACCOUNT);
        verify(fixture.lifecycle).removeIfExistsStrict("late", true);
        fixture.runner.stopManagedContainers();
    }

    // Catches: the purge of one account fails, or waits, because another account's training job is running.
    @Test
    void aPurgeOfAnotherAccountLeavesATrainingRunAlone() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        AtomicReference<IllegalStateException> purgeFailure = new AtomicReference<>();
        when(fixture.lifecycle.create(any())).thenAnswer(creating -> {
            try {
                fixture.runner.purgeAccount("111111111111");
            } catch (IllegalStateException failed) {
                purgeFailure.set(failed);
            }
            throw new IllegalStateException("stop after the purge");
        });

        fixture.run(fixture.job(ACCOUNT));

        assertNull(purgeFailure.get());
        fixture.runner.stopManagedContainers();
    }

    // Catches: a training job handed over after its account's purge starts a container nothing will ever remove.
    @Test
    void aTrainingJobOfAPurgedAccountStartsNoContainerUntilTheNextReset() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        fixture.runner.purgeAccount(ACCOUNT);
        TrainingJobResource late = fixture.job(ACCOUNT);

        fixture.run(late);

        assertEquals("Failed", late.trainingJobStatus);
        verify(fixture.lifecycle, never()).create(any());
        fixture.runner.stopManagedContainers();
        fixture.runner.afterReset();
        fixture.run(fixture.job(ACCOUNT));
        verify(fixture.lifecycle).create(any());
        fixture.runner.stopManagedContainers();
    }

    // Catches: a purge in a deployment that runs no training jobs asks for Docker, and never finishes without it.
    @Test
    void purgingAnAccountThatRanNoTrainingJobAsksNothingOfDocker() {
        PurgeFixture fixture = new PurgeFixture();

        fixture.runner.purgeAccount(ACCOUNT);

        verifyNoInteractions(fixture.docker);
    }

    // Catches: a training job removes the container of another account's or Region's job of the same name as it starts.
    @Test
    void sameNamedTrainingJobsOfOtherAccountsOrRegionsGetContainersOfTheirOwn() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        TrainingJobResource otherRegion = fixture.job(ACCOUNT);
        otherRegion.region = "eu-west-1";

        fixture.run(fixture.job(ACCOUNT));
        fixture.run(fixture.job("111111111111"));
        fixture.run(otherRegion);

        ArgumentCaptor<String> created = ArgumentCaptor.captor();
        verify(fixture.specBuilder, times(3)).withName(created.capture());
        assertEquals(3, Set.copyOf(created.getAllValues()).size(), created.getAllValues().toString());
        ArgumentCaptor<String> replaced = ArgumentCaptor.captor();
        verify(fixture.lifecycle, atLeastOnce())
                .removeIfFlociCreatedExistsStrict(replaced.capture(), eq(true), any());
        assertEquals(created.getAllValues(), replaced.getAllValues().stream()
                .filter(name -> name.startsWith("floci-aws-")).toList());
        fixture.runner.stopManagedContainers();
    }

    // Catches: a training job that removes the container in which another Floci trains a job of the same name.
    @Test
    void anotherFlocisContainerUnderTheTrainingJobsNameStaysAndFailsTheJob() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        TrainingJobResource job = fixture.job(ACCOUNT);
        String name = SageMakerTrainingRunner.containerName(fixture.config, ACCOUNT, "us-east-1", "purged");
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "sagemaker");
        SharedDaemon.asks(fixture.lifecycle, docker);

        fixture.run(job);

        assertEquals("Failed", job.trainingJobStatus);
        assertTrue(job.failureReason.contains(name + ": name held by a container Floci did not create"),
                job.failureReason);
        verify(docker, never()).removeContainerCmd(any());
        verify(fixture.lifecycle, never()).create(any());
        verify(fixture.lifecycle, never()).removeIfExists(any());
        fixture.runner.stopManagedContainers();
    }

    // Catches: stopping one account's training job stops the container of another account's job of the same name, whose
    // outcome is then taken for a stop and never reported.
    @Test
    void stoppingOneOfTwoSameNamedTrainingJobsLeavesTheOther() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenReturn("container-id");
        AtomicBoolean stoppedTheOther = new AtomicBoolean();
        doAnswer(stop -> {
            stoppedTheOther.set(true);
            return null;
        }).when(fixture.lifecycle).stopAndRemove("container-id", null);
        AtomicBoolean leftAlone = new AtomicBoolean();
        // The run asks for the client to copy the job's input into the container it has just created.
        when(fixture.lifecycle.getDockerClient()).thenAnswer(copying -> {
            fixture.runner.stop(fixture.job("111111111111"));
            leftAlone.set(!stoppedTheOther.get());
            throw new IllegalStateException("stop after the other job's stop");
        });
        TrainingJobResource job = fixture.job(ACCOUNT);

        fixture.run(job);

        assertTrue(leftAlone.get());
        assertEquals("Failed", job.trainingJobStatus);
        assertEquals("stop after the other job's stop", job.failureReason);
        fixture.runner.stopManagedContainers();
    }

    // Catches: the container logs of a training job are written to the default account's log group, not the job's.
    @Test
    void theLogsOfATrainingJobGoToTheLogGroupOfItsAccount() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenReturn("container-id");
        new DockerArchiveUploadFixture(fixture.docker, "container-id");
        InspectContainerResponse exited = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(exited.getState().getRunning()).thenReturn(false);
        when(exited.getState().getExitCodeLong()).thenReturn(1L);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(exited);
        when(fixture.docker.inspectContainerCmd("container-id")).thenReturn(inspect);
        TrainingJobResource job = fixture.job("111111111111");
        job.trainingJobArn = "arn:aws:sagemaker:us-east-1:111111111111:training-job/purged";
        job.roleArn = "arn:aws:iam::111111111111:role/train";

        fixture.run(job);

        verify(fixture.logStreamer).attachForAccount(eq("111111111111"), eq("container-id"),
                eq("/aws/sagemaker/TrainingJobs"), eq("purged/algo-1"), eq("us-east-1"), anyString());
        // Its role needs logs:CreateLogStream and logs:PutLogEvents, which only a streamer that writes as it asks for.
        verify(fixture.logStreamer).writingAs(new ContainerLogSink.Writer("111111111111", job.roleArn,
                "sagemaker.amazonaws.com", job.trainingJobArn));
        assertEquals("Failed", job.trainingJobStatus);
        fixture.runner.stopManagedContainers();
    }

    // Catches: a job stopped while its container is being created training on to its end, or not ending.
    @Test
    void aStopThatComesWhileTheContainerIsBeingCreatedEndsTheRunWithoutStartingIt() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        TrainingJobResource job = fixture.job(ACCOUNT);
        CountDownLatch created = new CountDownLatch(1);
        when(fixture.lifecycle.create(any())).thenAnswer(invocation -> {
            fixture.runner.stop(job);
            created.countDown();
            return "container-id";
        });
        new DockerArchiveUploadFixture(fixture.docker, "container-id");
        InspectContainerResponse running = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(running.getState().getRunning()).thenReturn(true);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(running);
        when(fixture.docker.inspectContainerCmd("container-id")).thenReturn(inspect);
        try {
            fixture.runner.runAsync(job, fixture.service);
            assertTrue(created.await(5, TimeUnit.SECONDS));

            fixture.awaitEnd(ACCOUNT);

            verify(fixture.lifecycle).stopAndRemove("container-id", null);
            verify(fixture.lifecycle, never()).startCreated(any(), any());
            verify(fixture.service).updateTrainingJob(job);
            assertEquals("Stopped", job.trainingJobStatus);
        } finally {
            fixture.runner.stopManagedContainers();
        }
    }

    // Catches: a stop that comes before the run has begun being forgotten, and the job training on to its end.
    @Test
    void aStopThatComesBeforeTheRunBeginsCreatesNoContainer() throws Exception {
        PurgeFixture fixture = new PurgeFixture();
        TrainingJobResource job = fixture.job(ACCOUNT);
        try {
            fixture.runner.stop(job);

            fixture.runner.runAsync(job, fixture.service, 0).get(5, TimeUnit.SECONDS);

            verify(fixture.lifecycle, never()).create(any());
            verify(fixture.service).updateTrainingJob(job);
            assertEquals("Stopped", job.trainingJobStatus);
        } finally {
            fixture.runner.stopManagedContainers();
        }
    }

    // Catches: a job stopped as its run is ending being relabeled failed, or the stop staying in the runner for good.
    @Test
    void aStopThatComesAsTheRunIsEndingEndsTheJobAsStopped() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenReturn("container-id");
        new DockerArchiveUploadFixture(fixture.docker, "container-id");
        InspectContainerResponse exited = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(exited.getState().getRunning()).thenReturn(false);
        when(exited.getState().getExitCodeLong()).thenReturn(1L);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(exited);
        when(fixture.docker.inspectContainerCmd("container-id")).thenReturn(inspect);
        TrainingJobResource job = fixture.job(ACCOUNT);
        AtomicBoolean stopAsked = new AtomicBoolean();
        // The run removes its container only once it has found the exit code.
        doAnswer(removal -> {
            if (stopAsked.compareAndSet(false, true)) {
                fixture.runner.stop(job);
            }
            return null;
        }).when(fixture.lifecycle).stopAndRemove("container-id", null);

        fixture.run(job);

        assertTrue(stopAsked.get());
        assertEquals("Stopped", job.trainingJobStatus);
        assertNull(job.failureReason);
        assertFalse(fixture.runner.stopPending(job));
        fixture.runner.stopManagedContainers();
    }

    // Catches: the stops asked for the training jobs of a purged account staying in the runner for good.
    @Test
    void aPurgeDropsTheStopsAskedForTheJobsOfItsAccountAndNoOthers() {
        PurgeFixture fixture = new PurgeFixture();
        TrainingJobResource purged = fixture.job(ACCOUNT);
        TrainingJobResource other = fixture.job("111111111111");
        fixture.runner.stop(purged);
        fixture.runner.stop(other);

        fixture.runner.purgeAccount(ACCOUNT);

        assertFalse(fixture.runner.stopPending(purged));
        assertTrue(fixture.runner.stopPending(other));
        fixture.runner.stopManagedContainers();
    }

    @Test
    void aJobPastItsTimeLimitEndsStoppedWithItsModel() throws Exception {
        StoppableRun run = new StoppableRun();
        run.job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 1);

        run.start();
        run.awaitEnd();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertEquals("MaxRuntimeExceeded", run.job.secondaryStatus);
        assertNull(run.job.failureReason);
        run.assertModelSavedAfterAGracefulStop();
    }

    @Test
    void aJobThatFinishesAtItsTimeLimitIsCompleted() throws Exception {
        StoppableRun run = new StoppableRun();
        run.job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 1);
        // The container ends as its second is over, before the limit is looked at.
        when(run.state.getRunning()).thenAnswer(state -> {
            long left = run.job.trainingStartTime + 1000 - System.currentTimeMillis();
            if (left > 100) {
                return true;
            }
            Thread.sleep(Math.max(left, 0));
            run.saveModel();
            return false;
        });
        when(run.state.getExitCodeLong()).thenReturn(0L);

        run.start();
        run.awaitEnd();

        assertEquals("Completed", run.job.trainingJobStatus);
        assertEquals("s3://bucket/output/purged/output/model.tar.gz", run.job.modelArtifactsS3ModelArtifacts);
        verify(run.fixture.lifecycle, never()).stop(any(), anyInt());
    }

    @Test
    void aContainerThatCannotBeStoppedDoesNotPublishItsModel() throws Exception {
        StoppableRun run = new StoppableRun();
        run.job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 1);
        when(run.fixture.lifecycle.stop("container-id", 120)).thenReturn(false);

        run.start();
        run.awaitEnd();

        assertEquals("Failed", run.job.trainingJobStatus);
        assertEquals("Could not stop the training container", run.job.failureReason);
        assertNull(run.job.modelArtifactsS3ModelArtifacts);
        verify(run.fixture.s3, never()).write(any(), any(), any(), any(), any(byte[].class), any(), any());
        verify(run.fixture.lifecycle).stopAndRemove(eq("container-id"), any());
    }

    @Test
    void aRequestedStopEndsStoppedWithTheModel() throws Exception {
        StoppableRun run = new StoppableRun();

        run.startAndStop();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertEquals("Stopped", run.job.secondaryStatus);
        run.assertModelSavedAfterAGracefulStop();
    }

    @Test
    void aRequestedStopWhoseModelCannotBeSavedIsNotAFailure() throws Exception {
        StoppableRun run = new StoppableRun();
        doThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist", 404)).when(run.fixture.s3)
                .write(any(), any(), any(), any(), any(byte[].class), any(), any());

        run.startAndStop();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertNull(run.job.failureReason);
        assertNull(run.job.modelArtifactsS3ModelArtifacts);
        verify(run.fixture.lifecycle).stopAndRemove(eq("container-id"), any());
    }

    // Catches: a model read from a container that Floci's own stop is removing, which can be half of one.
    @Test
    void aJobWhoseContainerFlociRemovesWhileItStopsSavesNoModel() throws Exception {
        StoppableRun run = new StoppableRun();
        when(run.fixture.lifecycle.stop("container-id", 120)).thenAnswer(stop -> {
            run.fixture.runner.stopManagedContainers();
            return true;
        });

        run.startAndStop();

        assertNull(run.job.modelArtifactsS3ModelArtifacts);
        verify(run.fixture.s3, never()).write(any(), any(), any(), any(), any(byte[].class), any(), any());
    }

    /** A job whose container runs until it is stopped and leaves one file in /opt/ml/model. */
    private static final class StoppableRun {
        private final PurgeFixture fixture = new PurgeFixture();
        private final TrainingJobResource job = fixture.job(ACCOUNT);
        private final CountDownLatch training = new CountDownLatch(1);
        private final InspectContainerResponse.ContainerState state =
                mock(InspectContainerResponse.ContainerState.class);
        private final CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);

        private StoppableRun() throws Exception {
            job.outputDataConfig = Map.of("S3OutputPath", "s3://bucket/output");
            when(fixture.lifecycle.create(any())).thenReturn("container-id");
            new DockerArchiveUploadFixture(fixture.docker, "container-id");
            InspectContainerResponse running = mock(InspectContainerResponse.class);
            when(running.getState()).thenReturn(state);
            when(state.getRunning()).thenReturn(true);
            InspectContainerCmd inspect = mock(InspectContainerCmd.class);
            when(inspect.exec()).thenReturn(running);
            when(fixture.docker.inspectContainerCmd("container-id")).thenReturn(inspect);
            ByteArrayOutputStream model = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(model)) {
                SageMakerEndpointManager.addFile(tar, "model/weights", new byte[] {1});
            }
            when(copy.exec()).thenReturn(new ByteArrayInputStream(model.toByteArray()));
            when(fixture.lifecycle.stop("container-id", 120)).thenAnswer(stop -> {
                saveModel();
                return true;
            });
            doAnswer(update -> {
                if ("Training".equals(job.secondaryStatus)) {
                    training.countDown();
                }
                return true;
            }).when(fixture.service).updateTrainingJob(job);
        }

        /** What a container does as it ends: until then its folder has no model. */
        private void saveModel() {
            when(fixture.docker.copyArchiveFromContainerCmd("container-id", "/opt/ml/model")).thenReturn(copy);
        }

        private void start() throws InterruptedException {
            fixture.runner.runAsync(job, fixture.service);
            assertTrue(training.await(5, TimeUnit.SECONDS));
        }

        private void startAndStop() throws InterruptedException {
            start();
            fixture.runner.stop(job);
            awaitEnd();
        }

        private void awaitEnd() throws InterruptedException {
            try {
                fixture.awaitEnd(ACCOUNT);
            } finally {
                fixture.runner.stopManagedContainers();
            }
        }

        private void assertModelSavedAfterAGracefulStop() {
            InOrder order = inOrder(fixture.lifecycle, fixture.s3);
            order.verify(fixture.lifecycle).stop("container-id", 120);
            order.verify(fixture.s3).write(any(), eq("us-east-1"), eq("bucket"),
                    eq("output/purged/output/model.tar.gz"), any(byte[].class), eq("application/x-tar"), any());
            order.verify(fixture.lifecycle).stopAndRemove(eq("container-id"), any());
            assertEquals("s3://bucket/output/purged/output/model.tar.gz", job.modelArtifactsS3ModelArtifacts);
        }
    }

    private static final String ACCOUNT = "000000000000";

    private static Container container(String id, String accountId, String owner, String component) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.SERVICE_LABEL, "sagemaker",
                ContainerStorageHelper.OWNER_LABEL, owner,
                ContainerStorageHelper.ACCOUNT_LABEL, accountId,
                ContainerStorageHelper.COMPONENT_LABEL, component));
        return container;
    }

    /** A runner over fakes, whose Docker client lists the containers a test sets. */
    private static final class PurgeFixture {
        private final DockerClient docker = mock(DockerClient.class);
        private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        private final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class, RETURNS_SELF);
        private final ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        private final EmulatorConfig config = StateDirectories.config();
        private final SageMakerService service = mock(SageMakerService.class);
        private final ServiceRoleS3Access s3 = mock(ServiceRoleS3Access.class);
        private final SageMakerTrainingRunner runner;

        private PurgeFixture() {
            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
            when(lifecycle.getDockerClient()).thenReturn(docker);
            DockerArchiveUploadFixture.holdsNothing(docker, "container-id");
            runner = new SageMakerTrainingRunner(containerBuilder, lifecycle, logStreamer, config,
                    mock(ContainerDetector.class), s3, JacksonConfig.jsonMapper(),
                    mock(SageMakerGpuResolver.class));
        }

        private TrainingJobResource job(String accountId) {
            TrainingJobResource job = new TrainingJobResource();
            job.trainingJobName = "purged";
            job.region = "us-east-1";
            job.accountId = accountId;
            job.algorithmSpecification = Map.of("TrainingImage", "example/train:1");
            return job;
        }

        // A listing of its own: the client is a plain mock, so the command a test sets is what every listing gets.
        private void listing(List<Container> containers) {
            listing(() -> containers);
        }

        private void listing(Callable<List<Container>> containers) {
            ListContainersCmd command = mock(ListContainersCmd.class, RETURNS_SELF);
            when(command.exec()).thenAnswer(list -> containers.call());
            when(docker.listContainersCmd()).thenReturn(command);
        }

        /** Runs the job and waits until its run has ended, which is just after it publishes its outcome. */
        private void run(TrainingJobResource job) throws InterruptedException {
            CountDownLatch reported = new CountDownLatch(1);
            doAnswer(invocation -> {
                reported.countDown();
                return true;
            }).when(service).updateTrainingJob(job);
            runner.runAsync(job, service);
            assertTrue(reported.await(5, TimeUnit.SECONDS));
            awaitEnd(job.accountId);
        }

        private void awaitEnd(String accountId) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (runner.isRunning(accountId)) {
                assertTrue(System.nanoTime() < deadline, "the run did not end");
                Thread.sleep(5);
            }
        }
    }

    private static TrainingJobResource pullingJob() {
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "pulled";
        job.trainingJobArn = "arn:aws:sagemaker:us-east-1:000000000000:training-job/pulled";
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.roleArn = "arn:aws:iam::000000000000:role/train";
        job.algorithmSpecification = Map.of("TrainingImage", "example/train:1");
        return job;
    }

    private static SageMakerTrainingRunner pullingRunner(ContainerLifecycleManager lifecycleManager,
                                                         ContainerSpec spec, SageMakerImagePullService imagePulls) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        return new SageMakerTrainingRunner(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                StateDirectories.config(), mock(ContainerDetector.class), mock(ServiceRoleS3Access.class),
                JacksonConfig.jsonMapper(), mock(SageMakerGpuResolver.class), imagePulls);
    }

    private static void runAndAwait(SageMakerTrainingRunner runner, TrainingJobResource job)
            throws InterruptedException {
        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch reported = new CountDownLatch(1);
        doAnswer(invocation -> {
            reported.countDown();
            return true;
        }).when(service).updateTrainingJob(job);
        runner.runAsync(job, service);
        assertTrue(reported.await(5, TimeUnit.SECONDS));
        runner.stopManagedContainers();
    }

    @Test
    void trainingInputIncludesEveryObjectUnderTheChannelPrefix(@TempDir Path directory) throws Exception {
        S3Service s3 = channelStorage(directory);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 1005; i++) {
            String name = "part-%04d".formatted(i);
            s3.putObject("bucket", "many/" + name, new byte[]{1}, "text/plain", Map.of());
            expected.add("opt/ml/input/data/train/" + name);
        }
        s3.putObject("bucket", "other/file", new byte[]{2}, "text/plain", Map.of());

        DockerArchiveUploadFixture uploads = copyChannel(s3, "many/");

        List<String> actual = channelInputEntries(uploads.completed.getFirst());
        assertEquals(expected, actual);
    }

    @Test
    void trainingInputWritesS3ConsoleFolderObjectsAsDirectories(@TempDir Path directory) throws Exception {
        S3Service s3 = channelStorage(directory);
        // The S3 console creates a folder as a 0-byte object whose key ends in "/".
        s3.putObject("bucket", "many/sub/", new byte[0], "application/octet-stream", Map.of());
        s3.putObject("bucket", "many/sub/part-1", new byte[]{1}, "text/plain", Map.of());

        DockerArchiveUploadFixture uploads = copyChannel(s3, "many/");

        List<String> actual = channelInputEntries(uploads.completed.getFirst());
        assertEquals(List.of("opt/ml/input/data/train/sub/", "opt/ml/input/data/train/sub/part-1"), actual);
    }

    @Test
    void trainingInputKeepsTheChannelDirectoryForAnEmptyConsoleFolder(@TempDir Path directory) throws Exception {
        S3Service s3 = channelStorage(directory);
        s3.putObject("bucket", "many/sub/", new byte[0], "application/octet-stream", Map.of());

        DockerArchiveUploadFixture uploads = copyChannel(s3, "many/");

        assertEquals(List.of("opt/ml/input/data/train/sub/"),
                channelInputEntries(uploads.completed.getFirst()));
    }

    @Test
    void trainingInputRejectsDuplicatePathsBeyondTheFirstThousandKeys(@TempDir Path directory) {
        S3Service s3 = channelStorage(directory);
        s3.putObject("bucket", "input", new byte[]{1}, "text/plain", Map.of());
        for (int i = 0; i < 999; i++) {
            s3.putObject("bucket", "input/" + i, new byte[]{2}, "text/plain", Map.of());
        }
        s3.putObject("bucket", "input/input", new byte[]{3}, "text/plain", Map.of());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> copyChannel(s3, "input"));
        assertTrue(error.getMessage().contains("train/input"));
    }

    private static List<String> channelInputEntries(byte[] tarBytes) throws Exception {
        List<String> names = new ArrayList<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(tarBytes))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.getName().startsWith("opt/ml/input/data/")) {
                    names.add(entry.getName());
                }
            }
        }
        return names;
    }

    @Test
    void failureReasonIsTheFailureFileRatherThanTheLog() throws Exception {
        assertEquals("column y is missing",
                failureReason(new ByteArrayInputStream(failureArchive("column y is missing\n")), "some warning\n"));
    }

    @Test
    void failureReasonIsTheFirst1024CharactersOfTheFailureFile() throws Exception {
        String kept = "a".repeat(1023) + "\uD83D\uDE00";

        assertEquals(kept, failureReason(new ByteArrayInputStream(failureArchive(kept + "tail")), "some warning\n"));
    }

    @Test
    void failureReasonKeepsCharactersWholeWhenEachTakesFourBytes() throws Exception {
        String emoji = "\uD83D\uDE00";

        // The leading letter puts the end of the bytes that are read inside an emoji.
        assertEquals("a" + emoji.repeat(1023), failureReason(
                new ByteArrayInputStream(failureArchive("a" + emoji.repeat(2000))), "some warning\n"));
    }

    @Test
    void onlyTheStartOfAHugeFailureFileIsTakenIntoMemory() throws Exception {
        byte[] archive = failureArchive("x".repeat(1024 * 1024));
        ByteArrayInputStream stream = new ByteArrayInputStream(archive);

        assertEquals("x".repeat(1024), failureReason(stream, "some warning\n"));
        int read = archive.length - stream.available();
        assertTrue(read < 64 * 1024, "read " + read + " bytes");
    }

    @Test
    void failureReasonIsTheLogWithoutAFailureFile() {
        assertEquals("some warning", failureReason(
                new NotFoundException("Could not find the file /opt/ml/output/failure"), "some warning\n"));
        assertEquals("Container exited with code 3", failureReason(
                new NotFoundException("Could not find the file /opt/ml/output/failure"), ""));
    }

    @Test
    void failureReasonIsTheLogWhenTheFailureFileIsBlank() throws Exception {
        assertEquals("some warning",
                failureReason(new ByteArrayInputStream(failureArchive("")), "some warning\n"));
        assertEquals("some warning",
                failureReason(new ByteArrayInputStream(failureArchive(" \n")), "some warning\n"));
    }

    @Test
    void failureReasonIsTheLogWhenTheFailureFileCannotBeRead() {
        assertEquals("some warning", failureReason(new DockerException("daemon error", 500), "some warning\n"));
        // An archive that ends inside its first header.
        assertEquals("some warning",
                failureReason(new ByteArrayInputStream(new byte[]{1, 2, 3}), "some warning\n"));
    }

    private static String failureReason(ByteArrayInputStream archive, String stderr) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenReturn(archive);
        return failureReason(copy, stderr);
    }

    private static String failureReason(RuntimeException copyFailure, String stderr) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenThrow(copyFailure);
        return failureReason(copy, stderr);
    }

    /** The reason for a container that exited with code 3, wrote {@code stderr} and answers {@code copy} for the file. */
    private static String failureReason(CopyArchiveFromContainerCmd copy, String stderr) {
        DockerClient docker = mock(DockerClient.class);
        when(docker.copyArchiveFromContainerCmd("container", "/opt/ml/output/failure")).thenReturn(copy);
        LogContainerCmd logs = mock(LogContainerCmd.class, RETURNS_SELF);
        when(docker.logContainerCmd("container")).thenReturn(logs);
        when(logs.exec(any())).thenAnswer(reading -> {
            ResultCallback<Frame> reader = reading.getArgument(0);
            reader.onNext(new Frame(StreamType.STDERR, stderr.getBytes(StandardCharsets.UTF_8)));
            reader.onComplete();
            return reader;
        });
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        SageMakerTrainingRunner runner = runner(lifecycle, mock(ServiceRoleS3Access.class));
        try {
            return runner.readFailure("container", 3);
        } finally {
            runner.stopManagedContainers();
        }
    }

    private static byte[] failureArchive(String content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            SageMakerEndpointManager.addFile(tar, "failure", content.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static S3Service channelStorage(Path directory) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().services().s3().mode()).thenReturn(Optional.of("memory"));
        S3Service s3 = new S3Service(new InMemoryStorageFactory("000000000000"), config,
                null, null, null, null, null, new RegionResolver("us-east-1", "000000000000"),
                JacksonConfig.jsonMapper(), null);
        s3.createBucket("bucket", "us-east-1");
        return s3;
    }

    private static DockerArchiveUploadFixture copyChannel(S3Service s3, String prefix) throws Exception {
        DockerClient docker = mock(DockerClient.class);
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, "container");
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        DockerArchiveUploadFixture.holdsNothing(docker, "container");
        SageMakerTrainingRunner runner = runner(lifecycle, UnenforcedS3Access.over(s3));
        TrainingJobResource job = new TrainingJobResource();
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.inputDataConfig = List.of(Map.of("ChannelName", "train", "DataSource",
                Map.of("S3DataSource", Map.of("S3Uri", "s3://bucket/" + prefix))));
        try {
            runner.copyTrainingInput("container", job, 0);
        } finally {
            runner.stopManagedContainers();
        }
        return uploads;
    }

    private static SageMakerTrainingRunner runner() {
        return runner(mock(ContainerLifecycleManager.class), mock(ServiceRoleS3Access.class));
    }

    private static SageMakerTrainingRunner runner(ContainerLifecycleManager lifecycle, ServiceRoleS3Access s3Access) {
        return new SageMakerTrainingRunner(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerLogStreamer.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), s3Access, JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class));
    }
}
