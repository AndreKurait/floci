package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch reported = new CountDownLatch(1);
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "after-reset";
        job.region = "us-east-1";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
        // A latch rather than verify(timeout): updateTrainingJob is synchronized, and a timed
        // verify holds the mock's monitor while it polls, blocking the very call it waits for.
        doAnswer(invocation -> {
            reported.countDown();
            return true;
        }).when(service).updateTrainingJob(job);
        runner.runAsync(job, service);

        // The mocked Docker helpers fail the run at once, and every run that executes reports its
        // outcome, so the report proves the new pool accepted and ran the work.
        assertTrue(reported.await(5, TimeUnit.SECONDS));
        runner.stopManagedContainers();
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
                mock(ContainerLogStreamer.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), mock(S3Service.class), JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class), mock(SageMakerImagePullService.class)), job);

        verify(builder).inVpcOf("000000000000", "us-east-1", null, List.of("subnet-1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTrainingContainerGetsNoPlaceholderKeysAndNoInstanceMetadataUnderIamEnforcement(boolean iamEnforced)
            throws InterruptedException {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(iamEnforced);
        SageMakerTrainingRunner runner = new SageMakerTrainingRunner(containerBuilder,
                mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class), config,
                mock(ContainerDetector.class), mock(S3Service.class), JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class));
        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch reported = new CountDownLatch(1);
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "keyless";
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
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
        runner.stopManagedContainers();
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
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class), mock(S3Service.class),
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

    private static SageMakerTrainingRunner runner() {
        return new SageMakerTrainingRunner(mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), mock(S3Service.class), JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class));
    }
}
