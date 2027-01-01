package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Info;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager.StoppedHelper;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.DockerHostResolver;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SecurityGroupFirewallManagerTest {
    @TempDir
    Path writerDirectory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void capturedCleanupPreservesAReplacementRegistration(boolean reuseHelper) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        Runnable cleanup = manager.captureUnregister("eni-a");
        registerOrigin(manager, "eni-a", reuseHelper ? "helper-a" : "helper-b", "172.18.0.3", "vpc-b");

        cleanup.run();
        cleanup.run();

        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-b")),
                manager.vpcForClient("172.18.0.3"));
        verify(lifecycle, times(reuseHelper ? 0 : 1)).removeIfExistsStrict("helper-a");
        verify(lifecycle, never()).removeIfExistsStrict("helper-b");
    }

    /** A client no source of this manager's admitted, such as a bridge-mode ECS task, has no policy and no routes. */
    @Test
    void withVpcRoutingOnOnlyAnAdmittedNamespaceHasVpcRoutes() {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.manager(mock(DockerClient.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerLifecycleManager.class), routing);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        assertTrue(manager.hasVpcRoutes("172.18.0.9"), "without VPC routing there is nothing to lack");

        when(routing.enabled()).thenReturn(true);
        assertTrue(manager.hasVpcRoutes("172.18.0.2"));
        assertFalse(manager.hasVpcRoutes("172.18.0.9"));
        manager.unregister("eni-a");
        assertFalse(manager.hasVpcRoutes("172.18.0.2"), "its address may be another container's now");
    }

    /** Catches: a helper that the routes' writer stopped, and that neither the log nor its owner knows. */
    @Test
    void theOwnerOrTheLogHearsOfAHelperThatTheRoutesStopped() {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.manager(
                mock(DockerClient.class, RETURNS_DEEP_STUBS), config, mock(ContainerLifecycleManager.class), routing);
        manager.quarantineSurvivingNamespaces();
        ArgumentCaptor<Consumer<StoppedHelper>> stops = ArgumentCaptor.captor();
        verify(routing).onHelperStop(stops.capture());
        List<StoppedHelper> told = new ArrayList<>();
        manager.onHelperStop(stop -> stop.interfaceId().equals("eni-node") && told.add(stop));
        StoppedHelper node = new StoppedHelper("helper-1", "eni-node", "it is paused");
        StoppedHelper guest = new StoppedHelper("helper-2", "eni-guest", "it is paused");

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                SecurityGroupFirewallManager.class, () -> List.of(node, guest).forEach(stops.getValue())));

        assertEquals(List.of(node), told);
        assertEquals(List.of("Stopped network helper helper-2 of network interface eni-guest, which did not take its"
                + " rules: it is paused. What shares its network has none until it is stopped and started again, or"
                + " another one takes its place"), warnings);
    }

    // Catches: a workload known by the groups of the one that had its address before, or by those of another VPC.
    @Test
    void anAdmittedWorkloadIsKnownByItsGroupsWhileItHoldsItsAddress() {
        SecurityGroupFirewallManager manager = dnsManager(mock(DockerClient.class));
        SecurityGroup web = new SecurityGroup();
        web.setGroupId("sg-web");
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a", "eni-a",
                "10.0.1.10", "172.18.0.2", Set.of("sg-web"), List.of(web)), "helper-a", Map.of());
        VpcNetworkOwner sharedVpc = new VpcNetworkOwner("222222222222", "us-east-1", "vpc-a");

        assertEquals(Optional.of(new SecurityGroupPolicy.Peer("10.0.1.10", "111111111111", "vpc-a", Set.of("sg-web"))),
                manager.peerAt("172.18.0.2", sharedVpc));
        assertEquals(Optional.empty(), manager.peerAt("172.18.0.2",
                new VpcNetworkOwner("111111111111", "us-east-1", "vpc-b")));
        assertEquals(Optional.empty(), manager.peerAt("172.18.0.3", sharedVpc));
        manager.unregister("eni-a");
        assertEquals(Optional.empty(), manager.peerAt("172.18.0.2", sharedVpc));
    }

    @Test
    void dnsLookupDoesNotWaitForTheFirewallMonitor() throws Exception {
        SecurityGroupFirewallManager manager = dnsManager(mock(DockerClient.class));
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            synchronized (manager) {
                assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-a")),
                        executor.submit(() -> manager.vpcForClient("172.18.0.2")).get(2, TimeUnit.SECONDS),
                        "DNS must not wait for the monitor held during Docker nft execution");
            }
        }
    }

    @Test
    void dnsRetirementObservesHelperStateAndItsActualTransportAddress() {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        registerOrigin(manager, "eni-live", "helper-live", "172.18.0.2", "vpc-live");
        registerOrigin(manager, "eni-stopped", "helper-stopped", "172.18.0.3", "vpc-stopped");
        registerOrigin(manager, "eni-removed", "helper-removed", "172.18.0.4", "vpc-removed");
        registerOrigin(manager, "eni-detached", "helper-detached", "172.18.0.5", "vpc-detached");
        List<Container> observed = List.of(
                dnsHelper("helper-live", "running", "172.18.0.2"),
                dnsHelper("helper-stopped", "exited", "172.18.0.3"),
                dnsHelper("helper-detached", "running", "172.19.0.5"),
                dnsHelper("unmanaged-replacement", "running", "172.18.0.4"));
        when(listing.exec()).thenReturn(observed);
        clearInvocations(manager);

        manager.retireDnsOrigins();

        verify(manager).refreshSurvivors();
        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-live")),
                manager.vpcForClient("172.18.0.2"));
        assertTrue(manager.vpcForClient("172.18.0.3").isEmpty(), "a stopped helper no longer owns queries");
        assertTrue(manager.vpcForClient("172.18.0.4").isEmpty(), "IP reuse does not inherit another VPC");
        assertTrue(manager.vpcForClient("172.18.0.5").isEmpty(), "a detached address no longer belongs to the helper");
        assertTrue(manager.vpcForClient("172.19.0.5").isEmpty(), "Docker changes cannot admit a new origin");
        registerOrigin(manager, "eni-replacement", "helper-replacement", "172.18.0.4", "vpc-replacement");
        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1",
                "vpc-replacement")), manager.vpcForClient("172.18.0.4"),
                "the retired endpoint must not prevent a newly admitted ENI from using the address");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dnsRetirementCannotRemoveAConcurrentReplacement(boolean reuseIdentity) {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        registerOrigin(manager, "eni-old", "helper-old", "172.18.0.2", "vpc-old");
        String replacement = reuseIdentity ? "old" : "new";
        when(listing.exec()).thenAnswer(ignored -> {
            manager.unregister("eni-old");
            registerOrigin(manager, "eni-" + replacement, "helper-" + replacement,
                    "172.18.0.2", "vpc-" + replacement);
            return List.of();
        });

        manager.retireDnsOrigins();

        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc(
                        "111111111111", "us-east-1", "vpc-" + replacement)),
                manager.vpcForClient("172.18.0.2"));
    }

    @Test
    void dnsRetirementRemainsVisibleWhilePeerCleanupWaitsForTheFirewallMonitor() throws Exception {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(listing.exec()).thenReturn(List.of());
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> retirement;
            synchronized (manager) {
                retirement = executor.submit(manager::retireDnsOrigins);
                await().atMost(2, TimeUnit.SECONDS).until(() -> manager.vpcForClient("172.18.0.2").isEmpty());
                assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
            }
            retirement.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void retirementCannotRemoveAConcurrentRegistrationWithTheSameIdentity() {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        when(listing.exec()).thenAnswer(ignored -> {
            registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
            return List.of();
        });
        clearInvocations(manager);

        manager.retireDnsOrigins();

        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-a")),
                manager.vpcForClient("172.18.0.2"));
        verify(manager).admit("eni-a", true);
    }

    @Test
    void retirementRetriesFailedPeerPoliciesAfterTheLastDnsOriginIsGone() {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(listing.exec()).thenReturn(List.of());
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        clearInvocations(manager);
        doThrow(new IllegalStateException("nft installation failed")).doNothing().when(manager).refreshSurvivors();
        doNothing().when(manager).admit(anyString(), anyBoolean());

        assertThrows(IllegalStateException.class, manager::retireDnsOrigins);
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
        clearInvocations(listing);
        manager.retireDnsOrigins();
        manager.retireDnsOrigins();

        verify(manager, times(2)).refreshSurvivors();
        verifyNoInteractions(listing);
    }

    @Test
    void unregisterRetiresDnsBeforeDockerRemovalCompletes() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(mock(DockerClient.class), lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        doAnswer(ignored -> {
            assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-a");

        manager.unregister("eni-a");

        verify(lifecycle).removeIfExistsStrict("helper-a");
    }

    @Test
    void retiredPeerCleanupRetriesAfterDockerRemovalFails() {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(listing.exec()).thenReturn(List.of());
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing), lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        manager.retireDnsOrigins();
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
        doThrow(new IllegalStateException("Docker removal failed")).doNothing()
                .when(lifecycle).removeIfExistsStrict("helper-a");

        assertThrows(IllegalStateException.class, () -> manager.unregister("eni-a"));
        manager.unregister("eni-a");
        manager.unregister("eni-a");

        verify(lifecycle, times(2)).removeIfExistsStrict("helper-a");
    }

    @Test
    void registrationTransfersRetiredHelperCleanupToItsNewOwner() {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(listing.exec()).thenReturn(List.of());
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing), lifecycle);
        registerOrigin(manager, "eni-old", "helper-a", "172.18.0.2", "vpc-old");
        manager.retireDnsOrigins();
        registerOrigin(manager, "eni-new", "helper-a", "172.18.0.2", "vpc-new");

        manager.unregister("eni-old");

        verify(lifecycle, never()).removeIfExistsStrict("helper-a");
        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-new")),
                manager.vpcForClient("172.18.0.2"));
        manager.unregister("eni-new");
        verify(lifecycle).removeIfExistsStrict("helper-a");
    }

    @Test
    void strictRemovalIncludesRetiredHelpersAndRetainsFailedCleanup() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        manager.retireDnsOrigins();
        doThrow(new IllegalStateException("removal failed")).doNothing()
                .when(lifecycle).removeIfExistsStrict("helper-a");

        assertThrows(IllegalStateException.class, () -> manager.removeNamespaceStrict("eni-a"));
        manager.removeNamespaceStrict("eni-a");
        manager.removeNamespaceStrict("eni-a");

        verify(lifecycle, times(2)).removeIfExistsStrict("helper-a");
    }

    @Test
    void observerRetriesCleanupAfterOwningServiceUnregisterFails() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        doThrow(new IllegalStateException("removal failed")).doNothing()
                .when(lifecycle).removeIfExistsStrict("helper-a");

        assertThrows(IllegalStateException.class, () -> manager.unregister("eni-a"));
        manager.retireDnsOrigins();
        manager.retireDnsOrigins();

        verify(lifecycle, times(2)).removeIfExistsStrict("helper-a");
    }

    @Test
    void observerRetainsOldHelperWhenReplacementWinsTheMonitor() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-old", "172.18.0.2", "vpc-a");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> retirement;
            synchronized (manager) {
                retirement = executor.submit(manager::retireDnsOrigins);
                await().atMost(2, TimeUnit.SECONDS).until(() -> manager.vpcForClient("172.18.0.2").isEmpty());
                registerOrigin(manager, "eni-a", "helper-new", "172.18.0.3", "vpc-a");
            }
            retirement.get(2, TimeUnit.SECONDS);
        }
        manager.unregister("eni-a");

        verify(lifecycle).removeIfExistsStrict("helper-old");
        verify(lifecycle).removeIfExistsStrict("helper-new");
    }

    @Test
    void unregisterQuarantinesDepartingHelperBeforePeerFailure() {
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(dockerClient, lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        doAnswer(ignored -> {
            verify(dockerClient).execCreateCmd("helper-a");
            throw new IllegalStateException("peer failure");
        }).when(manager).refreshSurvivors();

        assertThrows(IllegalStateException.class, () -> manager.unregister("eni-a"));
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
    }

    @Test
    void replacementRetainsOldHelperWithoutObserverInterleaving() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-old", "172.18.0.2", "vpc-a");
        registerOrigin(manager, "eni-a", "helper-new", "172.18.0.3", "vpc-a");

        manager.unregister("eni-a");

        verify(lifecycle).removeIfExistsStrict("helper-old");
        verify(lifecycle).removeIfExistsStrict("helper-new");
    }

    @Test
    void observerRetriesRequestedRemovalDespitePeerPolicyFailure() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        doThrow(new IllegalStateException("peer failure")).when(manager).refreshSurvivors();
        assertThrows(IllegalStateException.class, () -> manager.unregister("eni-a"));

        assertThrows(IllegalStateException.class, manager::retireDnsOrigins);

        verify(lifecycle).removeIfExistsStrict("helper-a");
    }

    @Test
    void removalRejectsHelperReadmissionWithoutBlockingAnotherNamespace() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(ignored -> {
            removing.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-a");
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> removal = executor.submit(() -> manager.unregister("eni-a"));
            try {
                assertTrue(removing.await(5, TimeUnit.SECONDS));
                executor.submit(() -> registerOrigin(manager, "eni-b", "helper-b", "172.18.0.3", "vpc-b"))
                        .get(2, TimeUnit.SECONDS);
                executor.submit(() -> assertThrows(IllegalStateException.class,
                        () -> registerOrigin(manager, "eni-c", "helper-a", "172.18.0.4", "vpc-c")))
                        .get(2, TimeUnit.SECONDS);
                assertTrue(manager.vpcForClient("172.18.0.4").isEmpty());
            } finally {
                release.countDown();
                removal.get(5, TimeUnit.SECONDS);
            }
        }
        verify(lifecycle).removeIfExistsStrict("helper-a");
        assertTrue(manager.vpcForClient("172.18.0.3").isPresent());
    }

    @Test
    void concurrentStrictRemovalWaitsForTheExistingCleanup() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondCaller = new CountDownLatch(1);
        doAnswer(ignored -> {
            removing.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-a");
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> first = executor.submit(() -> manager.removeNamespaceStrict("eni-a"));
            Future<?> second = null;
            try {
                assertTrue(removing.await(5, TimeUnit.SECONDS));
                second = executor.submit(() -> {
                    secondCaller.countDown();
                    manager.removeNamespaceStrict("eni-a");
                });
                assertTrue(secondCaller.await(5, TimeUnit.SECONDS));
                Future<?> waiting = second;
                assertThrows(TimeoutException.class, () -> waiting.get(100, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
                if (second != null) {
                    second.get(5, TimeUnit.SECONDS);
                }
            }
        }
        verify(lifecycle).removeIfExistsStrict("helper-a");
    }

    @Test
    void emptyDnsRegistryDoesNotQueryDocker() {
        DockerClient dockerClient = mock(DockerClient.class);
        SecurityGroupFirewallManager manager = dnsManager(dockerClient);
        manager.retireDnsOrigins();
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
        verifyNoInteractions(dockerClient);
    }

    private static SecurityGroupFirewallManager dnsManager(DockerClient dockerClient) {
        return dnsManager(dockerClient, mock(ContainerLifecycleManager.class));
    }

    private static SecurityGroupFirewallManager dnsManager(DockerClient dockerClient,
                                                           ContainerLifecycleManager lifecycle) {
        return SecurityGroupDnsFixture.manager(dockerClient, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                lifecycle, null);
    }

    /** A Docker client whose container listing is {@code listing}. */
    private static DockerClient listingDocker(ListContainersCmd listing) {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.listContainersCmd()).thenReturn(listing);
        return dockerClient;
    }

    private static void registerOrigin(SecurityGroupFirewallManager manager, String eni, String helper,
                                       String address, String vpc) {
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", vpc,
                eni, "10.0.1.10", address, Set.of(), List.of()), helper, Map.of());
    }

    private static Container dnsHelper(String id, String state, String address) {
        Container helper = mock(Container.class);
        when(helper.getId()).thenReturn(id);
        when(helper.getState()).thenReturn(state);
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(address);
        ContainerNetworkSettings settings = mock(ContainerNetworkSettings.class);
        when(settings.getNetworks()).thenReturn(Map.of("transport", network));
        when(helper.getNetworkSettings()).thenReturn(settings);
        return helper;
    }

    @Test
    void dnsOriginsUseRegisteredTransportAddressesAndTheirCompleteVpcScope() {
        SecurityGroupFirewallManager manager = dnsManager(mock(DockerClient.class));
        DnsClientVpcSource origins = assertInstanceOf(DnsClientVpcSource.class, manager);
        List<DnsClientVpcSource.ClientVpc> scopes = List.of(
                new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-a"),
                new DnsClientVpcSource.ClientVpc("222222222222", "us-east-1", "vpc-a"),
                new DnsClientVpcSource.ClientVpc("111111111111", "us-west-2", "vpc-a"),
                new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-b"));
        for (int index = 0; index < scopes.size(); index++) {
            DnsClientVpcSource.ClientVpc scope = scopes.get(index);
            String address = "172.18.0." + (index + 2);
            manager.register(new SecurityGroupNftCompiler.Endpoint(scope.accountId(), scope.region(), scope.vpcId(),
                    "eni-" + index, "10.0.1.10", address, Set.of(), List.of()), "helper-" + index, Map.of());
            assertEquals(Optional.of(scope), origins.vpcForClient(address));
        }
        assertTrue(origins.vpcForClient("10.0.1.10").isEmpty(), "logical addresses can repeat across VPCs");
        assertTrue(origins.vpcForClient("172.18.0.99").isEmpty());
        assertTrue(origins.vpcForClient(null).isEmpty());
        assertTrue(origins.vpcForClient(" ").isEmpty());
        manager.unregister("eni-0");
        assertTrue(origins.vpcForClient("172.18.0.2").isEmpty(), "retired namespaces no longer own DNS queries");
        DnsClientVpcSource.ClientVpc replacement = scopes.getLast();
        manager.register(new SecurityGroupNftCompiler.Endpoint(replacement.accountId(), replacement.region(),
                replacement.vpcId(), "eni-replacement", "10.0.1.10", "172.18.0.2", Set.of(), List.of()),
                "helper-replacement", Map.of());
        assertEquals(Optional.of(replacement), origins.vpcForClient("172.18.0.2"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theZoneOfAClientIsThatOfItsNetworkInterface() {
        SecurityGroupFirewallManager manager = dnsManager(mock(DockerClient.class));
        registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.2", "vpc-a");
        assertTrue(manager.availabilityZoneForClient("172.18.0.2").isEmpty(), "no EC2 to ask");
        DnsClientVpcSource.ClientVpc origin = manager.vpcForClient("172.18.0.2").orElseThrow();
        NetworkInterface held = new NetworkInterface();
        held.setAvailabilityZone("us-east-1c");
        Ec2Service service = mock(Ec2Service.class);
        when(service.describeNetworkInterfaces(origin.accountId(), origin.region(), List.of("eni-0"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(held), null));
        manager.ec2 = mock(Instance.class);
        when(manager.ec2.get()).thenReturn(service);
        assertEquals(Optional.of("us-east-1c"), manager.availabilityZoneForClient("172.18.0.2"));
        assertTrue(manager.availabilityZoneForClient("172.18.0.99").isEmpty());
    }

    @Test
    void retirementRemovesDnsOriginBeforeSlowHelperRemoval() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = dnsManager(lifecycle);
        registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.2", "vpc-a");
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            removing.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(lifecycle).removeIfExistsStrict("helper-eni-0");
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> retirement = executor.submit(() -> manager.unregister("eni-0"));
            try {
                assertTrue(removing.await(5, TimeUnit.SECONDS));
                Future<Optional<DnsClientVpcSource.ClientVpc>> lookup = executor.submit(
                        () -> manager.vpcForClient("172.18.0.2"));
                assertTrue(lookup.get(1, TimeUnit.SECONDS).isEmpty());
            } finally {
                release.countDown();
                retirement.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void failedRegistrationRestoresThePreviousDnsScope() {
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("helper-eni-0").exec().getState().getRunning()).thenReturn(true);
        SecurityGroupFirewallManager manager = dnsManager(dockerClient);
        registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.2", "vpc-a");
        doThrow(new IllegalStateException("reconciliation failed")).when(manager).admit(anyString(), anyBoolean());

        assertThrows(IllegalStateException.class,
                () -> registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.3", "vpc-b"));
        manager.refreshPeers();

        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-a")),
                manager.vpcForClient("172.18.0.2"));
        assertTrue(manager.vpcForClient("172.18.0.3").isEmpty());
    }

    @Test
    void registerRejectsSecondEniOnHeldTransportAddress() {
        SecurityGroupFirewallManager manager = dnsManager(mock(ContainerLifecycleManager.class));
        registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.2", "vpc-a");

        assertThrows(IllegalStateException.class,
                () -> registerOrigin(manager, "eni-1", "helper-eni-1", "172.18.0.2", "vpc-b"));

        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-a")),
                manager.vpcForClient("172.18.0.2"));
    }

    @Test
    void reconciliationRemovesOriginsOfStoppedHelpers() {
        SecurityGroupFirewallManager manager = dnsManager(mock(ContainerLifecycleManager.class));
        registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.2", "vpc-a");
        doCallRealMethod().when(manager).reconcileAll();

        manager.reconcileAll();

        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
    }

    @Test
    void pendingReplacementDoesNotExposeUncommittedDnsOrigin() throws Exception {
        SecurityGroupFirewallManager manager = dnsManager(mock(ContainerLifecycleManager.class));
        registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.2", "vpc-a");
        CountDownLatch reconciling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            reconciling.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(manager).admit(anyString(), anyBoolean());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> replacement = executor.submit(
                    () -> registerOrigin(manager, "eni-0", "helper-eni-0", "172.18.0.3", "vpc-b"));
            try {
                assertTrue(reconciling.await(5, TimeUnit.SECONDS));
                Future<?> lookup = executor.submit(() -> {
                    assertTrue(manager.vpcForClient("172.18.0.3").isEmpty());
                    assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc(
                                    "111111111111", "us-east-1", "vpc-a")),
                            manager.vpcForClient("172.18.0.2"));
                });
                lookup.get(1, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                replacement.get(5, TimeUnit.SECONDS);
            }
        }
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-b")),
                manager.vpcForClient("172.18.0.3"));
    }

    private static SecurityGroupFirewallManager dnsManager(ContainerLifecycleManager lifecycle) {
        return dnsManager(ListedContainers.of(mock(DockerClient.class, RETURNS_DEEP_STUBS)), lifecycle);
    }

    @Test
    void helperCarriesTheResolverAndHostsItsWorkloadsUse() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Info linux = mock(Info.class);
        when(linux.getOsType()).thenReturn("linux");
        when(linux.getArchitecture()).thenReturn("amd64");
        when(dockerClient.infoCmd().exec()).thenReturn(linux);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(image.getOs()).thenReturn("linux");
        when(image.getArch()).thenReturn("amd64");
        when(dockerClient.inspectImageCmd(anyString()).exec()).thenReturn(image);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenThrow(new IllegalStateException("stop after the spec"));
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.rawManager(dockerClient,
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager, config,
                embeddedDnsServer);

        assertThrows(IllegalStateException.class, () -> manager.createNamespace("ec2", "i-1", "000000000000",
                "us-east-1", Optional.empty(), Map.of(8080, 0), Map.of(), "127.0.0.1"));

        ArgumentCaptor<ContainerSpec> helper = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(helper.capture());
        assertEquals(Map.of(8080, 0), helper.getValue().portBindings());
        assertEquals(Map.of(8080, "127.0.0.1"), helper.getValue().portBindingHostIps());
        assertTrue(helper.getValue().dnsServers().contains("172.18.0.2"), "the helper uses Floci's DNS");
        assertTrue(helper.getValue().extraHosts().contains("host.docker.internal:host-gateway"),
                "the helper resolves host.docker.internal");
    }

    @Test
    void aTransientDockerFailurePreparingANamespaceIsRetriedWithBackoffUntilItSucceedsOrRunsOut() {
        List<Long> sleeps = new ArrayList<>();
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new InternalServerErrorException("daemon hiccup"))
                .thenThrow(new RuntimeException("exec timed out in container helper"))
                .thenThrow(new IllegalStateException("stop after the third attempt"));
        SecurityGroupFirewallManager manager = namespaceManager(lifecycleManager, sleeps);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> createNamespace(manager));

        verify(lifecycleManager, times(3)).createAndStart(any());
        assertEquals("stop after the third attempt", failure.getCause().getMessage());
        assertEquals(2, sleeps.size(), sleeps.toString());
        assertTrue(sleeps.get(0) >= 125 && sleeps.get(0) <= 250, sleeps.toString());
        assertTrue(sleeps.get(1) >= 500 && sleeps.get(1) <= 1000, sleeps.toString());
    }

    @Test
    void aNamespaceThatKeepsFailingTransientlyIsAttemptedFourTimesAndThenFails() {
        List<Long> sleeps = new ArrayList<>();
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenThrow(new ConflictException("name in use"));
        SecurityGroupFirewallManager manager = namespaceManager(lifecycleManager, sleeps);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> createNamespace(manager));

        verify(lifecycleManager, times(4)).createAndStart(any());
        assertTrue(failure.getMessage().startsWith("Cannot prepare protected network namespace"), failure.getMessage());
        assertEquals(3, sleeps.size(), sleeps.toString());
        assertTrue(sleeps.get(2) >= 2000 && sleeps.get(2) <= 4000, sleeps.toString());
    }

    @Test
    void aFailureNoRetryCanCureIsNotRetried() {
        List<Long> sleeps = new ArrayList<>();
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenThrow(new IllegalStateException("no such helper image"));
        SecurityGroupFirewallManager manager = namespaceManager(lifecycleManager, sleeps);

        assertThrows(IllegalStateException.class, () -> createNamespace(manager));

        verify(lifecycleManager, times(1)).createAndStart(any());
        assertEquals(List.of(), sleeps);
    }

    private static void createNamespace(SecurityGroupFirewallManager manager) {
        manager.createNamespace("ec2", "i-retry", "000000000000", "us-east-1", Optional.empty(), Map.of(),
                Map.of(), null);
    }

    private static SecurityGroupFirewallManager namespaceManager(ContainerLifecycleManager lifecycleManager,
                                                                  List<Long> sleeps) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Info linux = mock(Info.class);
        when(linux.getOsType()).thenReturn("linux");
        when(linux.getArchitecture()).thenReturn("amd64");
        when(dockerClient.infoCmd().exec()).thenReturn(linux);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(image.getOs()).thenReturn("linux");
        when(image.getArch()).thenReturn("amd64");
        when(dockerClient.inspectImageCmd(anyString()).exec()).thenReturn(image);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.rawManager(dockerClient,
                new ContainerBuilder(config, mock(DockerHostResolver.class), embeddedDnsServer), lifecycleManager,
                config, embeddedDnsServer);
        manager.namespaceRetrySleeper = sleeps::add;
        return manager;
    }

    // Catches: a namespace runner created from the raw configured name, which misses an image registry base and an
    // image that is not pulled yet, where the long-lived helpers get both.
    @Test
    void aNamespaceRunnerUsesTheHelperImageAsResolvedAndPulled() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().imageRegistryBase()).thenReturn(Optional.of("mirror.example"));
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(dockerClient.createContainerCmd(anyString())).thenThrow(new IllegalStateException("stop at create"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        String imageId = "sha256:" + "a".repeat(64);
        when(lifecycleManager.resolveImageForLaunch("mirror.example/example/network-helper:test",
                ImagePullPolicy.PREFER_CACHED, null)).thenReturn(new LaunchImage(imageId, null));
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        SecurityGroupFirewallManager manager = new SecurityGroupFirewallManager(dockerClient,
                new ContainerBuilder(config, mock(DockerHostResolver.class), embeddedDnsServer), lifecycleManager,
                config, embeddedDnsServer);

        assertThrows(IllegalStateException.class, () -> manager.runInNamespace("workload", "true", 10));

        verify(dockerClient).createContainerCmd(imageId);
    }

    @Test
    void aProtectedHelperTakesTheLinkLocalAddressItsWorkloadsShareAndIsRemovedByName() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Info linux = mock(Info.class);
        when(linux.getOsType()).thenReturn("linux");
        when(linux.getArchitecture()).thenReturn("amd64");
        when(dockerClient.infoCmd().exec()).thenReturn(linux);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(image.getOs()).thenReturn("linux");
        when(image.getArch()).thenReturn("amd64");
        when(dockerClient.inspectImageCmd(anyString()).exec()).thenReturn(image);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenThrow(new IllegalStateException("stop after the spec"));
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.rawManager(dockerClient,
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager, config,
                embeddedDnsServer);

        assertThrows(IllegalStateException.class, () -> manager.createNamespace("ecs", "abc123", "000000000000",
                "us-east-1", Optional.of("floci-net"), Map.of(), Map.of(), "127.0.0.1", List.of("169.254.170.1")));

        ArgumentCaptor<ContainerSpec> helper = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(helper.capture());
        assertEquals(List.of("169.254.170.1"), helper.getValue().linkLocalIps());
        assertEquals("floci-net", helper.getValue().networkMode());
        assertEquals("floci-aws-sg-abc123", helper.getValue().name());

        manager.removeProtectedNamespaceStrict("abc123");
        verify(lifecycleManager).removeIfExistsStrict("floci-aws-sg-abc123");
    }

    @Test
    void aSharedHelperNeedsNeitherEnforcementNorRootfulDockerAndInstallsNoFirewall() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(false);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Info rootless = mock(Info.class);
        when(rootless.getOsType()).thenReturn("linux");
        when(rootless.getArchitecture()).thenReturn("amd64");
        when(rootless.getSecurityOptions()).thenReturn(List.of("name=seccomp,profile=builtin", "name=rootless"));
        when(dockerClient.infoCmd().exec()).thenReturn(rootless);
        when(dockerClient.inspectContainerCmd("helper-id").exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of("floci-net", new ContainerNetwork().withIpv4Address("172.18.0.9")));
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("helper-id", Map.of()));
        SecurityGroupFirewallManager manager = new SecurityGroupFirewallManager(dockerClient,
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager, config,
                embeddedDnsServer);

        SecurityGroupFirewallManager.Namespace namespace = manager.createSharedNamespace("ecs", "abc123",
                "000000000000", "us-east-1", Optional.of("floci-net"), Map.of(80, 0),
                Map.of("io.floci.ecs.run", "run-1"), "127.0.0.1", List.of("169.254.170.1"));

        assertEquals("helper-id", namespace.helperId());
        assertEquals("172.18.0.9", namespace.transportAddress());
        ArgumentCaptor<ContainerSpec> helper = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(helper.capture());
        assertEquals("floci-aws-netns-abc123", helper.getValue().name());
        assertEquals("floci-net", helper.getValue().networkMode());
        assertEquals(List.of("169.254.170.1"), helper.getValue().linkLocalIps());
        assertEquals(Map.of(80, 0), helper.getValue().portBindings());
        assertEquals(Map.of(80, "127.0.0.1"), helper.getValue().portBindingHostIps());
        assertTrue(helper.getValue().dnsServers().contains("172.18.0.2"), "the helper uses Floci's DNS");
        assertEquals("172.18.0.2", namespace.resolver(), "and says so for the workloads that join it");
        assertEquals("ecs", helper.getValue().labels().get("io.floci.service"));
        assertEquals("4566", helper.getValue().labels().get("io.floci.owner"));
        assertEquals("run-1", helper.getValue().labels().get("io.floci.ecs.run"));
        // Not a protected helper: a startup with enforcement on must not quarantine it as one.
        assertFalse(helper.getValue().labels().containsKey("io.floci.security-group.helper"));
        verify(dockerClient, never()).execCreateCmd(anyString());

        manager.removeSharedNamespaceStrict("abc123");
        verify(lifecycleManager).removeIfExistsStrict("floci-aws-netns-abc123");
    }

    @Test
    void onlyFlocisDnsIsExemptFromTheSecurityGroups() {
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().containerFallbackServers()).thenReturn(List.of("8.8.8.8", "8.8.4.4"));
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.rawManager(mock(DockerClient.class),
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), config, embeddedDnsServer);

        assertEquals(List.of("172.18.0.2"), manager.vpcResolvers());

        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        assertEquals(List.of(), manager.vpcResolvers());
    }
    @Test
    void survivingEcsHelpersAreFoundUnderTheNewAndLegacyLabelsAndRemovedOnlyWhenTheirOwnersAgree() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class, RETURNS_SELF);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        when(listCmd.exec()).thenReturn(List.of());
        ListContainersCmd byNewKeys = mock(ListContainersCmd.class);
        ListContainersCmd byLegacyKeys = mock(ListContainersCmd.class);
        when(listCmd.withLabelFilter(Map.of("io.floci.security-group.helper", "true"))).thenReturn(byNewKeys);
        when(listCmd.withLabelFilter(Map.of("floci.security-group-helper", "true"))).thenReturn(byLegacyKeys);
        Container newOnly = exitedEcsHelper("new-only",
                Map.of("io.floci.security-group.helper", "true", "io.floci.owner", "4566"));
        Container legacyOnly = exitedEcsHelper("legacy-only",
                Map.of("floci.security-group-helper", "true", "floci_owner_port", "4566"));
        Container both = exitedEcsHelper("both", Map.of(
                "io.floci.security-group.helper", "true", "io.floci.owner", "4566",
                "floci.security-group-helper", "true", "floci_owner_port", "4566"));
        Container disagreeing = exitedEcsHelper("disagreeing", Map.of(
                "io.floci.security-group.helper", "true", "io.floci.owner", "4566",
                "floci.security-group-helper", "true", "floci_owner_port", "4567"));
        when(byNewKeys.exec()).thenReturn(List.of(newOnly, both, disagreeing));
        when(byLegacyKeys.exec()).thenReturn(List.of(legacyOnly, both, disagreeing));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.rawManager(dockerClient,
                mock(ContainerBuilder.class), lifecycleManager, config, mock(EmbeddedDnsServer.class));

        manager.quarantineSurvivingNamespaces();

        verify(lifecycleManager).removeIfExists("new-only");
        verify(lifecycleManager).removeIfExists("legacy-only");
        verify(lifecycleManager).removeIfExists("both");
        verify(lifecycleManager, never()).removeIfExists("disagreeing");
    }

    // Catches: a connection that breaks while a ruleset is sent failing the namespace.
    @Test
    void aRulesetThatLosesItsConnectionIsSentAgain() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Info linux = mock(Info.class);
        when(linux.getOsType()).thenReturn("linux");
        when(linux.getArchitecture()).thenReturn("amd64");
        when(dockerClient.infoCmd().exec()).thenReturn(linux);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(image.getOs()).thenReturn("linux");
        when(image.getArch()).thenReturn("amd64");
        when(dockerClient.inspectImageCmd(anyString()).exec()).thenReturn(image);
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn("172.18.0.5");
        when(dockerClient.inspectContainerCmd("helper-1").exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of("floci-net", network));

        nftExitsWith(dockerClient, 0);
        List<String> sent = new CopyOnWriteArrayList<>();
        ExecCreateCmd create = dockerClient.execCreateCmd("helper-1").withAttachStdout(true).withAttachStderr(true);
        ExecCreateCmd policy = create.withCmd("any");
        when(create.withCmd(any(String[].class))).thenAnswer(invocation -> {
            sent.add(SecurityGroupFirewallPeerFixture.policyIn(
                    Arrays.stream(invocation.getArguments()).toArray(String[]::new)));
            if (sent.size() == 1) {
                throw new RuntimeException(new IOException("Broken pipe"));
            }
            return policy;
        });

        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("helper-1", Map.of(), Map.of()));
        when(lifecycleManager.resolveContainerNetworkIp("helper-1", "floci-net")).thenReturn("172.18.0.5");
        SecurityGroupFirewallManager manager = new SecurityGroupFirewallManager(dockerClient,
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager, config,
                embeddedDnsServer);

        SecurityGroupFirewallManager.Namespace namespace = manager.createNamespace("ecs", "abc123",
                "000000000000", "us-east-1", Optional.of("floci-net"), Map.of(), Map.of(), "127.0.0.1", List.of());

        assertEquals("172.18.0.5", namespace.transportAddress());
        String whole = SecurityGroupNftCompiler.initialRuleset();
        assertEquals(List.of(whole, whole), sent);
        verify(lifecycleManager, never()).removeIfExists("helper-1");
    }

    /** A stopped helper runs only with its default-deny table: started, then given the table, and left running. */
    @Test
    void aStoppedHelperIsStartedAgainWithItsDefaultDenyTable() {
        DockerClient dockerClient = dockerWithHelper(false);
        nftExitsWith(dockerClient, 0);

        enforcing(dockerClient).restartNamespace("helper-1");

        InOrder order = inOrder(dockerClient);
        order.verify(dockerClient).startContainerCmd("helper-1");
        order.verify(dockerClient).execCreateCmd("helper-1");
        verify(dockerClient, never()).stopContainerCmd(anyString());
    }

    /** Another start may have restarted the helper and installed its policy, which the default table must not replace. */
    @Test
    void aHelperAlreadyStartedAgainKeepsTheTableItHas() {
        DockerClient dockerClient = dockerWithHelper(true);

        enforcing(dockerClient).restartNamespace("helper-1");

        verify(dockerClient, never()).startContainerCmd(anyString());
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    /** Left running without a table, it would pass for a restored helper to the next start. */
    @Test
    void aRestartedHelperThatGetsNoTableIsStoppedAgain() {
        DockerClient dockerClient = dockerWithHelper(false);
        nftExitsWith(dockerClient, 1);

        assertThrows(IllegalStateException.class, () -> enforcing(dockerClient).restartNamespace("helper-1"));

        verify(dockerClient).stopContainerCmd("helper-1");
    }

    private static DockerClient dockerWithHelper(boolean running) {
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("helper-1").exec().getState().getRunning()).thenReturn(running);
        return dockerClient;
    }

    private SecurityGroupFirewallManager enforcing(DockerClient dockerClient) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        // The record the helper got when it was made: without one no policy is written to it.
        new PolicyWriterJournal(config).initialize("helper-1");
        return new SecurityGroupFirewallManager(dockerClient, mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), config, mock(EmbeddedDnsServer.class));
    }

    /** The ruleset installed in the container {@code helper-1} ends with {@code exitCode}. */
    private static void nftExitsWith(DockerClient dockerClient, long exitCode) {
        ExecStartCmd execStart = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd(any())).thenReturn(execStart);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execCreateCmd("helper-1").withAttachStdout(true).withAttachStderr(true)
                .withCmd(any(String[].class)).exec().getId()).thenReturn("policy-exec-1");
        when(dockerClient.inspectExecCmd("policy-exec-1").exec().getId()).thenReturn("policy-exec-1");
        when(dockerClient.inspectExecCmd("policy-exec-1").exec().getContainerID()).thenReturn("helper-1");
        when(dockerClient.inspectExecCmd("policy-exec-1").exec().isRunning()).thenReturn(false);
        when(dockerClient.inspectExecCmd("policy-exec-1").exec().getExitCodeLong()).thenReturn(exitCode);
    }

    private static Container exitedEcsHelper(String id, Map<String, String> ownerLabels) {
        Map<String, String> labels = new HashMap<>(ownerLabels);
        labels.put("io.floci.service", "ecs");
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getState()).thenReturn("exited");
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    @Test
    void overlappingVpcDnsOriginsUseTheirControlAddressAndLiveVpcAttachment() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(true);
        when(config.port()).thenReturn(4650);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.manager(docker, config);
        String[] accounts = {"111111111111", "222222222222"};
        Container[] observed = new Container[2];
        for (int index = 0; index < accounts.length; index++) {
            String helper = "helper-" + index;
            String control = "172.18.0." + (index + 2);
            String network = VpcNetworkManager.nativeNetworkName(config, accounts[index],
                    "us-east-1", "vpc-default");
            observed[index] = dnsHelper(helper, "running", control);
            Map<String, ContainerNetwork> networks = new HashMap<>(
                    observed[index].getNetworkSettings().getNetworks());
            networks.put(network, new ContainerNetwork());
            when(observed[index].getNetworkSettings().getNetworks()).thenReturn(networks);
            when(docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks()).thenReturn(networks);
            manager.register(new SecurityGroupNftCompiler.Endpoint(accounts[index], "us-east-1", "vpc-default",
                    "eni-" + index, "10.0.1.10", control, Set.of(), List.of(), Set.of("10.0.1.10")),
                    helper, Map.of());
        }
        when(docker.listContainersCmd().withShowAll(true).withIdFilter(any(List.class)).exec())
                .thenReturn(List.of(observed));
        manager.retireDnsOrigins();
        assertTrue(manager.vpcForClient("10.0.1.10").isEmpty(), "repeated private addresses cannot identify DNS callers");
        for (int index = 0; index < accounts.length; index++) {
            assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc(accounts[index], "us-east-1", "vpc-default")),
                    manager.vpcForClient("172.18.0." + (index + 2)));
        }
        assertThrows(IllegalStateException.class, () -> manager.register(
                new SecurityGroupNftCompiler.Endpoint(accounts[0], "us-east-1", "vpc-default",
                        "eni-duplicate", "10.0.1.10", "172.18.0.4", Set.of(), List.of(), Set.of("10.0.1.10")),
                "duplicate", Map.of()));
        assertThrows(IllegalStateException.class, () -> manager.register(
                new SecurityGroupNftCompiler.Endpoint("333333333333", "us-east-1", "vpc-other",
                        "eni-control", "10.0.2.10", "172.18.0.2", Set.of(), List.of(), Set.of("10.0.2.10")),
                "collision", Map.of()));

        Container detached = dnsHelper("helper-0", "running", "172.18.0.2");
        when(docker.listContainersCmd().withShowAll(true).withIdFilter(any(List.class)).exec())
                .thenReturn(List.of(detached, observed[1]));
        manager.retireDnsOrigins();
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty(), "a detached VPC must lose its private DNS identity");
        assertTrue(manager.vpcForClient("172.18.0.3").isPresent(), "the other account keeps its DNS identity");
    }

    @ParameterizedTest
    @ValueSource(strings = {"172.18.0.2", "10.0.1.10"})
    void losingEitherInterfaceWithdrawsBothDnsOriginsBeforeWaitingForTheFirewall(String survivingAddress)
            throws Exception {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        Container observed = dnsHelper("helper-a", "running", survivingAddress);
        when(listing.exec()).thenReturn(List.of(observed));
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a",
                "eni-a", "10.0.1.10", "172.18.0.2", Set.of(), List.of(), Set.of("10.0.1.10")),
                "helper-a", Map.of());
        assertTrue(manager.vpcForClient("172.18.0.2").isPresent());
        assertTrue(manager.vpcForClient("10.0.1.10").isPresent());

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> retirement;
            synchronized (manager) {
                retirement = executor.submit(manager::retireDnsOrigins);
                await().atMost(2, TimeUnit.SECONDS)
                        .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                        .until(() -> manager.vpcForClient("172.18.0.2").isEmpty()
                                && manager.vpcForClient("10.0.1.10").isEmpty());
            }
            retirement.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void aNewPrimaryAddressCannotTakeAnExistingVpcInterfaceIdentity() {
        SecurityGroupFirewallManager manager = dnsManager(mock(DockerClient.class));
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a",
                "eni-a", "10.0.1.10", "172.18.0.2", Set.of(), List.of(), Set.of("10.0.1.10")),
                "helper-a", Map.of());

        assertThrows(IllegalStateException.class, () -> registerOrigin(
                manager, "eni-b", "helper-b", "10.0.1.10", "vpc-b"));
        assertEquals(Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-a")),
                manager.vpcForClient("10.0.1.10"));
        assertTrue(manager.vpcForClient("172.18.0.2").isPresent());
    }

    @Test
    void compatibilityDnsOriginsRetainTheLiveIpv6ControlAddressAfterPolicyUpdate() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        SecurityGroupFirewallManager manager = dnsManager(docker);
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a",
                "eni-a", "10.0.1.10", List.of("2001:db8:1::10"), "172.18.0.2", "fd00::2",
                Set.of(), List.of()), "helper-a", Map.of());
        Container helper = dnsHelper("helper-a", "running", "172.18.0.2");
        when(helper.getNetworkSettings().getNetworks().get("transport").getGlobalIPv6Address())
                .thenReturn("fd00::2");
        when(docker.listContainersCmd().withShowAll(true).withIdFilter(any(List.class)).exec())
                .thenReturn(List.of(helper));
        manager.updateIpv6Addresses("eni-a", List.of("2001:db8:1::11"));
        manager.retireDnsOrigins();
        assertEquals(manager.vpcForClient("172.18.0.2"), manager.vpcForClient("fd00::2"));
        assertTrue(manager.vpcForClient("fd00::2").isPresent());
        when(helper.getNetworkSettings().getNetworks().get("transport").getGlobalIPv6Address())
                .thenReturn("");
        manager.retireDnsOrigins();
        assertTrue(manager.vpcForClient("fd00::2").isEmpty());
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
    }

    @Test
    void isolatedVpcsCannotShareAnIpv6ControlTransport() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(true);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.manager(docker, config);
        String network = VpcNetworkManager.nativeNetworkName(config, "111111111111", "us-east-1", "vpc-a");
        when(docker.inspectContainerCmd("helper-a").exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of(network, new ContainerNetwork()));
        manager.register(new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a",
                "eni-a", "10.0.1.10", List.of("2001:db8:1::10"), "172.18.0.2", "fd00::2",
                Set.of(), List.of(), List.of(), true, Set.of("10.0.1.10", "2001:db8:1::10")),
                "helper-a", Map.of());
        assertThrows(IllegalStateException.class, () -> manager.register(
                new SecurityGroupNftCompiler.Endpoint("222222222222", "us-east-1", "vpc-b",
                        "eni-b", "10.0.1.10", List.of("2001:db8:1::10"), "172.18.0.3", "fd00::2",
                        Set.of(), List.of(), List.of(), true, Set.of("10.0.1.10", "2001:db8:1::10")),
                "helper-b", Map.of()));
        assertTrue(manager.vpcForClient("172.18.0.2").isPresent());
        assertTrue(manager.vpcForClient("172.18.0.3").isEmpty());
    }

    @Test
    void isolatedEndpointWithoutTheNativeAttachmentNeverPublishesDnsIdentity() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(true);
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.manager(docker, config);
        when(docker.inspectContainerCmd("helper-a").exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of("transport", new ContainerNetwork()));
        assertThrows(IllegalStateException.class, () -> manager.register(
                new SecurityGroupNftCompiler.Endpoint("111111111111", "us-east-1", "vpc-a",
                        "eni-a", "10.0.1.10", "172.18.0.2", Set.of(), List.of(), List.of(), true,
                        Set.of("10.0.1.10")), "helper-a", Map.of()));
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
        assertTrue(manager.vpcForClient("10.0.1.10").isEmpty());
    }

    @Test
    void aHelperForADualStackGuestStartsItsNamespaceWithIpv6Enabled() {
        List<ContainerSpec> helpers = helperSpecs(true, Optional.empty(),
                manager -> manager.createNamespace("ec2", "i-1", "000000000000",
                        "us-east-1", Optional.empty(), Map.of(22, 2201), Map.of(), "127.0.0.1", null, true),
                manager -> manager.createNamespace("ec2", "i-2", "000000000000",
                        "us-east-1", Optional.empty(), Map.of(22, 2202), Map.of(), "127.0.0.1", null, false));

        assertEquals(Map.of("net.ipv6.conf.all.disable_ipv6", "0", "net.ipv6.conf.default.disable_ipv6", "0",
                CallerRelay.ACCEPT_MARK, "1", CallerRelay.REFLECT_MARK, "1"),
                helpers.get(0).linuxOptions().networkSysctls());
        assertEquals(Map.of("net.ipv6.conf.IFNAME.disable_ipv6", "0"),
                helpers.get(0).linuxOptions().endpointSysctls(),
                "Docker turns IPv6 off on an IPv4-only network's interface unless its endpoint asks otherwise");
        assertEquals(Map.of(CallerRelay.ACCEPT_MARK, "1", CallerRelay.REFLECT_MARK, "1"),
                helpers.get(1).linuxOptions().networkSysctls(),
                "a helper for an IPv4-only workload keeps Docker's default");
        assertEquals(Map.of(), helpers.get(1).linuxOptions().endpointSysctls());
    }

    /** A shared helper needs no enforcement, and combines the same chosen hosts, IPv6 and credential addresses. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void helperCarriesExactlyTheHostsItsServiceChooses(boolean shared) {
        ContainerSpec helper = helperSpecs(!shared, Optional.of("172.18.0.2"), manager -> {
            if (shared) {
                manager.createSharedNamespace("ecs", "task-1", "000000000000", "us-east-1", Optional.of("floci-net"),
                        Map.of(8080, 0), Map.of(), "127.0.0.1", List.of("db.internal:10.0.0.5"), true,
                        List.of("169.254.170.1"));
            } else {
                manager.createNamespace("ec2", "i-1", "000000000000", "us-east-1", Optional.of("floci-net"),
                        Map.of(8080, 0), Map.of(), "127.0.0.1", List.of("db.internal:10.0.0.5"), true,
                        List.of("169.254.170.1"));
            }
        }).getFirst();

        assertEquals(List.of("db.internal:10.0.0.5"), helper.extraHosts(),
                "workloads get only the entries their service passes, not host.docker.internal");
        assertEquals(List.of("169.254.170.1"), helper.linkLocalIps());
        assertTrue(helper.init(), "a process that a script leaves behind is waited for");
        Map<String, String> sysctls = new HashMap<>(Map.of("net.ipv6.conf.all.disable_ipv6", "0",
                "net.ipv6.conf.default.disable_ipv6", "0"));
        if (!shared) {
            sysctls.put(CallerRelay.ACCEPT_MARK, "1");
            sysctls.put(CallerRelay.REFLECT_MARK, "1");
        }
        assertEquals(sysctls, helper.linuxOptions().networkSysctls());
        assertEquals(Map.of("net.ipv6.conf.IFNAME.disable_ipv6", "0"), helper.linuxOptions().endpointSysctls(),
                "the interface workloads see as eth0 keeps IPv6, so it has its fe80:: address");
        assertTrue(helper.hasNetworkConfiguration());
    }

    /** The helper spec each of {@code creates} asks for, on a Linux Docker host that fails the start after the spec. */
    @SafeVarargs
    private static List<ContainerSpec> helperSpecs(boolean enforcement, Optional<String> dnsServer,
                                                   Consumer<SecurityGroupFirewallManager>... creates) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(enforcement);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Info linux = mock(Info.class);
        when(linux.getOsType()).thenReturn("linux");
        when(linux.getArchitecture()).thenReturn("amd64");
        when(dockerClient.infoCmd().exec()).thenReturn(linux);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(image.getOs()).thenReturn("linux");
        when(image.getArch()).thenReturn("amd64");
        when(dockerClient.inspectImageCmd(anyString()).exec()).thenReturn(image);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(dnsServer);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenThrow(new IllegalStateException("stop after the spec"));
        SecurityGroupFirewallManager manager = SecurityGroupDnsFixture.rawManager(dockerClient,
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager, config,
                embeddedDnsServer);
        for (Consumer<SecurityGroupFirewallManager> create : creates) {
            assertThrows(IllegalStateException.class, () -> create.accept(manager));
        }
        ArgumentCaptor<ContainerSpec> helpers = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(creates.length)).createAndStart(helpers.capture());
        return helpers.getAllValues();
    }

    @Test
    void ipv6PolicyRefreshRetainsDnsRetirementIdentity() {
        ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(listing.exec()).thenReturn(List.of());
        SecurityGroupFirewallManager manager = dnsManager(listingDocker(listing));
        registerOrigin(manager, "eni-a", "helper-a", "172.18.0.2", "vpc-a");
        manager.updateIpv6Addresses("eni-a", List.of("2001:db8::10"));
        clearInvocations(manager);

        manager.retireDnsOrigins();

        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
        verify(manager).refreshSurvivors();
    }
}
