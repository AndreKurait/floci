package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.model.AuthConfig;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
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
// One test serves /ping on a port it holds for the test's length.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerEndpointManagerTest {

    @Test
    void teardownStopsThePoolAndAfterResetRestoresIt() {
        SageMakerEndpointManager manager = manager();
        assertTrue(manager.acceptsWork());

        manager.stopManagedContainers();
        assertFalse(manager.acceptsWork());

        // A reset whose wipe threw skips clear(); afterReset() alone must bring the pool back.
        manager.afterReset();
        assertTrue(manager.acceptsWork());
        manager.afterReset();
        assertTrue(manager.acceptsWork());

        manager.stopManagedContainers();
    }

    @Test
    void endpointStartsSubmittedAfterAResetStillRun() throws InterruptedException {
        SageMakerEndpointManager manager = manager();
        manager.stopManagedContainers();
        manager.clear();
        manager.afterReset();

        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch published = new CountDownLatch(1);
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "after-reset";
        endpoint.region = "us-east-1";
        // A latch rather than verify(timeout): finalizeEndpointStart is synchronized, and a timed
        // verify holds the mock's monitor while it polls, blocking the very call it waits for.
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);
        manager.startEndpointAsync(endpoint, service);

        // The mocked service has no model for the endpoint, so the start fails at once, and every
        // start that executes publishes its outcome: the publish proves the new pool ran the work.
        assertTrue(published.await(5, TimeUnit.SECONDS));
        manager.stopManagedContainers();
    }

    // Catches: an endpoint's container without its io.floci.service label, which leaves it outside
    // floci.docker.service-max-containers.sagemaker and its ResourceLimitExceeded error.
    @Test
    void anEndpointContainerCarriesTheSageMakerServiceLabel() throws InterruptedException {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                config, mock(ContainerDetector.class), mock(S3Service.class));
        SageMakerService service = mock(SageMakerService.class);
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "labelled";
        endpoint.region = "us-east-1";
        endpoint.accountId = "000000000000";
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", "example/serve:1");
        model.vpcConfig = Map.of("Subnets", List.of("subnet-1", "subnet-2"), "SecurityGroupIds", List.of("sg-1"));
        when(service.modelForEndpoint(endpoint)).thenReturn(model);
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);

        manager.startEndpointAsync(endpoint, service);

        assertTrue(published.await(5, TimeUnit.SECONDS));
        verify(specBuilder).withLabels(argThat(labels -> "sagemaker".equals(labels.get("io.floci.service"))
                && "labelled".equals(labels.get("io.floci.resource-id"))));
        verify(specBuilder).inVpcOf("000000000000", "us-east-1", null, List.of("subnet-1", "subnet-2"));
        String name = SageMakerEndpointManager.containerName(config, "000000000000", "us-east-1", "labelled");
        verify(lifecycleManager).removeIfExists(name);
        verify(specBuilder).withName(name);
        manager.stopManagedContainers();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEndpointContainerGetsNoPlaceholderKeysAndNoInstanceMetadataUnderIamEnforcement(boolean iamEnforced)
            throws InterruptedException {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(iamEnforced);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                config, mock(ContainerDetector.class), mock(S3Service.class));
        SageMakerService service = mock(SageMakerService.class);
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "keyless";
        endpoint.region = "us-east-1";
        endpoint.accountId = "000000000000";
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", "example/serve:1");
        when(service.modelForEndpoint(endpoint)).thenReturn(model);
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);

        manager.startEndpointAsync(endpoint, service);

        assertTrue(published.await(5, TimeUnit.SECONDS));
        ArgumentCaptor<List<String>> env = ArgumentCaptor.captor();
        verify(specBuilder).withEnv(env.capture());
        assertEquals(!iamEnforced, env.getValue().contains("AWS_ACCESS_KEY_ID=test"), env.getValue().toString());
        assertEquals(!iamEnforced, env.getValue().contains("AWS_SESSION_TOKEN=test"), env.getValue().toString());
        assertEquals(iamEnforced, env.getValue().contains("AWS_EC2_METADATA_DISABLED=true"), env.getValue().toString());
        manager.stopManagedContainers();
    }

    /** #5664: endpoints of one name in two accounts or Regions get containers of their own. */
    @Test
    void sameNamedEndpointsOfOtherAccountsOrRegionsGetContainersOfTheirOwn() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        Set<String> names = Set.of(
                SageMakerEndpointManager.containerName(config, "111111111111", "us-east-1", "ep"),
                SageMakerEndpointManager.containerName(config, "222222222222", "us-east-1", "ep"),
                SageMakerEndpointManager.containerName(config, "111111111111", "eu-west-1", "ep"));

        assertEquals(3, names.size());
    }

    /** Two endpoints of one name in two accounts are tracked apart: stopping one leaves the other's container. */
    @Test
    void stoppingOneOfTwoSameNamedEndpointsLeavesTheOthersContainer() throws Exception {
        HttpServer ping = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ping.createContext("/ping", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        ping.start();
        try {
            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(lifecycleManager.create(any())).thenReturn("container-of-111", "container-of-222",
                    "container-of-333");
            when(lifecycleManager.startCreated(anyString(), any())).thenAnswer(invocation -> new ContainerInfo(
                    invocation.getArgument(0), Map.of(8080, new EndpointInfo("127.0.0.1", ping.getAddress().getPort()))));
            SageMakerEndpointManager manager = new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                    mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class), mock(S3Service.class));
            SageMakerService service = mock(SageMakerService.class);
            ModelResource model = new ModelResource();
            model.primaryContainer.put("Image", "example/serve:1");
            when(service.modelForEndpoint(any())).thenReturn(model);
            for (String account : List.of("111111111111", "222222222222", "333333333333")) {
                CountDownLatch published = new CountDownLatch(1);
                doAnswer(invocation -> {
                    published.countDown();
                    return true;
                }).when(service).finalizeEndpointStart(any());
                manager.startEndpointAsync(sharedNameEndpoint(account), service);
                assertTrue(published.await(5, TimeUnit.SECONDS));
            }

            manager.stopEndpoint(sharedNameEndpoint("111111111111"));

            verify(lifecycleManager).stopAndRemove("container-of-111", null);
            verify(lifecycleManager, never()).stopAndRemove(eq("container-of-222"), any());
            SideBySideStops stops = new SideBySideStops(2);
            doAnswer(stops).when(lifecycleManager).stopAndRemove(anyString(), any());
            manager.stopManagedContainers();
            stops.assertBegunTogether();
            verify(lifecycleManager).stopAndRemove("container-of-222", null);
            verify(lifecycleManager).stopAndRemove("container-of-333", null);
        } finally {
            ping.stop(0);
        }
    }

    /** The stored record of an endpoint named "shared" while it starts, before a container is recorded on it. */
    private static EndpointResource sharedNameEndpoint(String accountId) {
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "shared";
        endpoint.region = "us-east-1";
        endpoint.accountId = accountId;
        return endpoint;
    }

    /** A crash can leave a container no record names; stopping the endpoint removes it by the endpoint's name. */
    @Test
    void stoppingAnEndpointNoContainerIsRecordedForRemovesItsContainerByName() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(mock(ContainerBuilder.class),
                lifecycleManager, config, mock(ContainerDetector.class), mock(S3Service.class));
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "leftover";
        endpoint.region = "us-east-1";
        endpoint.accountId = "111111111111";

        manager.stopEndpoint(endpoint);

        verify(lifecycleManager).removeIfExists(
                SageMakerEndpointManager.containerName(config, "111111111111", "us-east-1", "leftover"));
        verify(lifecycleManager, never()).stopAndRemove(any(), any());
    }

    @Test
    void anEndpointImageIsPulledWithTheModelsExecutionRoleAndCreatedWithTheCredentials() throws InterruptedException {
        AuthConfig credentials = new AuthConfig().withRegistryAddress("registry.example").withPassword("per-pull");
        Supplier<AuthConfig> source = () -> credentials;
        ContainerSpec spec = new ContainerSpec("example/serve:1");
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createWithCredentials(spec, null, source)).thenThrow(new IllegalStateException("stop"));
        SageMakerImagePullService imagePulls = mock(SageMakerImagePullService.class);
        EndpointResource endpoint = pullingEndpoint();
        when(imagePulls.pull(eq("000000000000"), eq("arn:aws:iam::000000000000:role/model"), eq(endpoint.endpointArn),
                eq("example/serve:1"), any())).thenAnswer(invocation -> {
                    Function<Supplier<AuthConfig>, String> create = invocation.getArgument(4);
                    return create.apply(source);
                });

        startAndAwait(pullingManager(lifecycleManager, spec, imagePulls), endpoint);

        verify(lifecycleManager).createWithCredentials(spec, null, source);
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void anEndpointWhoseImagePullIsDeniedFailsWithTheReasonAndCreatesNoContainer() throws InterruptedException {
        ContainerSpec spec = new ContainerSpec("example/serve:1");
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        SageMakerImagePullService imagePulls = mock(SageMakerImagePullService.class);
        EndpointResource endpoint = pullingEndpoint();
        when(imagePulls.pull(anyString(), any(), anyString(), anyString(), any())).thenThrow(new AwsException(
                "AccessDeniedException", "Unable to pull image: The execution role is unavailable", 403));

        startAndAwait(pullingManager(lifecycleManager, spec, imagePulls), endpoint);

        assertEquals("Failed", endpoint.endpointStatus);
        assertTrue(endpoint.failureReason.contains("execution role is unavailable"), endpoint.failureReason);
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).createWithCredentials(any(), any(), any());
    }

    private static EndpointResource pullingEndpoint() {
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "pulled";
        endpoint.endpointArn = "arn:aws:sagemaker:us-east-1:000000000000:endpoint/pulled";
        endpoint.region = "us-east-1";
        endpoint.accountId = "000000000000";
        return endpoint;
    }

    private static SageMakerEndpointManager pullingManager(ContainerLifecycleManager lifecycleManager,
                                                           ContainerSpec spec, SageMakerImagePullService imagePulls) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        return new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class), mock(S3Service.class),
                imagePulls);
    }

    private static void startAndAwait(SageMakerEndpointManager manager, EndpointResource endpoint)
            throws InterruptedException {
        SageMakerService service = mock(SageMakerService.class);
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", "example/serve:1");
        model.executionRoleArn = "arn:aws:iam::000000000000:role/model";
        when(service.modelForEndpoint(endpoint)).thenReturn(model);
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);
        manager.startEndpointAsync(endpoint, service);
        assertTrue(published.await(5, TimeUnit.SECONDS));
        manager.stopManagedContainers();
    }

    private static SageMakerEndpointManager manager() {
        return new SageMakerEndpointManager(mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class), mock(S3Service.class));
    }
}
