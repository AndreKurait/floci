package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Container;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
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
        EmulatorConfig config = StateDirectories.config();
        SageMakerEndpointManager manager = new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                config, mock(ContainerDetector.class), mock(ServiceRoleS3Access.class));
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
        verify(specBuilder).inVpcOf("000000000000", "us-east-1", null, List.of("subnet-1", "subnet-2"),
                List.of("sg-1"));
        String name = SageMakerEndpointManager.containerName(config, "000000000000", "us-east-1", "labelled");
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq(name), eq(true), any());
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
        EmulatorConfig config = StateDirectories.config();
        when(config.services().iam().enforcementEnabled()).thenReturn(iamEnforced);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                config, mock(ContainerDetector.class), mock(ServiceRoleS3Access.class));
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
        HttpServer ping = pingServer(200, new AtomicInteger());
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
                    StateDirectories.config(), mock(ContainerDetector.class), mock(ServiceRoleS3Access.class));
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

    /** A start whose endpoint is deleted or updated asks its container no more, and removes it. */
    @Test
    void aSupersededStartStopsWaitingForItsContainer() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        HttpServer ping = pingServer(503, asked);
        try {
            PurgeFixture fixture = new PurgeFixture();
            fixture.serveAt(ping, "former");
            when(fixture.service.endpointStartSuperseded(any())).thenAnswer(call -> asked.get() > 0);
            EndpointResource endpoint = fixture.endpoint(ACCOUNT);

            fixture.start(endpoint, false);

            assertEquals("Failed", endpoint.endpointStatus);
            assertEquals(1, asked.get());
            verify(fixture.lifecycle, atLeastOnce()).stopAndRemove("former", null);
            fixture.manager.stopManagedContainers();
        } finally {
            ping.stop(0);
        }
    }

    /** A superseded start that brought up no container leaves the one of the start that took its place. */
    @Test
    void aSupersededStartLeavesTheNewerStartsContainer() throws Exception {
        HttpServer ping = pingServer(200, new AtomicInteger());
        try {
            PurgeFixture fixture = new PurgeFixture();
            fixture.serveAt(ping, "newer");
            fixture.start(fixture.endpoint(ACCOUNT), true);
            when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("no such image"));

            fixture.start(fixture.endpoint(ACCOUNT), false);

            verify(fixture.lifecycle, never()).stopAndRemove(anyString(), any());
            fixture.manager.stopManagedContainers();
            verify(fixture.lifecycle).stopAndRemove("newer", null);
        } finally {
            ping.stop(0);
        }
    }

    /** Answers {@code /ping} with {@code status} on a port of its own, and counts the requests in {@code asked}. */
    private static HttpServer pingServer(int status, AtomicInteger asked) throws IOException {
        HttpServer ping = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ping.createContext("/ping", exchange -> {
            asked.incrementAndGet();
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        ping.start();
        return ping;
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
                lifecycleManager, config, mock(ContainerDetector.class), mock(ServiceRoleS3Access.class));
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "leftover";
        endpoint.region = "us-east-1";
        endpoint.accountId = "111111111111";
        String name = SageMakerEndpointManager.containerName(config, "111111111111", "us-east-1", "leftover");
        when(lifecycleManager.ownContainerId(eq(name), any())).thenReturn(Optional.of("left-id"))
                .thenThrow(new IllegalStateException("Docker does not answer"));

        manager.stopEndpoint(endpoint);
        manager.stopEndpoint(endpoint);

        verify(lifecycleManager).removeIfExists("left-id");
        verify(lifecycleManager, never()).stopAndRemove(any(), any());
    }

    // Catches: an endpoint whose start or stop removes the container that another Floci runs under its name.
    @Test
    void anotherFlocisContainerUnderTheEndpointsNameStaysAndFailsTheStart() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        EndpointResource endpoint = fixture.endpoint(ACCOUNT);
        String name = SageMakerEndpointManager.containerName(fixture.config, ACCOUNT, "us-east-1", "purged");
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "sagemaker");
        SharedDaemon.asks(fixture.lifecycle, docker);

        fixture.start(endpoint);
        SharedDaemon.assertLeavesAlone(docker, name, () -> fixture.manager.stopEndpoint(endpoint));

        assertEquals("Failed", endpoint.endpointStatus);
        assertTrue(endpoint.failureReason.contains(name + ": name held by a container Floci did not create"),
                endpoint.failureReason);
        verify(fixture.lifecycle, never()).create(any());
        verify(fixture.lifecycle, never()).removeIfExists(any());
        fixture.manager.stopManagedContainers();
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
        when(imagePulls.pull(eq("000000000000"), eq("arn:aws:iam::000000000000:role/model"),
                eq("arn:aws:sagemaker:us-east-1:000000000000:*"), eq("example/serve:1"), any()))
                .thenAnswer(invocation -> {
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

    // Catches: the model's data read as nobody in particular, so that an execution role without access to it serves it.
    @Test
    void anEndpointReadsTheModelsDataAsItsExecutionRole() throws InterruptedException {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container");
        SageMakerImagePullService imagePulls = mock(SageMakerImagePullService.class);
        when(imagePulls.pull(anyString(), any(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, String> create = invocation.getArgument(4);
            return create.apply(null);
        });
        ServiceRoleS3Access s3Access = mock(ServiceRoleS3Access.class);
        when(s3Access.read(new ServiceRole("arn:aws:iam::000000000000:role/model", "000000000000",
                        "sagemaker.amazonaws.com", "arn:aws:sagemaker:us-east-1:000000000000:*"),
                "us-east-1", "models", "a/model.tar.gz", null))
                .thenThrow(new AwsException("AccessDenied", "The role may not read the model", 403));
        EndpointResource endpoint = pullingEndpoint();

        startAndAwait(pullingManager(lifecycleManager, new ContainerSpec("example/serve:1"), imagePulls, s3Access),
                endpoint, "s3://models/a/model.tar.gz");

        assertEquals("Failed", endpoint.endpointStatus);
        assertEquals("The role may not read the model", endpoint.failureReason);
        verify(lifecycleManager, never()).startCreated(any(), any());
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
        return pullingManager(lifecycleManager, spec, imagePulls, mock(ServiceRoleS3Access.class));
    }

    private static SageMakerEndpointManager pullingManager(ContainerLifecycleManager lifecycleManager,
                                                           ContainerSpec spec, SageMakerImagePullService imagePulls,
                                                           ServiceRoleS3Access s3Access) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        return new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                StateDirectories.config(), mock(ContainerDetector.class), s3Access, imagePulls);
    }

    private static void startAndAwait(SageMakerEndpointManager manager, EndpointResource endpoint)
            throws InterruptedException {
        startAndAwait(manager, endpoint, null);
    }

    private static void startAndAwait(SageMakerEndpointManager manager, EndpointResource endpoint,
                                      String modelDataUrl) throws InterruptedException {
        SageMakerService service = mock(SageMakerService.class);
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", "example/serve:1");
        model.primaryContainer.put("ModelDataUrl", modelDataUrl);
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

    // Catches: a closed account's endpoint containers stay up, or another account's, another Floci's, a training
    // job's or an unlabelled container goes with them.
    @Test
    void purgingAnAccountRemovesItsEndpointContainersOnly() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        fixture.start(fixture.endpoint(ACCOUNT));
        String owner = ContainerStorageHelper.ownerIdentity(fixture.config);
        Container unlabelled = mock(Container.class);
        when(unlabelled.getId()).thenReturn("unlabelled");
        when(unlabelled.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "sagemaker"));
        fixture.listing(List.of(
                container("own", ACCOUNT, owner, "endpoint"),
                container("of-another-account", "111111111111", owner, "endpoint"),
                container("of-another-floci", ACCOUNT, "another-floci/1", "endpoint"),
                container("training", ACCOUNT, owner, "training"),
                unlabelled));

        fixture.manager.purgeAccount(ACCOUNT);

        verify(fixture.lifecycle).removeIfExistsStrict("own", true);
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("of-another-account"), anyBoolean());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("of-another-floci"), anyBoolean());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("training"), anyBoolean());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(eq("unlabelled"), anyBoolean());
        fixture.manager.stopManagedContainers();
    }

    // Catches: the labels a start gives its container are not the ones a purge looks for, so nothing is ever removed.
    @Test
    void aContainerAnEndpointStartLabelledIsTheOneAPurgeOfItsAccountRemoves() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        fixture.start(fixture.endpoint(ACCOUNT));
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(fixture.specBuilder).withLabels(labels.capture());
        Container created = mock(Container.class);
        when(created.getId()).thenReturn("created");
        when(created.getLabels()).thenReturn(labels.getValue());
        fixture.listing(List.of(created));

        fixture.manager.purgeAccount(ACCOUNT);

        verify(fixture.lifecycle).removeIfExistsStrict("created", true);
        fixture.manager.stopManagedContainers();
    }

    // Catches: a container that stays after the purge is taken for removed, so the purge is never tried again.
    @Test
    void aContainerThatCannotBeRemovedFailsThePurgeUntilItIsGone() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        fixture.start(fixture.endpoint(ACCOUNT));
        fixture.listing(List.of(container("left", ACCOUNT, ContainerStorageHelper.ownerIdentity(fixture.config),
                "endpoint")));
        doThrow(new IllegalStateException("daemon busy")).doNothing().when(fixture.lifecycle)
                .removeIfExistsStrict("left", true);

        assertThrows(IllegalStateException.class, () -> fixture.manager.purgeAccount(ACCOUNT));
        fixture.manager.purgeAccount(ACCOUNT);

        verify(fixture.lifecycle, times(2)).removeIfExistsStrict("left", true);
        fixture.manager.stopManagedContainers();
    }

    // Catches: a purge while an endpoint's container is being created is taken for finished, and the start goes on
    // to run a container nothing will remove.
    @Test
    void aPurgeWhileAnEndpointIsStartingFailsAndTheStartBringsUpNothingMore() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        fixture.listing(List.of());
        AtomicReference<IllegalStateException> purgeFailure = new AtomicReference<>();
        when(fixture.lifecycle.create(any())).thenAnswer(creating -> {
            try {
                fixture.manager.purgeAccount(ACCOUNT);
            } catch (IllegalStateException expected) {
                // This start is still running, so the purge has to fail and be tried again.
                purgeFailure.set(expected);
            }
            return "container-id";
        });
        EndpointResource endpoint = fixture.endpoint(ACCOUNT);

        fixture.start(endpoint);

        assertNotNull(purgeFailure.get());
        assertEquals("Failed", endpoint.endpointStatus);
        assertTrue(endpoint.failureReason.contains("closed"), endpoint.failureReason);
        verify(fixture.lifecycle).stopAndRemove("container-id", null);
        verify(fixture.lifecycle, never()).startCreated(any(), any());
        fixture.manager.purgeAccount(ACCOUNT);
        fixture.manager.stopManagedContainers();
    }

    // Catches: a start ends while the purge lists the containers and its own container stays, so neither the listing
    // nor a look at the starts after it shows anything left, and the purge is never tried again.
    @Test
    void aStartThatEndsWhileThePurgeListsTheContainersFailsThePurge() throws InterruptedException {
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
        fixture.manager.startEndpointAsync(fixture.endpoint(ACCOUNT), fixture.service);
        assertTrue(creating.await(5, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, () -> fixture.manager.purgeAccount(ACCOUNT));

        // The mocked removal by the start left it there: the purge that is tried again finds it.
        fixture.listing(List.of(container("late", ACCOUNT, ContainerStorageHelper.ownerIdentity(fixture.config),
                "endpoint")));
        fixture.manager.purgeAccount(ACCOUNT);
        verify(fixture.lifecycle).removeIfExistsStrict("late", true);
        fixture.manager.stopManagedContainers();
    }

    // Catches: the purge of one account fails, or waits, because another account's endpoint is starting.
    @Test
    void aPurgeOfAnotherAccountLeavesAnEndpointStartingAlone() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        AtomicReference<IllegalStateException> purgeFailure = new AtomicReference<>();
        when(fixture.lifecycle.create(any())).thenAnswer(creating -> {
            try {
                fixture.manager.purgeAccount("111111111111");
            } catch (IllegalStateException failed) {
                purgeFailure.set(failed);
            }
            return "container-id";
        });

        fixture.start(fixture.endpoint(ACCOUNT));

        assertNull(purgeFailure.get());
        verify(fixture.lifecycle).startCreated(eq("container-id"), any());
        fixture.manager.stopManagedContainers();
    }

    // Catches: an endpoint handed over after its account's purge starts a container nothing will ever remove.
    @Test
    void anEndpointOfAPurgedAccountStartsNoContainerUntilTheNextReset() throws InterruptedException {
        PurgeFixture fixture = new PurgeFixture();
        when(fixture.lifecycle.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        fixture.manager.purgeAccount(ACCOUNT);
        EndpointResource late = fixture.endpoint(ACCOUNT);

        fixture.start(late);

        assertEquals("Failed", late.endpointStatus);
        verify(fixture.lifecycle, never()).create(any());
        fixture.manager.stopManagedContainers();
        fixture.manager.afterReset();
        fixture.start(fixture.endpoint(ACCOUNT));
        verify(fixture.lifecycle).create(any());
        fixture.manager.stopManagedContainers();
    }

    // Catches: a purge in a deployment that runs no SageMaker endpoints asks for Docker, and never finishes without it.
    @Test
    void purgingAnAccountThatStartedNoEndpointAsksNothingOfDocker() {
        PurgeFixture fixture = new PurgeFixture();

        fixture.manager.purgeAccount(ACCOUNT);

        verifyNoInteractions(fixture.docker);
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

    /** A manager over fakes, whose Docker client lists the containers a test sets. */
    private static final class PurgeFixture {
        private final DockerClient docker = mock(DockerClient.class);
        private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        private final ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        private final EmulatorConfig config = StateDirectories.config();
        private final SageMakerService service = mock(SageMakerService.class);
        private final SageMakerEndpointManager manager;

        private PurgeFixture() {
            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
            when(lifecycle.getDockerClient()).thenReturn(docker);
            manager = new SageMakerEndpointManager(containerBuilder, lifecycle, config,
                    mock(ContainerDetector.class), mock(ServiceRoleS3Access.class));
            ModelResource model = new ModelResource();
            model.primaryContainer.put("Image", "example/serve:1");
            when(service.modelForEndpoint(any())).thenReturn(model);
        }

        private EndpointResource endpoint(String accountId) {
            EndpointResource endpoint = new EndpointResource();
            endpoint.endpointName = "purged";
            endpoint.region = "us-east-1";
            endpoint.accountId = accountId;
            return endpoint;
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

        /** The next container, {@code containerId}, is reached at {@code server}. */
        private void serveAt(HttpServer server, String containerId) {
            when(lifecycle.create(any())).thenReturn(containerId);
            when(lifecycle.startCreated(eq(containerId), any())).thenReturn(new ContainerInfo(containerId,
                    Map.of(8080, new EndpointInfo("127.0.0.1", server.getAddress().getPort()))));
        }

        private void start(EndpointResource endpoint) throws InterruptedException {
            start(endpoint, true);
        }

        /**
         * Starts the endpoint and waits until its start has ended, which is just after the service took its outcome or,
         * with {@code current} false, refused it.
         */
        private void start(EndpointResource endpoint, boolean current) throws InterruptedException {
            CountDownLatch published = new CountDownLatch(1);
            doAnswer(invocation -> {
                published.countDown();
                return current;
            }).when(service).finalizeEndpointStart(endpoint);
            manager.startEndpointAsync(endpoint, service);
            assertTrue(published.await(5, TimeUnit.SECONDS));
            awaitEnd(endpoint.accountId);
        }

        private void awaitEnd(String accountId) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (manager.isStarting(accountId)) {
                assertTrue(System.nanoTime() < deadline, "the start did not end");
                Thread.sleep(5);
            }
        }
    }

    private static SageMakerEndpointManager manager() {
        return new SageMakerEndpointManager(mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class),
                mock(ServiceRoleS3Access.class));
    }
}
