package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.NetworkNamespaceLease;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ListedContainers;
import io.floci.aws.services.ec2.SecurityGroupDnsFixture;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VpcPublicPeerRoutingTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class, RETURNS_DEEP_STUBS));
    private final ContainerBuilder containers = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
    private final Queue<Runnable> queued = new ArrayDeque<>();
    private VpcRoutingManager manager = new VpcRoutingManager(
            config, ec2, vpcs, docker, containers, lifecycle, JSON, endpoint);
    private final Map<String, List<String>> scripts = new LinkedHashMap<>();
    private static final String CLOSED_FIRST = "> \"$floci_scripts-owner\"";
    /** What the shell of each helper's first script is given ahead of the script. */
    private final Map<String, String> beginnings = new ConcurrentHashMap<>();
    private final List<Route> routes = new ArrayList<>();
    private final InternetGateway gateway = new InternetGateway();

    /** Catches: a helper that takes no routes, as its first script is none that closes it. */
    @AfterEach
    void everyHelperIsClosedBeforeAnyOtherScriptRunsInIt() {
        beginnings.forEach((helper, beginning) ->
                assertTrue(beginning.contains(CLOSED_FIRST), helper + " begins with " + beginning));
    }

    @BeforeEach
    void prepareNativeTopology() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        // EC2 peer routing must not depend on whether the optional AWS API bridge runs.
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(false);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("public-peers"));
        when(vpcs.enabled()).thenReturn(true);
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, "vpc")).thenReturn(Optional.of("10.0.0.0/16"));
        routes.add(route("10.0.0.0/16", "local", "active"));
        routes.add(route("0.0.0.0/0", "igw", "active"));
        RouteTable table = new RouteTable();
        table.setVpcId("vpc");
        table.setRoutes(routes);
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        main.setAssociationState("associated");
        table.setAssociations(List.of(main));
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(List.of(table));
        when(ec2.natGatewaysAsStored(REGION)).thenReturn(List.of());
        gateway.setInternetGatewayId("igw");
        InternetGatewayAttachment attached = new InternetGatewayAttachment();
        attached.setVpcId("vpc");
        attached.setState("available");
        gateway.setAttachments(List.of(attached));
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of(gateway));

        Network publicNetwork = mock(Network.class);
        when(publicNetwork.getId()).thenReturn("public-network");
        String owner = ContainerStorageHelper.ownerIdentity(config);
        when(publicNetwork.getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.OWNER_LABEL, owner,
                ContainerStorageHelper.COMPONENT_LABEL, "vpc-public-transport"));
        when(publicNetwork.getOptions()).thenReturn(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"));
        String name = ContainerStorageHelper.resourceName(config, "vpc-public-transport", null, "network");
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenReturn(publicNetwork);
        when(docker.inspectNetworkCmd().withNetworkId("public-network").exec()).thenReturn(publicNetwork);
        when(publicNetwork.getContainers()).thenReturn(Map.of());
        manager.others = queued::add;
    }

    /** Runs the passes that a registration has left to the background. */
    private void routeOthers() {
        for (Runnable pass = queued.poll(); pass != null; pass = queued.poll()) {
            pass.run();
        }
    }

    @Test
    void sharedUpstreamRetainsSyntheticRoutePolicyAndNativeCallerSource() {
        prepareSharedUpstream();
        admit("first", 2, true);
        admit("second", 3, true);

        for (String helper : List.of("first", "second")) {
            String script = latest(helper);
            assertTrue(script.contains("\n192.0.2.1 via 240.0.0.1 dev eth2 "));
            assertTrue(script.contains("egress ip daddr 192.0.2.1 oifname \"eth2\" counter accept"));
            assertTrue(script.contains("ip daddr 192.0.2.1 tcp dport 443 dnat to 172.18.0.20:8443"));
            assertTrue(script.contains("type filter hook postrouting priority filter;"));
            assertTrue(script.contains("ct original proto-dst 443 ip daddr 172.18.0.20"
                    + " tcp dport 8443 oifname \"eth0\" counter accept"));
            assertFalse(script.contains("egress ip daddr 172.18.0.20"),
                    "Direct upstream access must not gain a route-policy exception");
        }
        assertTrue(latest("first").contains("ct original proto-dst 443 snat to 172.18.0.2"));
        assertTrue(latest("second").contains("ct original proto-dst 443 snat to 172.18.0.3"));
    }

    /** The pass holds the routing monitor, and each question is a command in a container, one after another. */
    @Test
    void aPassAsksForTheBridgesInterfaceOnceAndForNoInstancesOwn() {
        prepareSharedUpstream();
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        List<String> helpers = List.of("first", "second", "third", "fourth");
        for (String helper : helpers) {
            admit(helper, 2 + helpers.indexOf(helper), true);
        }
        clearInvocations(docker);

        manager.reconcile();

        verify(docker, times(1)).execCreateCmd("aws-api");
        helpers.forEach(helper -> verify(docker, never()).execCreateCmd(helper));
        helpers.forEach(helper -> assertTrue(latest(helper).contains("dnat to 172.18.0.20:8443")));
    }

    /**
     * Docker locks a container while it waits for its turn to join or leave a network, and an inspection waits for that
     * lock. A pass that inspected the instances would wait with each, and what starts waits for a pass.
     */
    @Test
    void aPassAsksForAllInstancesInOneCallAndInspectsNone() {
        prepareSharedUpstream();
        List<String> helpers = List.of("first", "second", "third");
        for (String helper : helpers) {
            admit(helper, 2 + helpers.indexOf(helper), true);
        }
        routes.addFirst(route("172.18.0.4/32", "igw", "blackhole"));
        ListContainersCmd list = docker.listContainersCmd();
        List<Container> running = list.withIdFilter(helpers).exec();
        ListContainersCmd all = mock(ListContainersCmd.class);
        when(all.exec()).thenReturn(running);
        doReturn(all).when(list).withIdFilter(any());
        for (String helper : helpers) {
            doThrow(new AssertionError(helper + " waits for its turn at Docker, and the pass with it"))
                    .when(docker).inspectContainerCmd(helper);
        }

        manager.reconcile();

        verify(all).exec();
        assertTrue(latest("first").contains("\n172.18.0.4 dev eth1 "), latest("first"));
    }

    /** A restart gives the container a new namespace, which has no rules and may name its interfaces otherwise. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPassFindsTheInterfacesOfARestartedInstanceAgain(boolean renamed) {
        admit("first", 2, true);
        admit("second", 3, true);
        admit("third", 4, true);
        routes.addFirst(route("172.18.0.4/32", "igw", "blackhole"));
        manager.reconcile();
        assertFirstRoutesThrough("eth2", "eth0", "eth1");
        attachments("first", 2, "-2");
        if (renamed) {
            interfaces("first", "240.0.0.2", "172.18.0.2", "10.0.2.10");
        }
        scripts.get("first").clear();

        manager.reconcile();

        assertEquals(1, scripts.get("first").size());
        if (renamed) {
            assertFirstRoutesThrough("eth0", "eth1", "eth2");
        } else {
            assertFirstRoutesThrough("eth2", "eth0", "eth1");
        }
        clearInvocations(docker);
        manager.reconcile();
        verify(docker, never()).execCreateCmd("first");
    }

    /** Its peer is reached over the transport network, and a destination without a route is lost on the VPC's. */
    private void assertFirstRoutesThrough(String transport, String publicNetwork, String vpc) {
        String script = latest("first");
        assertTrue(script.contains("\n172.18.0.3 via 240.0.0.3 dev " + transport + " "), script);
        assertTrue(script.contains("incoming iifname \"" + publicNetwork + "\" ip daddr 172.18.0.2 dnat"), script);
        assertTrue(script.contains("\n172.18.0.4 dev " + vpc + " "), script);
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "blackhole"})
    void metadataOnlyTransitGatewayRoutesDoNotWithdrawPublicTranslation(String state) {
        prepareSharedUpstream();
        admit("first", 2, true);
        Route transit = route("192.0.2.1/32", null, state);
        transit.setTransitGatewayId("tgw-metadata");
        routes.add(0, transit);

        manager.reconcile();

        String script = latest("first");
        assertTrue(script.contains("ip daddr 192.0.2.1 tcp dport 443 dnat to 172.18.0.20:8443"));
        assertTrue(script.contains("egress ip daddr 192.0.2.1 oifname \"eth2\" counter accept"));
        assertFalse(script.contains("egress ip daddr 192.0.2.1 counter drop"));
        assertTrue(routes.contains(transit));
        assertEquals(state, transit.getState());
    }

    @Test
    void apiBlackholeWithdrawsTranslationAndRestoringTheRouteReinstatesIt() {
        prepareSharedUpstream();
        admit("first", 2, true);
        routes.add(0, route("192.0.2.1/32", "igw", "blackhole"));

        manager.reconcile();

        assertTrue(latest("first").contains("egress ip daddr 192.0.2.1 counter drop"));
        assertTrue(latest("first").contains("flush chain ip floci_native_api destination"));
        assertTrue(latest("first").contains("add rule ip floci_native_api egress meta l4proto tcp"
                + " ct direction original ct status dnat ct original ip daddr 192.0.2.1 counter drop"));
        assertFalse(latest("first").contains("dnat to 172.18.0.20"));
        routes.removeFirst();
        manager.reconcile();
        assertTrue(latest("first").contains("dnat to 172.18.0.20:8443"));
        gateway.setAttachments(List.of());
        manager.reconcile();
        assertFalse(latest("first").contains("dnat to 172.18.0.20"));
    }

    @Test
    void nativeAlbAndApiRoutesWithdrawIndependentlyWithoutDirectParentAccess() {
        prepareSharedUpstream();
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        admit("first", 2, true);
        assertTrue(latest("first").contains("\n192.0.2.2 via 240.0.0.1 dev eth2 "));
        assertTrue(latest("first").contains("dnat to 172.18.0.20:8443"));

        routes.addFirst(route("192.0.2.2/32", "igw", "blackhole"));
        manager.reconcile();
        assertTrue(latest("first").contains("egress ip daddr 192.0.2.2 counter drop"));
        assertTrue(latest("first").contains("dnat to 172.18.0.20:8443"));
        routes.removeFirst();
        routes.addFirst(route("192.0.2.1/32", "igw", "blackhole"));
        manager.reconcile();
        assertTrue(latest("first").contains("\n192.0.2.2 via 240.0.0.1 dev eth2 "));
        assertFalse(latest("first").contains("dnat to 172.18.0.20"));
        assertFalse(latest("first").contains("egress ip daddr 172.18.0.20"));

        gateway.setAttachments(List.of());
        manager.reconcile();
        assertTrue(latest("first").contains("egress ip daddr 192.0.2.2 counter drop"));
        assertFalse(latest("first").contains("\n192.0.2.2 via "));
    }

    @Test
    void nativeHttpsKeepsItsOwnedSniListenerPath() {
        prepareSharedUpstream();
        when(config.network().vpcRouting().publicAwsApiNativeHttps()).thenReturn(true);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        admit("first", 2, true);

        assertTrue(latest("first").contains("\n192.0.2.1 via 240.0.0.1 dev eth2 "));
        assertFalse(latest("first").contains("dnat to 172.18.0.20"));
    }

    @Test
    void upstreamOnAnotherBridgeKeepsTheExistingRelay() {
        prepareSharedUpstream();
        when(containers.resolveDockerNetwork(any())).thenReturn(Optional.of("other-network"));
        Network other = mock(Network.class);
        when(other.getId()).thenReturn("other-network");
        when(other.getDriver()).thenReturn("bridge");
        when(docker.inspectNetworkCmd().withNetworkId("other-network").exec()).thenReturn(other);
        admit("first", 2, true);

        assertTrue(latest("first").contains("\n192.0.2.1 via 240.0.0.1 dev eth2 "));
        assertFalse(latest("first").contains("dnat to 172.18.0.20"));
    }

    @Test
    void removedUpstreamMembershipWithdrawsDirectTranslation() {
        prepareSharedUpstream();
        admit("first", 2, true);
        when(docker.inspectNetworkCmd().withNetworkId("control-network").exec().getContainers())
                .thenReturn(Map.of());

        manager.reconcile();

        assertFalse(latest("first").contains("dnat to 172.18.0.20"));
        assertTrue(latest("first").contains("flush chain ip floci_native_api destination"));
    }

    @Test
    void privateCallerDoesNotReceiveDirectPublicApiTranslation() {
        prepareSharedUpstream();
        prepareNamespace("first", 2, true);
        manager.register(identity("first", 2), "first", List.of());

        assertFalse(latest("first").contains("floci_native_api"));
        assertTrue(latest("first").contains("egress ip daddr 192.0.2.1 counter drop"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stoppedPublicCallerDoesNotQuarantineSurvivors(boolean detachInterfaces) {
        prepareSharedUpstream();
        admit("first", 2, true);
        admit("second", 3, true);
        stopped("second");
        if (detachInterfaces) {
            when(docker.inspectContainerCmd("second").exec().getNetworkSettings().getNetworks()).thenReturn(Map.of());
        }

        assertDoesNotThrow(manager::reconcile);

        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
        assertTrue(latest("first").contains("dnat to 172.18.0.20:8443"));
        assertTrue(latest("first").contains("egress ip daddr 172.18.0.3 counter drop"));
        assertFalse(latest("first").contains("via 240.0.0.3"));
        assertThrows(ConflictException.class, () -> manager.unregister(ACCOUNT, REGION, "second"),
                "A stopped caller still belongs to its owner until namespace users are retired");
        verify(docker, never()).startContainerCmd("second");
        verify(docker, never()).removeContainerCmd("second");
        verify(docker, never()).stopContainerCmd("first");
    }

    @Test
    void stoppedPublicCallerWithdrawsCachedRoutesWhenThePublicAwsApiIsOff() {
        admit("first", 2, true);
        admit("second", 3, true);
        verify(docker, never()).stopContainerCmd("second");
        stopped("second");

        assertDoesNotThrow(manager::reconcile);

        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
        assertTrue(latest("first").contains("egress ip daddr 172.18.0.3 counter drop"));
        assertFalse(latest("first").contains("via 240.0.0.3"));
        verify(docker, never()).startContainerCmd("second");
        verify(docker, never()).removeContainerCmd("second");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedPolicyExecWithdrawsAHelperStoppedDuringTheCommand(boolean absent) {
        admit("first", 2, true);
        admit("second", 3, true);
        InspectContainerResponse inspection = docker.inspectContainerCmd("second").exec();
        AtomicBoolean commandFailed = new AtomicBoolean();
        when(inspection.getState().getRunning()).thenAnswer(invocation -> !commandFailed.get());
        when(docker.inspectContainerCmd("second").exec()).thenAnswer(invocation -> {
            if (absent && commandFailed.get()) {
                throw new NotFoundException("namespace removed during exec");
            }
            return inspection;
        });
        when(docker.inspectExecCmd("second-exec").exec().getExitCodeLong()).thenAnswer(invocation -> {
            commandFailed.set(true);
            return 137L;
        });
        gateway.setAttachments(List.of());

        assertDoesNotThrow(manager::reconcile);

        assertTrue(commandFailed.get(), "The helper must stop after its routing command starts");
        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
        assertTrue(latest("first").contains("accept"), "The healthy helper must retain its local route policy");
        assertFalse(latest("first").contains("via 240.0.0.3"));
        verify(docker, never()).stopContainerCmd("first");
        verify(docker, never()).startContainerCmd("second");
        verify(docker, never()).removeContainerCmd("second");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedPolicyExecStillFailsForRunningOrIndeterminateHelpers(boolean indeterminate) {
        admit("first", 2, true);
        admit("second", 3, true);
        when(docker.inspectContainerCmd("second").exec().getState().getRunning())
                .thenReturn(indeterminate ? null : true);
        when(docker.inspectExecCmd("second-exec").exec().getExitCodeLong()).thenReturn(137L);
        gateway.setAttachments(List.of());

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcile);

        assertTrue(failure.getMessage().startsWith("Cannot reconcile native VPC routing:"));
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        assertFalse(latest("first").contains("accept"), "An unconfirmed exec failure must retain quarantine");
        assertFalse(latest("second").contains("accept"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"single", "batch", "strict"})
    void routeUpdatesExcludeHelpersWhoseOwnerHasStartedRemoval(String removal) {
        SecurityGroupFirewallManager firewall = SecurityGroupDnsFixture.manager(
                mock(DockerClient.class), config, lifecycle, manager);
        admit("first", 2, true);
        admit("second", 3, true);
        firewall.register(identity("second", 3), "second", Map.of());
        AtomicBoolean removalStarted = new AtomicBoolean();
        doAnswer(invocation -> {
            removalStarted.set(true);
            // Docker can still report RUNNING while removal interrupts a namespace exec.
            when(docker.inspectExecCmd("second-exec").exec().getExitCodeLong()).thenReturn(137L);
            gateway.setAttachments(List.of());

            assertDoesNotThrow(manager::reconcile);
            assertTrue(docker.inspectContainerCmd("second").exec().getState().getRunning());
            assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
            assertTrue(latest("first").contains("accept"), "The surviving helper keeps its local routes");
            assertFalse(latest("first").contains("via 240.0.0.3"));
            missing("second");
            return null;
        }).when(lifecycle).removeIfExistsStrict("second");

        switch (removal) {
            case "single" -> firewall.unregister("second");
            case "batch" -> firewall.unregisterAll(List.of("second"));
            case "strict" -> firewall.removeNamespaceStrict("second");
            default -> fail("Unknown removal path");
        }

        assertTrue(removalStarted.get());
        verify(lifecycle).removeIfExistsStrict("second");
        verify(docker, never()).stopContainerCmd("first");
    }

    @Test
    void failedRouteWithdrawalRetainsOwnerCleanupAndRetriesBeforeRemovingItsHelper() {
        SecurityGroupFirewallManager firewall = SecurityGroupDnsFixture.manager(
                mock(DockerClient.class), config, lifecycle, manager);
        admit("first", 2, true);
        admit("second", 3, true);
        firewall.register(identity("second", 3), "second", Map.of());
        gateway.setAttachments(List.of());
        when(docker.inspectExecCmd("first-exec").exec().getExitCodeLong()).thenReturn(137L);
        doAnswer(invocation -> {
            missing("second");
            return null;
        }).when(lifecycle).removeIfExistsStrict("second");

        assertThrows(IllegalStateException.class, () -> firewall.unregister("second"));
        verify(lifecycle, never()).removeIfExistsStrict("second");

        when(docker.inspectExecCmd("first-exec").exec().getExitCodeLong()).thenReturn(0L);
        assertDoesNotThrow(() -> firewall.unregister("second"));
        verify(lifecycle).removeIfExistsStrict("second");
        assertTrue(latest("first").contains("accept"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void runningCallerWithoutItsPublicInterfaceStillFailsEvenWhenAnotherCallerRetires(boolean retiredPeer) {
        prepareSharedUpstream();
        admit("first", 2, true);
        admit("second", 3, true);
        if (retiredPeer) {
            admit("third", 4, true);
            stopped("third");
        }
        when(docker.inspectContainerCmd("second").exec().getNetworkSettings().getNetworks()).thenReturn(Map.of());

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcile);

        assertEquals("Native public API caller lost its unique public interface", failure.getMessage());
        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));
        assertTrue(manager.publicInstanceAddresses().containsAll(Set.of("172.18.0.2", "172.18.0.3")));
    }

    @Test
    void repeatedInspectionFailurePreservesTheOriginalErrorAndQuarantinesSurvivors() {
        prepareSharedUpstream();
        admit("first", 2, true);
        admit("second", 3, true);
        ConflictException failure = new ConflictException("Docker inspection unavailable");
        when(docker.inspectContainerCmd("second").exec()).thenThrow(failure);

        assertSame(failure, assertThrows(ConflictException.class, manager::reconcile));

        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
    }

    private void prepareSharedUpstream() {
        enablePublicApi();
        when(config.network().vpcRouting().publicAwsApiUpstreamHost()).thenReturn(Optional.of("172.18.0.20"));
        when(config.network().vpcRouting().publicAwsApiUpstreamHttpPort()).thenReturn(8080);
        when(config.network().vpcRouting().publicAwsApiUpstreamHttpsPort()).thenReturn(8443);
        when(containers.resolveDockerNetwork(any())).thenReturn(Optional.of("control-network"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicPeersFollowInternetRoutesWithTheirOwnSourceIdentity(boolean internalControlNetwork) {
        admit("first", 2, internalControlNetwork);
        admit("second", 3, internalControlNetwork);

        String device = "eth2";
        String nextHop = "240.0.0.3";
        assertTrue(latest("first").contains(
                "\n172.18.0.3 via " + nextHop + " dev " + device + " src 10.0.2.10\n"));
        assertTrue(latest("first").contains(
                "egress ip daddr 172.18.0.3 oifname \"" + device + "\" counter accept"));
        assertTrue(latest("first").contains(
                "ip saddr 10.0.2.10 ip daddr 172.18.0.3 snat to 172.18.0.2"));
        assertFalse(latest("first").contains("floci_sg"),
                "Native route admission must leave security-group enforcement to its existing owner");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicApiUsesTheNativeSourceNetworkUnlessItIsInternal(boolean internalControlNetwork) {
        enablePublicApi();
        admit("first", 2, internalControlNetwork);
        admit("second", 3, internalControlNetwork);

        String callerDevice = internalControlNetwork ? "eth2" : "eth0";
        String apiNextHop = internalControlNetwork ? "240.0.0.1" : "172.18.0.254";
        String bridgeDevice = internalControlNetwork ? "eth1" : "eth0";
        String returnGateway = internalControlNetwork ? "240.0.0.2" : "172.18.0.2";
        String installed = latest("first");
        assertTrue(installed.contains("\n192.0.2.1 via " + apiNextHop
                + " dev " + callerDevice + " src 10.0.2.10\n"));
        assertTrue(installed.contains("egress ip daddr 192.0.2.1 oifname \"" + callerDevice + "\" counter accept"));
        assertTrue(installed.contains("outgoing oifname \"" + callerDevice
                + "\" ip saddr 10.0.2.10 ip daddr 192.0.2.1 snat to 172.18.0.2"));
        assertTrue(latest("aws-api").contains("\n172.18.0.2 via "
                + returnGateway + " dev " + bridgeDevice + " src 192.0.2.1\n"));
        assertTrue(latest("aws-api").contains("ingress iifname \"" + bridgeDevice
                + "\" ip saddr 172.18.0.2 ip daddr 192.0.2.1 tcp dport { 80, 443 } counter accept"));
        assertTrue(installed.contains("\n172.18.0.3 via 240.0.0.3 dev eth2 "));
        assertTrue(installed.contains("outgoing oifname \"eth2\" ip saddr 10.0.2.10"
                + " ip daddr 172.18.0.3 snat to 172.18.0.2"));
        assertFalse(installed.contains("floci_sg"));
        assertFalse(installed.contains("snat to 240.0.0.2"));
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
    }

    /** Catches: a bridge that started anew, which takes nothing that opens it, and was offered nothing else. */
    @Test
    void aBridgeThatDidNotTakeItsRulesIsClosedBeforeItIsOfferedThemAgain() {
        enablePublicApi();
        Route blackhole = route("192.0.2.1/32", "igw", "blackhole");
        routes.add(0, blackhole);
        admit("first", 2, false);
        String closed = latest("aws-api");
        routes.remove(blackhole);
        AtomicBoolean refuses = new AtomicBoolean(true);
        when(docker.inspectExecCmd("api-exec").exec().getExitCodeLong()).thenAnswer(invocation ->
                refuses.get() && !latest("aws-api").equals(closed) ? 1L : 0L);
        assertThrows(IllegalStateException.class, manager::reconcile);
        String refused = latest("aws-api");
        int offered = scripts.get("aws-api").size();
        refuses.set(false);

        manager.reconcile();

        assertTrue(refused.contains("ip saddr 172.18.0.2 ip daddr 192.0.2.1"), refused);
        assertEquals(List.of(closed, refused), scripts.get("aws-api").subList(offered, offered + 2));
        assertEquals(offered + 2, scripts.get("aws-api").size());
    }

    @Test
    void publicApiBlackholeWithdrawsItsSourceTranslationAndBridgeCaller() {
        enablePublicApi();
        admit("first", 2, false);
        assertTrue(latest("aws-api").contains("ip saddr 172.18.0.2 ip daddr 192.0.2.1"));
        routes.add(0, route("192.0.2.1/32", "igw", "blackhole"));

        manager.reconcile();

        assertFalse(latest("aws-api").contains("ip saddr 172.18.0.2"));
        assertFalse(latest("aws-api").contains("\n172.18.0.2 via "));
        assertTrue(latest("first").contains("egress ip daddr 192.0.2.1 counter drop"));
        assertFalse(latest("first").contains("ip daddr 192.0.2.1 snat"));
        assertFalse(latest("first").contains("via 172.18.0.254"));
    }

    @Test
    void moreSpecificBlackholeWithdrawsThePeerRouteAndSourceTranslation() {
        admit("first", 2, true);
        admit("second", 3, true);
        assertTrue(latest("first").contains("via 240.0.0.3"));

        routes.add(0, route("172.18.0.3/32", "igw", "blackhole"));
        manager.reconcile();

        assertFalse(latest("first").contains("via 240.0.0.3"));
        assertTrue(latest("first").contains("egress ip daddr 172.18.0.3 counter drop"));
        assertFalse(latest("first").contains("ip daddr 172.18.0.3 snat"));
    }

    @Test
    void detachingTheGatewayWithdrawsBothDirections() {
        admit("first", 2, true);
        admit("second", 3, true);
        assertTrue(latest("first").contains("via 240.0.0.3"));
        gateway.setAttachments(List.of());

        manager.reconcile();

        assertTrue(latest("first").contains("egress ip daddr 172.18.0.3 counter drop"));
        assertTrue(latest("second").contains("egress ip daddr 172.18.0.2 counter drop"));
        assertFalse(latest("first").contains("via 240.0.0.3"));
    }

    @Test
    void privateOnlyEndpointDoesNotGainAnInternetRouteFromItsPublicPeer() {
        prepareNamespace("first", 2, true);
        manager.register(identity("first", 2), "first", List.of());
        admit("second", 3, true);

        assertFalse(latest("first").contains("via 240.0.0.3"));
        assertTrue(latest("first").contains("egress ip daddr 172.18.0.3 counter drop"));
    }

    // Catches: an instance behind an internet gateway reached its peers but no load balancer's public address.
    @Test
    void publicInstanceReachesAPublicFrontendThroughItsInternetGateway() {
        admit("instance", 2, true);
        String address = frontend("balancer", 3);

        String instance = latest("instance");
        assertTrue(instance.contains("\n" + address + " via 240.0.0.3 dev eth2 src 10.0.2.10\n"));
        assertTrue(instance.contains("egress ip daddr " + address + " oifname \"eth2\" counter accept"));
        assertTrue(instance.contains("ip saddr 10.0.2.10 ip daddr " + address + " snat to 172.18.0.2"));
        assertTrue(latest("balancer").contains("\n172.18.0.2 via 240.0.0.2 dev eth2 "));
        assertTrue(latest("balancer").contains("ingress iifname \"eth2\" ip saddr 172.18.0.2 counter accept"));

        gateway.setAttachments(List.of());
        manager.reconcile();

        assertTrue(latest("instance").contains("egress ip daddr " + address + " counter drop"));
        assertFalse(latest("instance").contains(address + " via "));
        assertFalse(latest("balancer").contains("ip saddr 172.18.0.2 counter accept"));
    }

    @Test
    void publicAddressPublicationEndsWhenTheInstanceLosesItsAddress() {
        admit("first", 2, true);
        admit("second", 3, true);
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());

        manager.attachPublicInstance(identity("second", 3), "second", null);

        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
        assertFalse(latest("first").contains("via 240.0.0.3"));
        manager.beginTeardown();
        assertTrue(manager.publicInstanceAddresses().isEmpty());
    }

    @Test
    void aPeersChangeReplacesTheRulesInOneTransaction() {
        prepareNamespace("first", 2, true);
        manager.register(identity("first", 2), "first", List.of("172.18.0.1"));
        manager.attachPublicInstance(identity("first", 2), "first", "172.18.0.2");
        scripts.get("first").clear();

        admit("second", 3, true);

        List<String> updates = scripts.get("first");
        assertEquals(1, updates.size(), "The routes and the rules must share one exec");
        String rules = rules(updates.getFirst());
        assertTrue(rules.contains("flush chain inet floci_vpc_routes egress"));
        assertTrue(rules.contains("egress ip daddr 172.18.0.1 udp dport 53 counter accept"));
        assertTrue(latest("first").contains("via 240.0.0.3"));
    }

    @Test
    void failedRoutingStillQuarantinesAllTrafficIncludingResolvers() {
        prepareNamespace("first", 2, true);
        manager.register(identity("first", 2), "first", List.of("172.18.0.1"));
        when(ec2.describeRouteTables(REGION, List.of(), Map.of()))
                .thenThrow(new IllegalStateException("Topology unavailable"));

        assertThrows(IllegalStateException.class, manager::reconcile);

        assertTrue(latest("first").contains("policy drop;"));
        assertFalse(latest("first").contains("accept"),
                "Failure quarantine must close the resolvers too");
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 6})
    void changedHelpersApplyConcurrentlyWithinABoundedBatch(int count) throws Exception {
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(4);
        for (int index = 0; index < count; index++) {
            admit("helper-" + index, index + 2, true);
        }
        gateway.setAttachments(List.of());
        CountDownLatch writing = new CountDownLatch(Math.min(4, count));
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        for (int index = 0; index < count; index++) {
            String helper = "helper-" + index;
            scripts.get(helper).clear();
            ExecCreateCmd ordinary = docker.execCreateCmd(helper);
            AtomicBoolean first = new AtomicBoolean(true);
            when(docker.execCreateCmd(helper)).thenAnswer(invocation -> {
                if (first.compareAndSet(true, false)) {
                    maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
                    writing.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } finally {
                        active.decrementAndGet();
                    }
                }
                return ordinary;
            });
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = reconcileInBackground(failure);
        try {
            assertTrue(writing.await(5, TimeUnit.SECONDS),
                    "Independent helper writes must overlap instead of serializing the whole fleet");
            assertEquals(Math.min(4, count), active.get());
        } finally {
            release.countDown();
            caller.join(10000);
        }
        assertFalse(caller.isAlive());
        assertNull(failure.get());
        assertEquals(Math.min(4, count), maximum.get());
        for (List<String> updates : scripts.values()) {
            assertEquals(1, updates.size());
            assertTrue(updates.getFirst().contains("ip -4 route show"));
            assertFalse(rules(updates.getFirst()).contains("ip -4 "));
        }
        manager.reconcile();
        for (List<String> updates : scripts.values()) {
            assertEquals(1, updates.size(), "Unchanged policies must not be installed again");
        }
    }

    @Test
    void failedBatchDrainsOtherWritersBeforeQuarantiningHelpers() throws Exception {
        admit("first", 2, true);
        admit("second", 3, true);
        gateway.setAttachments(List.of());
        scripts.values().forEach(List::clear);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);
        ExecCreateCmd firstCommand = docker.execCreateCmd("first");
        AtomicBoolean firstWrite = new AtomicBoolean(true);
        when(docker.execCreateCmd("first")).thenAnswer(invocation -> {
            if (firstWrite.compareAndSet(true, false)) {
                writing.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }
            return firstCommand;
        });
        ExecCreateCmd secondCommand = docker.execCreateCmd("second");
        AtomicBoolean secondWrite = new AtomicBoolean(true);
        IllegalStateException expected = new IllegalStateException("route installation failed");
        when(docker.execCreateCmd("second")).thenAnswer(invocation -> {
            if (secondWrite.compareAndSet(true, false)) {
                assertTrue(writing.await(5, TimeUnit.SECONDS));
                failed.countDown();
                throw expected;
            }
            return secondCommand;
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = reconcileInBackground(failure);
        try {
            assertTrue(failed.await(5, TimeUnit.SECONDS));
            assertTrue(caller.isAlive(), "A failed batch must wait for its outstanding writer");
            assertTrue(scripts.values().stream().allMatch(List::isEmpty),
                    "Quarantine must not race an outstanding policy write");
        } finally {
            release.countDown();
            caller.join(10000);
        }
        assertFalse(caller.isAlive());
        assertSame(expected, failure.get());
        assertEquals(2, scripts.get("first").size(), "The update, then failure quarantine");
        assertTrue(rules(scripts.get("first").getFirst()).contains("counter accept"));
        assertEquals(1, scripts.get("second").size());
        for (String helper : List.of("first", "second")) {
            assertFalse(latest(helper).contains("accept"),
                    "No writer may replace the final failure quarantine");
        }
    }

    /** The rules a script writes. Nothing else in it may take rules away. */
    private static String rules(String script) {
        int start = script.indexOf("\nrules='");
        int end = script.indexOf("\n'\n", start);
        assertFalse((script.substring(0, start) + script.substring(end)).contains("flush chain"), script);
        return script.substring(start, end);
    }

    private Thread reconcileInBackground(AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().start(() -> {
            try {
                manager.reconcile();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
    }

    @Test
    void missingPeerDoesNotBlockAnotherOwnersRetirementOrForgetItsOwnCleanup() {
        admit("first", 2, true);
        admit("second", 3, true);
        admit("third", 4, true);
        missing("second");

        assertDoesNotThrow(() -> manager.unregister(ACCOUNT, REGION, "first"));

        assertEquals(Set.of("172.18.0.4"), manager.publicInstanceAddresses());
        assertFalse(latest("third").contains("via 240.0.0.3"));
        assertTrue(latest("third").contains("egress ip daddr 172.18.0.3 counter drop"));
        verify(docker, never()).removeContainerCmd("second");
        manager.unregister(ACCOUNT, REGION, "third");
        assertThrows(IllegalStateException.class, manager::clear,
                "Missing namespace ownership remains until its service unregisters it");
        manager.unregister(ACCOUNT, REGION, "second");
        assertDoesNotThrow(manager::clear);
    }

    @Test
    void peerDisappearingDuringRouteInstallationIsWithdrawnInTheSameReconciliation() {
        admit("first", 2, true);
        admit("second", 3, true);
        gateway.setAttachments(List.of());
        InspectContainerCmd inspect = docker.inspectContainerCmd("second");
        when(docker.execCreateCmd("second")).thenAnswer(invocation -> {
            when(inspect.exec()).thenThrow(new NotFoundException("namespace absent"));
            throw new NotFoundException("namespace removed during retirement");
        });

        assertDoesNotThrow(manager::reconcile);

        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
        assertTrue(latest("first").contains("egress ip daddr 172.18.0.3 counter drop"));
        assertFalse(latest("first").contains("via 240.0.0.3"));
        verify(docker, never()).stopContainerCmd("first");
    }

    @Test
    void missingExecForAnExistingNamespaceStillFailsAndQuarantinesSurvivors() {
        admit("first", 2, true);
        admit("second", 3, true);
        gateway.setAttachments(List.of());
        ExecCreateCmd ordinary = docker.execCreateCmd("second");
        AtomicBoolean once = new AtomicBoolean();
        NotFoundException failure = new NotFoundException("exec object absent, namespace still present");
        when(docker.execCreateCmd("second")).thenAnswer(invocation -> {
            if (once.compareAndSet(false, true)) {
                throw failure;
            }
            return ordinary;
        });

        assertSame(failure, assertThrows(NotFoundException.class, manager::reconcile));

        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));
        assertDoesNotThrow(manager::reconcile);
    }

    @Test
    void conflictForARunningNamespaceStillFailsAndQuarantinesSurvivors() {
        admit("first", 2, true);
        admit("second", 3, true);
        gateway.setAttachments(List.of());
        ExecCreateCmd ordinary = docker.execCreateCmd("second");
        AtomicBoolean once = new AtomicBoolean();
        ConflictException failure = new ConflictException("exec conflicts, namespace still running");
        when(docker.execCreateCmd("second")).thenAnswer(invocation -> {
            if (once.compareAndSet(false, true)) {
                throw failure;
            }
            return ordinary;
        });

        assertSame(failure, assertThrows(ConflictException.class, manager::reconcile));

        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));
    }

    @Test
    void stoppedFrontendDoesNotPoisonNewRegistrationOrReleaseItsPublicAddress() {
        prepareNamespace("frontend", 2, true);
        manager.register(identity("frontend", 2), "frontend", List.of());
        String address = manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor("frontend", 2), "frontend");
        admit("first", 3, true);
        stopped("frontend");

        assertDoesNotThrow(() -> admit("second", 4, true));

        assertEquals(Set.of("172.18.0.3", "172.18.0.4"), manager.publicInstanceAddresses());
        assertEquals(Optional.of(address), manager.publicAddress(ACCOUNT, REGION, "frontend"));
        assertTrue(latest("first").contains("egress ip daddr " + address + " counter drop"));
        assertTrue(latest("second").contains("egress ip daddr " + address + " counter drop"));
        assertThrows(IllegalStateException.class, () -> manager.unregister(ACCOUNT, REGION, "frontend"),
                "A stopped namespace and its allocation still belong to the frontend owner");
        verify(docker, never()).startContainerCmd("frontend");
        verify(docker, never()).removeContainerCmd("frontend");
        verify(docker, never()).stopContainerCmd("first");
        verify(docker, never()).stopContainerCmd("second");

        // Even an external restart does not restore admission without owner retirement.
        when(docker.inspectContainerCmd("frontend").exec().getState().getRunning()).thenReturn(true);
        clearInvocations(docker);
        assertDoesNotThrow(manager::reconcile);
        verify(docker, never()).execCreateCmd("frontend");
        assertTrue(latest("second").contains("egress ip daddr " + address + " counter drop"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableNatDoesNotPoisonNewRegistrationOrLoseItsReservation(boolean stopped) throws Exception {
        admit("first", 2, true);
        NatGateway nat = installUnrelatedNat();
        manager.reconcile();
        assertTrue(latest("first").contains("via 240.0.0.9"));
        if (stopped) {
            stopped("nat-helper");
        } else {
            missing("nat-helper");
        }

        assertDoesNotThrow(() -> admit("second", 3, true));

        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        assertFalse(latest("first").contains("via 240.0.0.9"));
        assertFalse(latest("second").contains("via 240.0.0.9"));
        verify(docker, never()).stopContainerCmd("first");
        verify(docker, never()).stopContainerCmd("second");
        verify(docker, never()).startContainerCmd("nat-helper");
        verify(docker, never()).removeContainerCmd("nat-helper");

        // Unregistering another owner must not discard the NAT's withdrawal marker.
        manager.unregister(ACCOUNT, REGION, "first");
        clearInvocations(docker);
        assertDoesNotThrow(() -> admit("third", 4, true));
        assertDoesNotThrow(() -> manager.createNat("222222222222", REGION, nat));
        verify(docker, never()).execCreateCmd("nat-helper");
        verify(docker, never()).startContainerCmd("nat-helper");
        assertFalse(latest("third").contains("via 240.0.0.9"));
        manager.unregister(ACCOUNT, REGION, "second");
        manager.unregister(ACCOUNT, REGION, "third");
        assertThrows(IllegalStateException.class, manager::clear,
                "The stopped or absent NAT retains owner cleanup and its native allocation");
    }

    @Test
    void unknownNatInspectionFailurePreservesQuarantineAndTheOriginalConflict() throws Exception {
        admit("first", 2, true);
        installUnrelatedNat();
        manager.reconcile();
        ConflictException original = new ConflictException("NAT exec unavailable");
        IllegalStateException inspectionFailure = new IllegalStateException("Docker inspection unavailable");
        ExecCreateCmd ordinary = docker.execCreateCmd("nat-helper");
        // The write and the question whether the helper still runs commands.
        AtomicInteger refused = new AtomicInteger();
        when(docker.execCreateCmd("nat-helper")).thenAnswer(invocation -> {
            if (refused.incrementAndGet() <= 2) {
                throw original;
            }
            return ordinary;
        });
        when(docker.inspectContainerCmd("nat-helper").exec()).thenThrow(inspectionFailure);
        ec2.describeInternetGateways(REGION, List.of(), Map.of()).getLast().setAttachments(List.of());

        assertSame(original, assertThrows(ConflictException.class, manager::reconcile));

        assertTrue(List.of(original.getSuppressed()).contains(inspectionFailure));
        assertFalse(latest("first").contains("accept"));
        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
    }

    /** It has refused its routes, so nothing is asked of Docker before all are closed. */
    @Test
    void aRunningNatThatTakesNoRoutesClosesEveryNamespaceAtOnce() throws Exception {
        admit("first", 2, true);
        installUnrelatedNat();
        manager.reconcile();
        ConflictException original = new ConflictException("NAT exec unavailable");
        ExecCreateCmd ordinary = docker.execCreateCmd("nat-helper");
        AtomicBoolean once = new AtomicBoolean();
        when(docker.execCreateCmd("nat-helper")).thenAnswer(invocation -> {
            if (once.compareAndSet(false, true)) {
                throw original;
            }
            return ordinary;
        });
        when(docker.inspectContainerCmd("nat-helper").exec())
                .thenThrow(new IllegalStateException("Docker inspection unavailable"));
        ec2.describeInternetGateways(REGION, List.of(), Map.of()).getLast().setAttachments(List.of());

        assertSame(original, assertThrows(ConflictException.class, manager::reconcile));

        assertEquals(0, original.getSuppressed().length);
        assertFalse(latest("first").contains("accept"));
        assertEquals(VpcRoutingCommands.natGuard(), latest("nat-helper"));
        verify(docker, never()).stopContainerCmd("nat-helper");
    }

    @Test
    void inabilityToInspectAnAffectedNamespacePreservesTheOriginalFailure() {
        admit("first", 2, true);
        admit("second", 3, true);
        gateway.setAttachments(List.of());
        NotFoundException original = new NotFoundException("exec object absent");
        IllegalStateException inspectionFailure = new IllegalStateException("Docker inspection unavailable");
        ExecCreateCmd ordinary = docker.execCreateCmd("second");
        InspectContainerResponse present = docker.inspectContainerCmd("second").exec();
        // The write and the question whether the helper still runs commands.
        AtomicInteger refused = new AtomicInteger();
        when(docker.execCreateCmd("second")).thenAnswer(invocation -> {
            if (refused.incrementAndGet() <= 2) {
                throw original;
            }
            return ordinary;
        });
        when(docker.inspectContainerCmd("second").exec()).thenAnswer(invocation -> {
            if (refused.get() > 0) {
                throw inspectionFailure;
            }
            return present;
        });

        assertSame(original, assertThrows(NotFoundException.class, manager::reconcile));

        assertTrue(List.of(original.getSuppressed()).contains(inspectionFailure));
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        assertFalse(latest("first").contains("accept"));
    }

    @Test
    void missingFrontendRetainsItsPublicAddressUntilItsOwnerChecksNamespaceUsers() {
        prepareNamespace("frontend", 2, true);
        manager.register(identity("frontend", 2), "frontend", List.of());
        String address = manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor("frontend", 2), "frontend");
        admit("peer", 3, true);
        missing("frontend");
        gateway.setAttachments(List.of());

        assertDoesNotThrow(manager::reconcile);

        assertEquals(Optional.of(address), manager.publicAddress(ACCOUNT, REGION, "frontend"));
        assertTrue(latest("peer").contains("egress ip daddr " + address + " counter drop"));
        prepareNamespace("replacement", 4, true);
        manager.register(identity("replacement", 4), "replacement", List.of());
        String replacement = manager.attachPublicFrontend(
                ACCOUNT, REGION, interfaceFor("replacement", 4), "replacement");
        assertNotEquals(address, replacement, "Missing namespace addresses are not free allocations");
        verify(docker, never()).removeContainerCmd("frontend");
        assertThrows(IllegalStateException.class, manager::clear);
        Container consumer = mock(Container.class, RETURNS_DEEP_STUBS);
        when(consumer.getId()).thenReturn("surviving-consumer");
        when(consumer.getHostConfig().getNetworkMode()).thenReturn("container:frontend");
        when(docker.listContainersCmd().withShowAll(true).exec()).thenReturn(List.of(consumer));
        IllegalStateException inUse = assertThrows(IllegalStateException.class,
                () -> manager.unregister(ACCOUNT, REGION, "frontend"));
        assertTrue(inUse.getMessage().contains("still has a consumer"));
        assertEquals(Optional.of(address), manager.publicAddress(ACCOUNT, REGION, "frontend"));
        when(docker.listContainersCmd().withShowAll(true).exec()).thenReturn(List.of());
        manager.unregister(ACCOUNT, REGION, "frontend");
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "frontend").isEmpty());
    }

    /** Each address that leaves changes every other namespace's routes, so those that leave together share the passes. */
    @Test
    void frontendsThatLeaveTogetherAreWithdrawnInOnePassAndForgottenInOne() {
        List<String> frontends = List.of("zone-a", "zone-b", "zone-c");
        for (int index = 0; index < frontends.size(); index++) {
            frontend(frontends.get(index), 2 + index);
        }
        frontend("peer", 9);
        assertTrue(latest("peer").contains("\n198.51.100.3 via 240.0.0.4 "));
        int written = scripts.get("peer").size();
        clearInvocations(ec2);

        manager.prepareNamespaceRemovals(Set.copyOf(frontends));

        assertEquals(1, passes());
        assertEquals(written + 1, scripts.get("peer").size());
        for (int host = 1; host <= 3; host++) {
            assertTrue(latest("peer").contains("egress ip daddr 198.51.100." + host + " counter drop"));
        }
        for (String helper : frontends) {
            manager.prepareNamespaceRemoval(helper);
            missing(helper);
        }
        assertEquals(1, passes(), "the removal of each helper finds its routes withdrawn already");

        manager.unregisterAll(frontends);

        assertEquals(2, passes());
        assertEquals(written + 2, scripts.get("peer").size());
        for (int host = 1; host <= 3; host++) {
            assertFalse(latest("peer").contains("198.51.100." + host));
        }
        frontends.forEach(helper -> assertTrue(manager.publicAddress(ACCOUNT, REGION, helper).isEmpty()));
        assertEquals("198.51.100.1", frontend("next", 5), "the addresses are free again");
    }

    // Catches: a deleted load balancer whose interface stays in use for as long as other namespaces' routes are written.
    @Test
    void anInterfaceThatIsDeletedDoesNotWaitForThePassThatForgetsIt() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        frontend("peer", 9);
        manager.prepareNamespaceRemovals(Set.of("zone-a", "zone-b"));
        missing("zone-a");
        missing("zone-b");
        Thread call;
        synchronized (manager) {
            call = Thread.ofPlatform().start(() -> {
                manager.unregisterForGood(List.of("zone-a", "zone-b"), eni -> true);
                manager.unregisterRestForGood(ACCOUNT, REGION, List.of("zone-a", "zone-b"));
            });
            call.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(call.isAlive(), "a pass of others holds the monitor, and the interface is free all the same");
            assertTrue(latest("peer").contains("egress ip daddr 198.51.100.1 counter drop"));
            assertEquals(Optional.of("198.51.100.1"), manager.publicAddress(ACCOUNT, REGION, "zone-a"));
        }
        awaitForgotten("zone-a");
        awaitForgotten("zone-b");
        assertFalse(latest("peer").contains("198.51.100.1 "), latest("peer"));
        assertFalse(latest("peer").contains("198.51.100.2 "), latest("peer"));
    }

    // Catches: an address that is given to a new load balancer while others still refuse it for the one before, or
    // whose new routes the late pass takes away.
    @Test
    void anAddressIsFreeOnlyOnceThePassThatForgetsItsInterfaceIsWritten() throws Exception {
        frontend("zone-a", 2);
        frontend("peer", 9);
        manager.prepareNamespaceRemoval("zone-a");
        missing("zone-a");
        synchronized (manager) {
            Thread call = Thread.ofPlatform().start(() -> manager.unregisterForGood(List.of("zone-a"), eni -> true));
            call.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(call.isAlive());
            assertEquals("198.51.100.3", frontend("early", 5), "the first address is still refused");
        }
        awaitForgotten("zone-a");

        assertEquals("198.51.100.1", frontend("late", 6));

        assertTrue(latest("peer").contains("\n198.51.100.1 via 240.0.0.6 "), latest("peer"));
        assertTrue(latest("peer").contains("\n198.51.100.3 via 240.0.0.5 "), latest("peer"));
        assertFalse(latest("peer").contains("egress ip daddr 198.51.100.1 counter drop"), latest("peer"));
    }

    // Catches: a new load balancer at an address that others still refuse because the pass that was to forget it failed.
    @Test
    void anAddressWhoseLastPassFailedIsRefusedNowhereOnceItsNextInterfaceIsRouted() throws Exception {
        frontend("zone-a", 2);
        frontend("peer", 9);
        manager.prepareNamespaceRemoval("zone-a");
        missing("zone-a");
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of()))
                .thenThrow(new IllegalStateException("topology unavailable")).thenReturn(List.of(gateway));

        manager.unregisterForGood(List.of("zone-a"), eni -> true);
        awaitForgotten("zone-a");

        assertFalse(latest("peer").contains("accept"), "it is closed until its routes can be written");
        assertEquals("198.51.100.1", frontend("next", 5));
        assertTrue(latest("peer").contains("\n198.51.100.1 via 240.0.0.5 "), latest("peer"));
        assertFalse(latest("peer").contains("egress ip daddr 198.51.100.1 counter drop"), latest("peer"));
    }

    @Test
    void anInterfaceThatIsDeletedWaitsWhileItsNamespaceIsThereOrIsNotKnownToBeRefused() throws Exception {
        frontend("there", 2);
        frontend("unasked", 3);
        manager.prepareNamespaceRemoval("there");
        missing("unasked");

        assertThrows(IllegalStateException.class, () -> manager.unregisterForGood(List.of("there"), eni -> true));
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "there").isPresent());
        Thread call;
        synchronized (manager) {
            call = Thread.ofPlatform().start(() -> manager.unregisterForGood(List.of("unasked"), eni -> true));
            awaitWaiting(call);
            assertTrue(call.isAlive(), "no pass has withdrawn it from the others");
        }
        call.join(TimeUnit.SECONDS.toMillis(15));
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "unasked").isEmpty());
    }

    // Catches: an interface that is free although the pass that was to withdraw its routes has failed.
    @Test
    void anInterfaceWhoseWithdrawalFailedWaitsForItsPass() throws Exception {
        frontend("zone-a", 2);
        frontend("peer", 9);
        RuntimeException failure = new IllegalStateException("route tables unavailable");
        doThrow(failure).when(ec2).describeRouteTables(any(), any(), any());
        assertThrows(IllegalStateException.class, () -> manager.prepareNamespaceRemoval("zone-a"));
        missing("zone-a");

        assertThrows(IllegalStateException.class, () -> manager.unregisterForGood(List.of("zone-a"), eni -> true));
    }

    // Catches: a withdrawal that a reset or a shutdown left out and that passes for written.
    @ParameterizedTest
    @ValueSource(strings = {"reset", "shutdown"})
    void anInterfaceWhoseWithdrawalWasLeftOutWaitsForItsPass(String end) throws Exception {
        frontend("zone-a", 2);
        frontend("peer", 9);
        if (end.equals("reset")) {
            manager.beforeReset();
            manager.prepareNamespaceRemoval("zone-a");
            manager.afterReset();
        } else {
            manager.beginShutdown();
            manager.prepareNamespaceRemoval("zone-a");
        }
        assertFalse(latest("peer").contains("egress ip daddr 198.51.100.1 counter drop"), latest("peer"));
        missing("zone-a");

        Thread call;
        synchronized (manager) {
            call = Thread.ofPlatform().start(() -> manager.unregisterForGood(List.of("zone-a"), eni -> true));
            awaitWaiting(call);
            assertTrue(call.isAlive(), "the peer still has its route");
        }
        call.join(TimeUnit.SECONDS.toMillis(15));
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isEmpty());
    }

    @Test
    void aResetFindsNothingOfAnInterfaceWhoseDeletionDidNotWait() throws Exception {
        frontend("zone-a", 2);
        manager.prepareNamespaceRemoval("zone-a");
        missing("zone-a");
        gateway.setAttachments(List.of());
        synchronized (manager) {
            Thread call = Thread.ofPlatform().start(() -> manager.unregisterForGood(List.of("zone-a"), eni -> true));
            call.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(call.isAlive());
            manager.beforeReset();
            manager.stopManagedContainers();
            assertDoesNotThrow(manager::clear);
        }
    }

    // Catches: a late pass that takes the routes of a deleted node from the new one that has its private address, its
    // IPv6 address and its transport by then.
    @Test
    void aNodeAtTheAddressesOfADeletedOneKeepsItsRoutes() throws Exception {
        ipv6Namespace("old", 2, true);
        publishOverIpv6("old", 2);
        ipv6Namespace("guest", 9, false);
        manager.reconcile();
        assertTrue(latest("guest").contains("fd00::2"), latest("guest"));
        manager.prepareNamespaceRemoval("old");
        missing("old");
        assertFalse(latest("guest").contains("fd00::2"), latest("guest"));
        synchronized (manager) {
            Thread call = Thread.ofPlatform().start(() -> {
                manager.unregisterForGood(List.of("old"), eni -> true);
                manager.unregisterRestForGood(ACCOUNT, REGION, List.of("old"));
            });
            call.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(call.isAlive());
            ipv6Namespace("new", 2, true);
            assertTrue(manager.publicAddress(ACCOUNT, REGION, "old").isPresent(), "the new node was routed first");
        }
        publishOverIpv6("new", 2);
        awaitForgotten("old");
        routeOthers();

        assertTrue(latest("guest").contains("fd00::2"), latest("guest"));
        assertTrue(latest("guest").contains("\n198.51.100.3 via 240.0.0.2 "), latest("guest"));
        assertFalse(latest("guest").contains("198.51.100.1 "), latest("guest"));
        assertEquals(Optional.of("198.51.100.3"), manager.publicAddress(ACCOUNT, REGION, "new"));
        assertEquals(Optional.of("172.18.0.2"), manager.publicFrontendTransport(ACCOUNT, REGION, "new"));
        assertEquals(Optional.of("fd00::2"), manager.publicFrontendIpv6Transport(ACCOUNT, REGION, "new", "new"));
        assertTrue(latest("new").contains("ip saddr 0.0.0.0/0 counter accept"), latest("new"));
        assertFalse(latest("new").contains("198.51.100.1 "), latest("new"));
        gateway.setAttachments(List.of());
        manager.reconcile();
        assertFalse(latest("new").contains("ip saddr 0.0.0.0/0 counter accept"), "later changes reach it");
    }

    // Catches: a late pass that takes the routes of an interface that could not be deleted and serves its load balancer
    // again, which withdraws it once more before that.
    @Test
    void anInterfaceThatIsUsedAgainWaitsForItsQueuedDeparture() throws Exception {
        prepareNamespace("eni", 2, true);
        manager.register(identity("eni", 2), "eni", List.of());
        manager.prepareNamespaceRemoval("eni");
        missing("eni");
        prepareNamespace("second", 2, true);
        Thread again;
        synchronized (manager) {
            Thread call = Thread.ofPlatform().start(() ->
                    manager.unregisterRestForGood(ACCOUNT, REGION, List.of("eni")));
            call.join(TimeUnit.SECONDS.toMillis(15));
            assertFalse(call.isAlive());
            again = Thread.ofPlatform().start(() -> {
                manager.unregisterRest(ACCOUNT, REGION, List.of("eni"));
                manager.register(identity("eni", 2), "second", List.of());
            });
            awaitHeldUp(again);
            assertTrue(scripts.get("second").isEmpty(), "it is not routed before the departure is made");
        }
        again.join(TimeUnit.SECONDS.toMillis(15));
        assertFalse(again.isAlive());
        int written = scripts.get("second").size();
        routes.add(route("192.0.2.0/24", "missing-gateway", "blackhole"));
        manager.reconcile();
        assertTrue(scripts.get("second").size() > written, "later changes reach it");
    }

    // Catches: a reset that finds the queue empty and goes on while another thread still writes what it took from it.
    @Test
    void aResetWaitsForTheDepartureThatIsBeingWritten() throws Exception {
        frontend("zone-a", 2);
        frontend("peer", 9);
        manager.prepareNamespaceRemoval("zone-a");
        missing("zone-a");
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecCreateCmd exec = docker.execCreateCmd("peer");
        when(docker.execCreateCmd("peer")).thenAnswer(invocation -> {
            writing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return exec;
        });
        manager.unregisterForGood(List.of("zone-a"), eni -> true);
        assertTrue(writing.await(5, TimeUnit.SECONDS));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread reset = Thread.ofPlatform().start(() -> {
            try {
                manager.beforeReset();
                manager.stopManagedContainers();
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        awaitHeldUp(reset);
        assertTrue(reset.isAlive(), "the reset waits for the pass");
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isEmpty());
        release.countDown();
        reset.join(TimeUnit.SECONDS.toMillis(15));
        assertFalse(reset.isAlive());
        assertNull(failure.get());
        missing("peer");
        manager.unregister(ACCOUNT, REGION, "peer");
        assertDoesNotThrow(manager::clear);
    }

    /** A namespace with IPv6 and a public address: a dual-stack load balancer's {@code node}, or a guest. */
    private void ipv6Namespace(String helper, int host, boolean node) {
        prepareNamespace(helper, host, true);
        attachIpv6(helper, host);
        manager.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc", helper, "10.0." + host + ".10",
                List.of("2001:db8::" + host), "172.18.0." + host, "fd00::" + host, Set.of("sg"), List.of(), List.of(),
                true, Set.of("10.0." + host + ".10"), List.of(), Map.of(), node, true), helper, List.of());
        manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor(helper, host), helper);
    }

    private void publishOverIpv6(String helper, int host) {
        manager.publishFrontendListeners(ACCOUNT, REGION, helper, helper, Set.of(443), "172.18.0." + host,
                "fd00::" + host);
    }

    /** Gives the helper an IPv6 address on the control network; its attachments, which a test may change. */
    private Map<String, ContainerNetwork> attachIpv6(String helper, int host) {
        NetworkSettings settings = docker.inspectContainerCmd(helper).exec().getNetworkSettings();
        Map<String, ContainerNetwork> attachments = new LinkedHashMap<>(settings.getNetworks());
        attachments.put("control", JSON.convertValue(Map.of("NetworkID", "control-network", "IPAddress",
                "172.18.0." + host, "GlobalIPv6Address", "fd00::" + host), ContainerNetwork.class));
        when(settings.getNetworks()).thenReturn(attachments);
        return attachments;
    }

    /** Until the call waits for a change to be written, or for the monitor. */
    private static void awaitHeldUp(Thread call) throws InterruptedException {
        while (call.isAlive() && call.getState() != Thread.State.WAITING && call.getState() != Thread.State.BLOCKED) {
            Thread.sleep(5);
        }
    }

    private void awaitForgotten(String eni) throws InterruptedException {
        for (int attempt = 0; attempt < 3000 && manager.publicAddress(ACCOUNT, REGION, eni).isPresent(); attempt++) {
            Thread.sleep(5);
        }
        synchronized (manager) {
            // The pass that forgot it has ended.
            assertTrue(manager.publicAddress(ACCOUNT, REGION, eni).isEmpty());
        }
    }

    @Test
    void theRestOfInterfacesThatHaveLeftIsGivenUpInOnePassOrInNone() {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        frontend("peer", 9);
        manager.prepareNamespaceRemovals(Set.of("zone-a", "zone-b"));
        missing("zone-a");
        missing("zone-b");
        clearInvocations(ec2);

        manager.unregisterRest(ACCOUNT, REGION, List.of("zone-a", "zone-b"));

        assertEquals(1, passes());
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isEmpty());
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-b").isEmpty());
        manager.unregisterRest(ACCOUNT, REGION, List.of("zone-a", "zone-b"));
        assertEquals(1, passes(), "nothing is left to give up");
    }

    @Test
    void anInterfaceWithNothingLeftDoesNotWaitForThePassInProgress() throws Exception {
        frontend("zone-a", 2);
        admit("peer", 9, true);
        manager.prepareNamespaceRemovals(Set.of("zone-a"));
        missing("zone-a");
        manager.unregisterAll(List.of("zone-a"));
        gateway.setAttachments(List.of());
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecCreateCmd exec = docker.execCreateCmd("peer");
        when(docker.execCreateCmd("peer")).thenAnswer(invocation -> {
            writing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return exec;
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = reconcileInBackground(failure);
        try {
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            CompletableFuture.runAsync(() -> manager.unregisterRest(ACCOUNT, REGION, List.of("zone-a")),
                    Thread::startVirtualThread).get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            writer.join(5000);
        }
        assertFalse(writer.isAlive());
        assertNull(failure.get());
    }

    @Test
    void theRestOfAnInterfaceWaitsForAPassAfterTheOneThatWasToTakeItsRoutesAwayFailed() {
        frontend("zone-a", 2);
        frontend("peer", 9);
        manager.prepareNamespaceRemovals(Set.of("zone-a"));
        missing("zone-a");
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of()))
                .thenThrow(new IllegalStateException("topology unavailable")).thenReturn(List.of(gateway));
        assertThrows(IllegalStateException.class, () -> manager.unregisterAll(List.of("zone-a")));
        assertFalse(latest("peer").contains("accept"));

        manager.unregisterRest(ACCOUNT, REGION, List.of("zone-a"));

        assertTrue(latest("peer").contains("accept"), "the next pass is written before the interface is free");
        assertFalse(latest("peer").contains("198.51.100.1 "));
    }

    @Test
    void oneFrontendThatIsStillThereKeepsItsAddressWhileTheOthersLeave() {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        admit("peer", 9, true);
        manager.prepareNamespaceRemovals(Set.of("zone-a", "zone-b"));
        missing("zone-a");

        assertThrows(IllegalStateException.class, () -> manager.unregisterAll(List.of("zone-b", "zone-a")));

        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isEmpty());
        assertEquals(Optional.of("198.51.100.2"), manager.publicAddress(ACCOUNT, REGION, "zone-b"));
        assertTrue(latest("peer").contains("egress ip daddr 198.51.100.2 counter drop"));
        missing("zone-b");
        manager.unregisterAll(List.of("zone-b", "zone-a"));
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-b").isEmpty());
    }

    @Test
    void anInterfaceThatWasNeverRoutedCostsAPassOnlyAfterOneFailed() {
        admit("peer", 9, true);
        clearInvocations(ec2);

        manager.unregister(ACCOUNT, REGION, "eni-unknown");

        assertEquals(0, passes());
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of()))
                .thenThrow(new IllegalStateException("topology unavailable")).thenReturn(List.of(gateway));
        assertThrows(IllegalStateException.class, manager::reconcile);
        assertFalse(latest("peer").contains("accept"));

        manager.unregister(ACCOUNT, REGION, "eni-unknown");

        assertTrue(latest("peer").contains("accept"), "what the failed pass closed is routed again");
    }

    @Test
    void frontendsPublishTogetherInOnePassAndNothingTwice() {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        clearInvocations(ec2);
        List<VpcRoutingManager.FrontendListeners> open = List.of(listeners("zone-a", 2, Set.of(443)),
                listeners("zone-b", 3, Set.of(443)));

        manager.publishFrontendListeners(open);

        assertEquals(1, passes());
        for (int host : List.of(2, 3)) {
            String helper = host == 2 ? "zone-a" : "zone-b";
            assertTrue(latest(helper).contains("ip daddr 172.18.0." + host + " tcp dport { 443 }"));
            assertEquals(Optional.of("172.18.0." + host), manager.publicFrontendTransport(ACCOUNT, REGION, helper));
        }
        manager.publishFrontendListeners(open);
        assertEquals(1, passes(), "what is published already needs no pass");
        manager.publishFrontendListeners(List.of(listeners("zone-a", 2, Set.of(443)), listeners("zone-b", 3, Set.of())));
        assertEquals(2, passes());
        assertFalse(latest("zone-b").contains("tcp dport { 443 }"));
    }

    /** A pass writes to every namespace: with one for each of them, the last of many load balancers waits for all. */
    @Test
    void callsThatWaitForAPassShareTheNextOne() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        frontend("zone-c", 4);
        clearInvocations(ec2);

        assertEquals(Map.of(), publishAtOnce(listeners("zone-a", 2, Set.of(443)), listeners("zone-b", 3, Set.of(443)),
                listeners("zone-c", 4, Set.of(443))));

        assertEquals(1, passes());
        for (String helper : List.of("zone-a", "zone-b", "zone-c")) {
            assertTrue(latest(helper).contains(" tcp dport { 443 }"), helper);
            assertTrue(manager.publicFrontendTransport(ACCOUNT, REGION, helper).isPresent(), helper);
        }
    }

    @Test
    void aCallThatIsRefusedLeavesTheOthersOfItsPassPublished() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);

        Map<String, RuntimeException> failures = publishAtOnce(listeners("zone-a", 9, Set.of(443)),
                listeners("zone-b", 3, Set.of(443)));

        assertEquals(Set.of("zone-a"), failures.keySet());
        assertInstanceOf(IllegalArgumentException.class, failures.get("zone-a"));
        assertFalse(latest("zone-a").contains(" tcp dport { 443 }"));
        assertTrue(latest("zone-b").contains(" tcp dport { 443 }"));
    }

    @Test
    void aPassThatFailsIsTriedAgainForTheNextCall() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        AtomicBoolean failed = new AtomicBoolean();
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(invocation -> {
            if (failed.compareAndSet(false, true)) {
                throw new IllegalStateException("the topology could not be read");
            }
            return List.of(gateway);
        });

        Map<String, RuntimeException> failures = publishAtOnce(listeners("zone-a", 2, Set.of(443)),
                listeners("zone-b", 3, Set.of(443)));

        assertEquals(Set.of("zone-a"), failures.keySet());
        assertTrue(latest("zone-b").contains(" tcp dport { 443 }"));
        assertTrue(manager.publicFrontendTransport(ACCOUNT, REGION, "zone-b").isPresent());
    }

    private Map<String, RuntimeException> publishAtOnce(VpcRoutingManager.FrontendListeners... each) throws Exception {
        Map<String, Runnable> publications = new LinkedHashMap<>();
        for (VpcRoutingManager.FrontendListeners listeners : each) {
            publications.put(listeners.eni(), () -> manager.publishFrontendListeners(List.of(listeners)));
        }
        return sideBySide(publications);
    }

    @Test
    void anErrorInAPassIsNoSuccessForTheCallsThatShareIt() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        frontend("zone-c", 4);
        AtomicBoolean failed = new AtomicBoolean();
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(invocation -> {
            if (failed.compareAndSet(false, true)) {
                throw new NoClassDefFoundError("a class of the topology");
            }
            return List.of(gateway);
        });
        List<String> done = new CopyOnWriteArrayList<>();
        Map<String, Runnable> calls = new LinkedHashMap<>();
        for (int host = 2; host <= 4; host++) {
            VpcRoutingManager.FrontendListeners listeners =
                    listeners("zone-" + (char) ('a' + host - 2), host, Set.of(443));
            calls.put(listeners.eni(), () -> {
                try {
                    manager.publishFrontendListeners(List.of(listeners));
                    done.add(listeners.eni());
                } catch (NoClassDefFoundError own) {
                    throw new IllegalStateException(own);
                }
            });
        }

        assertEquals(Set.of("zone-a", "zone-b", "zone-c"), sideBySide(calls).keySet());

        assertEquals(List.of(), done);
        manager.publishFrontendListeners(List.of(listeners("zone-c", 4, Set.of(443))));
        assertTrue(latest("zone-c").contains(" tcp dport { 443 }"));
    }

    @Test
    void aFrontendThatPublishesAllOfItAlreadyKeepsServingWhileAnotherChanges() {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        manager.publishFrontendListeners(List.of(listeners("zone-a", 2, Set.of(443))));
        List<Boolean> served = new ArrayList<>();
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(invocation -> {
            served.add(manager.publicFrontendTransport(ACCOUNT, REGION, "zone-a").isPresent());
            served.add(manager.publicFrontendTransport(ACCOUNT, REGION, "zone-b").isPresent());
            return List.of(gateway);
        });

        manager.publishFrontendListeners(
                List.of(listeners("zone-a", 2, Set.of(443)), listeners("zone-b", 3, Set.of(443))));

        assertEquals(List.of(true, false), served.subList(0, 2));
        assertTrue(manager.publicFrontendTransport(ACCOUNT, REGION, "zone-b").isPresent());
    }

    /** Such as the nodes of a cluster: with passes for each of them, what starts meanwhile waits for all. */
    @Test
    void namespacesThatLeaveSideBySideShareThePasses() throws Exception {
        List<String> leaving = List.of("zone-a", "zone-b", "zone-c");
        leaving.forEach(helper -> frontend(helper, 2 + leaving.indexOf(helper)));
        admit("peer", 9, true);
        clearInvocations(ec2);

        assertEquals(Map.of(), sideBySide(leaving.stream().collect(Collectors.toMap(helper -> helper,
                helper -> () -> manager.prepareNamespaceRemoval(helper)))));

        assertEquals(1, passes());
        leaving.forEach(this::missing);
        assertEquals(Map.of(), sideBySide(Map.of(
                "zone-a", () -> manager.unregister(ACCOUNT, REGION, "zone-a"),
                "zone-b", () -> manager.unregister(ACCOUNT, REGION, "zone-b"),
                "zone-c", () -> manager.unregisterAll(List.of("zone-c")))));

        assertEquals(2, passes());
        for (String helper : leaving) {
            assertTrue(manager.publicAddress(ACCOUNT, REGION, helper).isEmpty(), helper);
            assertFalse(latest("peer").contains("198.51.100." + (1 + leaving.indexOf(helper))), latest("peer"));
        }
    }

    @Test
    void oneThatStaysAmongThoseThatLeaveSideBySideFailsAlone() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        manager.prepareNamespaceRemovals(Set.of("zone-a", "zone-b"));
        missing("zone-a");

        Map<String, RuntimeException> failures = sideBySide(Map.of(
                "zone-a", () -> manager.unregister(ACCOUNT, REGION, "zone-a"),
                "zone-b", () -> manager.unregister(ACCOUNT, REGION, "zone-b")));

        assertEquals(Set.of("zone-b"), failures.keySet());
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isEmpty());
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-b").isPresent());
    }

    /** Docker lists every container for the answer, and nothing starts meanwhile if the monitor is held. */
    @Test
    void whoStillUsesANamespaceThatLeftIsAskedWithoutTheMonitor() {
        frontend("zone-a", 2);
        manager.prepareNamespaceRemoval("zone-a");
        missing("zone-a");
        List<Boolean> held = new ArrayList<>();
        when(docker.listContainersCmd().withShowAll(true).exec()).thenAnswer(invocation -> {
            held.add(Thread.holdsLock(manager));
            return List.of();
        });

        manager.unregister(ACCOUNT, REGION, "zone-a");

        assertEquals(List.of(false), held);
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isEmpty());
    }

    @Test
    void anInterfaceWithANewNamespaceKeepsItsRoutesWhenTheOldOneHasLeft() throws Exception {
        frontend("zone-a", 2);
        AtomicBoolean left = new AtomicBoolean(true);
        clearInvocations(ec2);
        Thread call;
        synchronized (manager) {
            call = Thread.ofPlatform().start(() -> manager.unregisterAll(List.of("zone-a"), eni -> left.get()));
            awaitWaiting(call);
            left.set(false);
        }
        call.join(TimeUnit.SECONDS.toMillis(15));

        assertEquals(0, passes());
        assertTrue(manager.publicAddress(ACCOUNT, REGION, "zone-a").isPresent());
    }

    /** Until the call waits for its change, which nobody can make while the test holds the monitor, or was refused. */
    private static void awaitWaiting(Thread call) throws InterruptedException {
        while (call.isAlive() && call.getState() != Thread.State.WAITING) {
            Thread.sleep(5);
        }
    }

    /** Java gives a monitor to whichever thread it likes: one that is passed over waits behind all that come later. */
    @Test
    void aCallReturnsOnceItsChangeIsWrittenWhoeverHoldsTheMonitor() throws Exception {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        synchronized (manager) {
            Thread call = Thread.ofPlatform().start(() ->
                    manager.publishFrontendListeners(List.of(listeners("zone-a", 2, Set.of(443)))));
            awaitWaiting(call);
            manager.publishFrontendListeners(List.of(listeners("zone-b", 3, Set.of(443))));
            call.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(call.isAlive(), "the pass of the other call has published its listeners, too");
        }
        assertTrue(latest("zone-a").contains(" tcp dport { 443 }"));
        assertTrue(manager.publicFrontendTransport(ACCOUNT, REGION, "zone-a").isPresent());
    }

    /** Docker answers for one namespace after another, and every pass waits for whoever asks with the monitor held. */
    @Test
    void whatAFrontendPublishesIsLookedUpWithoutTheMonitor() {
        frontend("zone-a", 2);
        InspectContainerCmd inspect = docker.inspectContainerCmd("zone-a");
        List<Boolean> held = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            held.add(Thread.holdsLock(manager));
            return inspect;
        }).when(docker).inspectContainerCmd("zone-a");

        manager.publishFrontendListeners(List.of(listeners("zone-a", 2, Set.of(443))));

        assertFalse(held.isEmpty());
        assertFalse(held.contains(true), held.toString());
        assertTrue(latest("zone-a").contains(" tcp dport { 443 }"));
    }

    /** Makes each call in a thread of its own while all wait for a pass in this order; the failures by name. */
    private Map<String, RuntimeException> sideBySide(Map<String, Runnable> each) throws Exception {
        Map<String, RuntimeException> failures = new ConcurrentHashMap<>();
        List<Thread> calls = new ArrayList<>();
        synchronized (manager) {
            for (Map.Entry<String, Runnable> one : each.entrySet()) {
                Thread call = Thread.ofPlatform().start(() -> {
                    try {
                        one.getValue().run();
                    } catch (RuntimeException failure) {
                        failures.put(one.getKey(), failure);
                    }
                });
                calls.add(call);
                awaitWaiting(call);
            }
        }
        for (Thread call : calls) {
            call.join(TimeUnit.SECONDS.toMillis(15));
        }
        return failures;
    }

    // Catches: a pass the shutdown ended or left out counted as finished, so that this one is left out too.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void publishingTheSamePortsWritesWhatTheShutdownLeftOut(boolean duringThePass) {
        frontend("zone-a", 2);
        String route = "\n" + frontend("leaving", 3) + " via ";
        List<VpcRoutingManager.FrontendListeners> open = List.of(listeners("zone-a", 2, Set.of(443)));
        manager.publishFrontendListeners(open);
        if (duringThePass) {
            when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(invocation -> {
                manager.beginShutdown();
                return List.of(gateway);
            });
        } else {
            manager.beginShutdown();
        }
        manager.prepareNamespaceRemoval("leaving");
        assertTrue(latest("zone-a").contains(route), "the shutdown left its routes alone");

        manager.publishFrontendListeners(open);

        assertFalse(latest("zone-a").contains(route));
        assertTrue(latest("zone-a").contains("tcp dport { 443 }"));
    }

    @Test
    void aFrontendThatMayNotPublishLeavesTheOthersOfItsBatchClosed() {
        frontend("zone-a", 2);
        frontend("zone-b", 3);

        assertThrows(IllegalArgumentException.class, () -> manager.publishFrontendListeners(
                List.of(listeners("zone-a", 2, Set.of(443)), listeners("zone-b", 4, Set.of(443)))));

        assertFalse(latest("zone-a").contains("tcp dport { 443 }"));
        manager.reconcile();
        assertFalse(latest("zone-a").contains("tcp dport { 443 }"));
    }

    @Test
    void aFrontendsInterfaceIsMadeWithoutHoldingUpOtherRoutesAndIsRoutedOnlyOnceComplete() throws Exception {
        frontend("peer", 9);
        prepareNamespace("frontend", 2, true);
        CountDownLatch connecting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.connectToNetworkCmd().withNetworkId(anyString()).withContainerId("frontend").exec())
                .thenAnswer(invocation -> {
                    connecting.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                    return null;
                });
        CompletableFuture<String> attached = CompletableFuture.supplyAsync(() -> manager.attachPublicFrontend(
                ACCOUNT, REGION, interfaceFor("frontend", 2), "frontend"), Thread::startVirtualThread);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            assertTrue(connecting.await(5, TimeUnit.SECONDS));
            routes.add(route("192.0.2.0/24", "missing-gateway", "blackhole"));
            Thread pass = reconcileInBackground(failure);
            pass.join(5000);
            assertFalse(pass.isAlive(), "a pass waited for another frontend's interface");
            assertFalse(latest("peer").contains("198.51.100.2"));
            assertTrue(manager.publicFrontendTransport(ACCOUNT, REGION, "frontend").isEmpty());
        } finally {
            release.countDown();
        }
        assertNull(failure.get());
        assertEquals("198.51.100.2", attached.get(5, TimeUnit.SECONDS));
        manager.register(identity("frontend", 2), "frontend", List.of());
        assertTrue(latest("frontend").contains("accept"));
        assertFalse(latest("peer").contains("198.51.100.2 via"), "the frontend does not wait for the others");
        routeOthers();
        assertTrue(latest("peer").contains("\n198.51.100.2 via 240.0.0.2 "));
    }

    private static VpcRoutingManager.FrontendListeners listeners(String helper, int host, Set<Integer> ports) {
        return new VpcRoutingManager.FrontendListeners(ACCOUNT, REGION, helper, helper, ports, "172.18.0." + host, null);
    }

    private String frontend(String helper, int host) {
        prepareNamespace(helper, host, true);
        String address = manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor(helper, host), helper);
        manager.register(identity(helper, host), helper, List.of());
        routeOthers();
        return address;
    }

    /** Route passes since the invocations of {@code ec2} were cleared: each reads the route tables once. */
    private long passes() {
        return mockingDetails(ec2).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("describeRouteTables")).count();
    }

    @Test
    void frontendPortsRequireExactOwnershipAndFollowRouteWithdrawal() {
        prepareNamespace("frontend", 2, true);
        manager.register(identity("frontend", 2), "frontend", List.of());
        manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor("frontend", 2), "frontend");
        assertEquals(Optional.of("240.0.0.2"), manager.publicFrontendTransport(ACCOUNT, REGION, "frontend"));
        assertThrows(IllegalStateException.class,
                () -> manager.publishFrontendListeners(ACCOUNT, REGION, "frontend", "foreign", Set.of(443)));
        assertThrows(IllegalStateException.class,
                () -> manager.publishFrontendListeners("222222222222", REGION, "frontend", "frontend", Set.of(443)));
        manager.publishFrontendListeners(ACCOUNT, REGION, "frontend", "frontend", Set.of(443));
        assertTrue(latest("frontend").contains("ip daddr 240.0.0.2 tcp dport { 443 }"
                + " ip saddr 0.0.0.0/0 counter accept"));
        routes.add(route("192.0.2.0/24", "missing-gateway", "blackhole"));
        manager.reconcile();
        String applied = latest("frontend");
        assertTrue(applied.indexOf("ip saddr 192.0.2.0/24 counter drop")
                < applied.indexOf("ip saddr 0.0.0.0/0 counter accept"));
        gateway.setAttachments(List.of());
        manager.reconcile();
        assertFalse(latest("frontend").contains("ip saddr 0.0.0.0/0 counter accept"));
        manager.publishFrontendListeners(ACCOUNT, REGION, "frontend", "frontend", Set.of());
        assertFalse(latest("frontend").contains("tcp dport { 443 }"));
        assertTrue(latest("frontend").contains("ip daddr 240.0.0.2 counter drop"));
        missing("frontend");
        manager.reconcile();
        assertTrue(manager.publicFrontendTransport(ACCOUNT, REGION, "frontend").isEmpty());
        assertThrows(IllegalStateException.class,
                () -> manager.publishFrontendListeners(ACCOUNT, REGION, "frontend", "frontend", Set.of(443)));
    }

    @Test
    void frontendDnsAnswersWhileAnotherHelperAppliesPolicy() throws Exception {
        prepareNamespace("frontend", 2, true);
        manager.register(identity("frontend", 2), "frontend", List.of());
        String address = manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor("frontend", 2), "frontend");
        admit("peer", 3, true);
        gateway.setAttachments(List.of());
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecCreateCmd exec = docker.execCreateCmd("peer");
        when(docker.execCreateCmd("peer")).thenAnswer(invocation -> {
            writing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return exec;
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = reconcileInBackground(failure);
        try {
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            CompletableFuture<Optional<String>> transport = CompletableFuture.supplyAsync(
                    () -> manager.publicFrontendTransport(ACCOUNT, REGION, "frontend"), Thread::startVirtualThread);
            assertEquals(Optional.of("240.0.0.2"), transport.get(2, TimeUnit.SECONDS));
            CompletableFuture<Optional<String>> answer = CompletableFuture.supplyAsync(
                    () -> manager.publicAddress(ACCOUNT, REGION, "frontend"), Thread::startVirtualThread);
            assertEquals(Optional.of(address), answer.get(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            writer.join(5000);
        }
        assertFalse(writer.isAlive());
        assertNull(failure.get());
    }

    @Test
    void existingControlBridgeFrontendRequiresItsOwnInterfaceAndTheSameNativeRoutes() {
        prepareNamespace("frontend", 2, true);
        manager.register(identity("frontend", 2), "frontend", List.of());
        manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor("frontend", 2), "frontend");
        assertThrows(IllegalArgumentException.class, () -> manager.publishFrontendListeners(
                ACCOUNT, REGION, "frontend", "frontend", Set.of(443), "172.18.0.3"));
        manager.publishFrontendListeners(ACCOUNT, REGION, "frontend", "frontend", Set.of(443), "172.18.0.2");
        assertEquals(Optional.of("172.18.0.2"), manager.publicFrontendTransport(ACCOUNT, REGION, "frontend"));
        String applied = latest("frontend");
        assertTrue(applied.contains("ip daddr 172.18.0.2 tcp dport { 443 } ip saddr 0.0.0.0/0 counter accept"));
        assertTrue(applied.contains("ip daddr 240.0.0.2 tcp dport { 443 } ip saddr 0.0.0.0/0 counter accept"));
        gateway.setAttachments(List.of());
        manager.reconcile();
        assertFalse(latest("frontend").contains("ip saddr 0.0.0.0/0 counter accept"));
        manager.publishFrontendListeners(ACCOUNT, REGION, "frontend", "frontend", Set.of(), "172.18.0.2");
        assertFalse(latest("frontend").contains("tcp dport { 443 }"));
        assertTrue(latest("frontend").contains("ip daddr 172.18.0.2 counter drop"));
    }

    @Test
    void dualstackDnsChecksTheOwnedInterfaceIndependentlyOfPolicyWrites() throws Exception {
        String helper = "frontend";
        String ipv4 = "172.18.0.2";
        String ipv6 = "fd00::2";
        prepareNamespace(helper, 2, true);
        Map<String, ContainerNetwork> attachments = attachIpv6(helper, 2);
        manager.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc", helper, "10.0.2.10",
                List.of(), ipv4, ipv6, Set.of("sg"), List.of()), helper, List.of());
        manager.attachPublicFrontend(ACCOUNT, REGION, interfaceFor(helper, 2), helper);
        publishOverIpv6(helper, 2);
        synchronized (manager) {
            CompletableFuture<Optional<String>> answer = CompletableFuture.supplyAsync(
                    () -> manager.publicFrontendIpv6Transport(ACCOUNT, REGION, helper, helper), Thread::startVirtualThread);
            assertEquals(Optional.of(ipv6), answer.get(5, TimeUnit.SECONDS));
        }
        assertTrue(manager.publicFrontendIpv6Transport(ACCOUNT, REGION, helper, "foreign").isEmpty());
        attachments.put("control", attachment("control-network", ipv4));
        assertTrue(manager.publicFrontendIpv6Transport(ACCOUNT, REGION, helper, helper).isEmpty());
        missing(helper);
        assertTrue(manager.publicFrontendIpv6Transport(ACCOUNT, REGION, helper, helper).isEmpty());
    }

    private void missing(String helper) {
        InspectContainerCmd inspect = docker.inspectContainerCmd(helper);
        when(inspect.exec()).thenThrow(new NotFoundException("namespace absent"));
        when(docker.execCreateCmd(helper)).thenThrow(new NotFoundException("namespace absent"));
    }

    private void enablePublicApi() {
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("helper-image");
        when(endpoint.baseUrl(false)).thenReturn("http://172.18.0.1:4566");
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containers.newContainer("helper-image")).thenReturn(builder);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("aws-api", Map.of()));
        when(docker.listContainersCmd().withShowAll(true).exec()).thenReturn(List.of());
        when(docker.inspectContainerCmd("aws-api").exec().getState().getRunning()).thenReturn(true);
        when(docker.inspectContainerCmd("aws-api").exec().getName()).thenReturn("/aws-api");
        when(docker.inspectContainerCmd("aws-api").exec().getNetworkSettings().getNetworks()).thenReturn(Map.of(
                "control", attachment("control-network", "172.18.0.254"),
                "public", attachment("public-network", "240.0.0.1")));
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("api-exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd("aws-api")).thenReturn(create);
        AtomicReference<String[]> command = new AtomicReference<>();
        scripts.put("aws-api", new ArrayList<>());
        doAnswer(invocation -> {
            String[] argv = (String[]) invocation.getRawArguments()[0];
            command.set(argv);
            if ("sh".equals(argv[0])) {
                scripts.get("aws-api").add(argv[argv.length - 1]);
                beginnings.putIfAbsent("aws-api", argv[2]);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd("api-exec").exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execStartCmd("api-exec").exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            String[] argv = command.get();
            String output = switch (argv[0]) {
                case "getent" -> argv[2] + " STREAM backend";
                case "ip" -> List.of(argv).contains("route")
                        ? JSON.writeValueAsString(List.of(Map.of("prefsrc", "172.18.0.254")))
                        : JSON.writeValueAsString(List.of(
                        Map.of("ifname", "eth0", "addr_info", List.of(Map.of("local", "172.18.0.254"))),
                        Map.of("ifname", "eth1", "addr_info", List.of(Map.of("local", "240.0.0.1")))));
                case "ss" -> "LISTEN 0 128 192.0.2.1:80 *:*\nLISTEN 0 128 192.0.2.1:443 *:*"
                        + "\nLISTEN 0 128 192.0.2.2:443 *:*"
                        + "\nLISTEN 0 128 192.0.2.2:80 *:*";
                default -> "";
            };
            callback.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
    }

    private void stopped(String helper) {
        when(docker.inspectContainerCmd(helper).exec().getState().getRunning()).thenReturn(false);
        when(docker.execCreateCmd(helper)).thenThrow(new ConflictException("container is not running"));
    }

    private NatGateway installUnrelatedNat() throws Exception {
        prepareNamespace("nat-helper", 9, true);
        when(vpcs.effectiveVpcCidr("222222222222", REGION, "nat-vpc")).thenReturn(Optional.of("10.1.0.0/16"));
        RouteTable table = new RouteTable();
        table.setVpcId("nat-vpc");
        table.setRoutes(List.of(route("10.1.0.0/16", "local", "active"),
                route("0.0.0.0/0", "nat-igw", "active")));
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        main.setAssociationState("associated");
        table.setAssociations(List.of(main));
        List<RouteTable> tables = new ArrayList<>(ec2.describeRouteTables(REGION, List.of(), Map.of()));
        tables.add(table);
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(tables);
        InternetGateway natGateway = new InternetGateway();
        natGateway.setInternetGatewayId("nat-igw");
        InternetGatewayAttachment attached = new InternetGatewayAttachment();
        attached.setVpcId("nat-vpc");
        attached.setState("available");
        natGateway.setAttachments(List.of(attached));
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of(gateway, natGateway));
        NatGateway nat = new NatGateway();
        nat.setNatGatewayId("nat");
        nat.setVpcId("nat-vpc");
        nat.setSubnetId("nat-subnet");
        nat.setState("available");
        nat.setConnectivityType("public");
        when(ec2.natGatewaysAsStored(REGION)).thenReturn(List.of(nat));

        installRuntime("222222222222", "nat-vpc", "nat-subnet", "10.1.1.20", "198.51.100.20");
        return nat;
    }

    private void installRuntime(String account, String vpc, String subnet, String privateIp, String publicIp)
            throws Exception {
        Class<?> runtimeType = Class.forName(VpcRoutingManager.class.getName() + "$NatRuntime");
        Constructor<?> constructor = runtimeType.getDeclaredConstructor(
                String.class, String.class, String.class, String.class, String.class, String.class);
        constructor.setAccessible(true);
        Object runtime = constructor.newInstance(account, REGION, vpc, subnet, privateIp, publicIp);
        for (Map.Entry<String, Object> entry : Map.<String, Object>of(
                "namespace", new NetworkNamespaceLease("nat-helper", "/nat-helper"),
                "transport", "240.0.0.9", "privateDevice", "eth1", "publicDevice", "eth2").entrySet()) {
            Field field = runtimeType.getDeclaredField(entry.getKey());
            field.setAccessible(true);
            field.set(runtime, entry.getValue());
        }
        installedNats().put(account + "/" + REGION + "/nat", runtime);
        beginnings.put("nat-helper", CLOSED_FIRST);
    }

    /** The routes of a private subnet whose way out is a NAT gateway in the public one. */
    private List<Route> installPrivateSubnet() throws Exception {
        prepareNamespace("nat-helper", 9, true);
        List<Route> own = new ArrayList<>(List.of(route("10.0.0.0/16", "local", "active"), toNat("0.0.0.0/0")));
        List<RouteTable> tables = new ArrayList<>(ec2.describeRouteTables(REGION, List.of(), Map.of()));
        tables.add(table("rtb-private", "vpc", "private-subnet", own));
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(tables);
        NatGateway nat = new NatGateway();
        nat.setNatGatewayId("nat");
        nat.setVpcId("vpc");
        nat.setSubnetId("subnet");
        nat.setState("available");
        nat.setConnectivityType("public");
        NatGatewayAddress address = new NatGatewayAddress();
        address.setPublicIp("203.0.113.20");
        nat.setNatGatewayAddresses(List.of(address));
        when(ec2.natGatewaysAsStored(REGION)).thenReturn(List.of(nat));
        installRuntime(ACCOUNT, "vpc", "subnet", "10.0.9.10", "203.0.113.20");
        return own;
    }

    private static RouteTable table(String id, String vpc, String subnet, List<Route> routes) {
        RouteTableAssociation explicit = new RouteTableAssociation();
        explicit.setSubnetId(subnet);
        explicit.setAssociationState("associated");
        RouteTable table = new RouteTable();
        table.setRouteTableId(id);
        table.setVpcId(vpc);
        table.setRoutes(routes);
        table.setAssociations(List.of(explicit));
        return table;
    }

    private static Route toNat(String destination) {
        Route route = route(destination, null, "active");
        route.setNatGatewayId("nat");
        return route;
    }

    private void registerPrivate(String helper, int host) {
        prepareNamespace(helper, host, true);
        ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of(helper), Map.of()).networkInterfaces().getFirst()
                .setSubnetId("private-subnet");
        manager.register(identity(helper, host), helper, List.of());
        routeOthers();
    }

    /** Catches: every load balancer that came or went changed the routes of every private namespace. */
    @Test
    void aFrontendThatComesOrGoesChangesTheGatewayAndNoNamespaceBehindIt() throws Exception {
        installPrivateSubnet();
        String first = frontend("first", 3);
        registerPrivate("private", 4);
        int written = scripts.get("private").size();

        assertTrue(latest("private").contains("\n198.51.100.0/24 via 10.0.9.10 dev eth1 src 10.0.4.10\n"), latest("private"));
        assertTrue(latest("private").contains("egress ip daddr 198.51.100.0/24 oifname \"eth1\" counter accept"));
        assertFalse(latest("private").contains(first));
        assertTrue(latest("nat-helper").contains("ip daddr " + first + " meta l4proto { tcp, udp, icmp } counter accept"));

        String second = frontend("second", 5);

        assertTrue(latest("nat-helper").contains("ip daddr " + second + " meta l4proto { tcp, udp, icmp } counter accept"));
        assertEquals(written, scripts.get("private").size(), "Nothing changes behind the gateway");

        manager.prepareNamespaceRemovals(Set.of("second"));

        assertFalse(latest("nat-helper").contains(second), "The gateway refuses the address of a namespace that leaves");
        assertEquals(written, scripts.get("private").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"blackhole", "prefix list", "transit gateway", "local overlap", "gateway without a way out",
            "gateway with a second route"})
    void eachFrontendHasItsOwnRouteWhereTheRangeMayLeadElsewhere(String reason) throws Exception {
        List<Route> own = installPrivateSubnet();
        String address = frontend("frontend", 3);
        registerPrivate("private", 4);
        assertTrue(latest("private").contains("198.51.100.0/24"));
        switch (reason) {
            case "blackhole" -> own.add(route("203.0.113.0/24", "igw", "blackhole"));
            case "prefix list" -> {
                Route route = toNat(null);
                route.setDestinationPrefixListId("pl-1");
                own.add(route);
                when(ec2.blocksOfRoutedPrefixList(REGION, "pl-1")).thenReturn(Optional.of(List.of()));
            }
            case "transit gateway" -> {
                Route route = route("172.31.0.0/16", null, "active");
                route.setTransitGatewayId("tgw");
                own.add(route);
            }
            case "local overlap" -> own.add(route("198.51.100.0/24", "local", "active"));
            case "gateway without a way out" -> gateway.setAttachments(List.of());
            default -> routes.add(route("203.0.113.0/24", "igw", "blackhole"));
        }

        manager.reconcile();

        assertFalse(latest("private").contains("198.51.100.0/24 via"), latest("private"));
        assertTrue(latest("private").contains("\n" + address + " "), latest("private"));
    }

    // Catches: a pass that fails for a block named twice, and so closes every account's namespaces until a route goes.
    @Test
    void aBlockThatARouteAndAPrefixListNameFollowsTheRoute() throws Exception {
        List<Route> own = installPrivateSubnet();
        String address = frontend("frontend", 3);
        registerPrivate("private", 4);
        stranger(false);
        int written = scripts.get("stranger").size();
        Route route = toNat("198.51.100.0/24");
        own.addAll(List.of(listed("pl-1", route("198.51.100.0/24", "igw", "active"), "198.51.100.0/24"), route));

        manager.reconcile();

        assertTrue(latest("private").contains("\n" + address + " via 10.0.9.10 "), latest("private"));

        route.setState("blackhole");
        manager.reconcile();

        assertFalse(latest("private").contains("\n" + address + " via "), latest("private"));
        assertEquals(written, scripts.get("stranger").size(), "nothing changes for another account");
    }

    // Catches: a pass that fails for such a block, a target taken by chance, and a warning in each pass or in none.
    @Test
    void aBlockThatTwoPrefixListsLeadElsewhereIsClosedAloneUntilOneIsGone() throws Exception {
        List<Route> own = installPrivateSubnet();
        String shut = frontend("frontend", 3);
        String open = frontend("other", 5);
        registerPrivate("private", 4);
        stranger(false);
        int written = scripts.get("stranger").size();
        Route second = listed("pl-2", route(null, "igw", "active"), shut + "/32");
        own.addAll(List.of(listed("pl-1", toNat(null), shut + "/32"), second));

        List<String> logged = LogCapture.formatted(VpcRoutingManager.class, () -> {
            manager.reconcile();
            manager.reconcile();
        });

        assertFalse(latest("private").contains("\n" + shut + " via "), latest("private"));
        assertTrue(latest("private").contains("\n" + open + " via 10.0.9.10 "), latest("private"));
        assertEquals(List.of("The route table of subnet private-subnet leads " + shut + "/32 to more than one target,"
                        + " of which AWS takes one at random. Floci follows none of them."),
                logged.stream().filter(line -> line.contains("private-subnet")).toList());

        own.remove(second);
        manager.reconcile();

        assertTrue(latest("private").contains("\n" + shut + " via 10.0.9.10 "), latest("private"));
        assertEquals(written, scripts.get("stranger").size(), "nothing changes for another account");
    }

    // Catches: a pass that fails once another VPC has a load balancer with IPv6, to whose nodes the routes lead.
    @Test
    void anIpv6BlockOfTwoPrefixListsKeepsAGuestFromAnotherVpcsNodeAlone() throws Exception {
        List<Route> own = stranger(true);
        ipv6Namespace("node", 2, true);
        publishOverIpv6("node", 2);
        routeOthers();
        own.add(listed("pl-1", route(null, "other-igw", "active"), "::/0"));
        manager.reconcile();
        assertTrue(latest("stranger").contains("fd00::2"), latest("stranger"));
        String node = latest("node");
        Route second = listed("pl-2", route(null, "igw", "active"), "::/0");
        own.add(second);

        manager.reconcile();

        assertFalse(latest("stranger").contains("fd00::2"), latest("stranger"));
        assertTrue(latest("stranger").contains(" 198.51.100.1 "), "over IPv4 it still reaches the node");
        assertEquals(node, latest("node"));

        Route fixed = route(null, "other-igw", "active");
        fixed.setDestinationIpv6CidrBlock("::/0");
        own.add(fixed);
        manager.reconcile();

        assertTrue(latest("stranger").contains("fd00::2"), "a static route comes before both");
    }

    /** A namespace of another account, in a VPC of its own with an internet gateway; the routes of its subnet. */
    private List<Route> stranger(boolean ipv6) {
        String account = "222222222222";
        prepareNamespace("stranger", 7, true);
        NetworkInterface eni = new NetworkInterface();
        eni.setVpcId("other-vpc");
        eni.setSubnetId("other-subnet");
        eni.setPrivateIpAddress("10.0.7.10");
        when(ec2.describeNetworkInterfaces(account, REGION, List.of("stranger"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        when(vpcs.effectiveVpcCidr(account, REGION, "other-vpc")).thenReturn(Optional.of("10.0.0.0/16"));
        InternetGateway other = new InternetGateway();
        other.setInternetGatewayId("other-igw");
        other.setAttachments(List.of(new InternetGatewayAttachment("other-vpc", "available")));
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of(gateway, other));
        List<Route> own = new ArrayList<>(List.of(route("0.0.0.0/0", "other-igw", "active")));
        List<RouteTable> tables = new ArrayList<>(ec2.describeRouteTables(REGION, List.of(), Map.of()));
        tables.add(table("rtb-stranger", "other-vpc", "other-subnet", own));
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(tables);
        manager.register(new SecurityGroupNftCompiler.Endpoint(account, REGION, "other-vpc", "stranger", "10.0.7.10",
                ipv6 ? List.of("2001:db8::7") : List.of(), "172.18.0.7", null, Set.of("sg"), List.of(), List.of(), true,
                Set.of("10.0.7.10"), List.of(), Map.of(), false, ipv6), "stranger", List.of());
        routeOthers();
        return own;
    }

    /** {@code route} by a prefix list that holds {@code block}. */
    private Route listed(String prefixList, Route route, String block) {
        route.setDestinationCidrBlock(null);
        route.setDestinationPrefixListId(prefixList);
        when(ec2.blocksOfRoutedPrefixList(REGION, prefixList)).thenReturn(Optional.of(List.of(block)));
        return route;
    }

    /**
     * What a store can hold that leaves nobody knowing where a subnet's routes lead: a second table, or a route to no
     * block, to a prefix list that no account has, or to one with an entry that is no block.
     */
    static List<String> unknownRoutes() {
        return List.of("tables", "198.51.100.0/33", "2001:db8::/129", "pl-gone", "pl-ipv4", "pl-ipv6", "pl-null",
                "pl-empty");
    }

    /** Stores that for the subnet, whose table has the routes {@code own}, and gives what takes it away again. */
    private Runnable unknown(String what, String vpc, String subnet, List<Route> own) {
        if ("tables".equals(what)) {
            List<RouteTable> tables = ec2.describeRouteTables(REGION, List.of(), Map.of());
            List<RouteTable> more = Stream.of("rtb-a", "rtb-b").map(id -> table(id, vpc, subnet, own)).toList();
            tables.addAll(more);
            return () -> tables.removeAll(more);
        }
        when(ec2.blocksOfRoutedPrefixList(REGION, "pl-ipv4"))
                .thenReturn(Optional.of(List.of("203.0.113.0/24", "203.0.113.0")));
        when(ec2.blocksOfRoutedPrefixList(REGION, "pl-ipv6"))
                .thenReturn(Optional.of(List.of("203.0.113.0/24", "2001:db8::/129")));
        when(ec2.blocksOfRoutedPrefixList(REGION, "pl-null"))
                .thenReturn(Optional.of(Arrays.asList("203.0.113.0/24", null)));
        when(ec2.blocksOfRoutedPrefixList(REGION, "pl-empty"))
                .thenReturn(Optional.of(List.of("203.0.113.0/24", "")));
        boolean list = what.startsWith("pl-");
        boolean ipv6 = what.contains(":");
        Route route = route(list || ipv6 ? null : what, "igw", "active");
        route.setDestinationIpv6CidrBlock(ipv6 ? what : null);
        route.setDestinationPrefixListId(list ? what : null);
        own.add(route);
        return () -> own.remove(route);
    }

    // Catches: a pass that fails for such a subnet and so closes every account's namespaces, one that takes another
    // route of its instead, and a warning in each pass or in none.
    @ParameterizedTest
    @MethodSource("unknownRoutes")
    void aSubnetWhoseRoutesLeadNobodyKnowsWhereIsClosedAloneUntilTheyAreKnown(String what) throws Exception {
        List<Route> own = installPrivateSubnet();
        String address = frontend("frontend", 3);
        registerPrivate("private", 4);
        stranger(false);
        String open = latest("private");
        assertTrue(open.contains("egress ip daddr 10.0.0.0/16 counter accept"), open);
        Map<String, Integer> written = Map.of("frontend", scripts.get("frontend").size(),
                "nat-helper", scripts.get("nat-helper").size(), "stranger", scripts.get("stranger").size());
        Runnable known = unknown(what, "vpc", "private-subnet", own);

        List<String> logged = LogCapture.formatted(VpcRoutingManager.class, () -> {
            manager.reconcile();
            manager.reconcile();
        });

        String shut = latest("private");
        assertFalse(shut.contains(" via "), shut);
        assertFalse(shut.contains("egress ip daddr 10.0.0.0/16"), shut);
        assertTrue(shut.contains("egress ip daddr " + address + " counter drop"), shut);
        assertEquals(List.of("Floci follows no route of subnet private-subnet for now: " + ("tables".equals(what)
                        ? "it has the route tables rtb-private, rtb-a, rtb-b."
                        : "its route table has a route to " + what
                        + ", which is no CIDR block and no prefix list of CIDR blocks that an account has.")),
                logged.stream().filter(line -> line.contains("route table")).toList());
        written.forEach((helper, scriptsBefore) -> assertEquals(scriptsBefore, scripts.get(helper).size(), helper));

        known.run();
        manager.reconcile();

        assertEquals(open, latest("private"));
    }

    // Catches: a NAT gateway that still carries what its own subnet's routes no longer say, or a pass that fails.
    @ParameterizedTest
    @MethodSource("unknownRoutes")
    void aNatGatewayInSuchASubnetCarriesNothing(String what) throws Exception {
        installPrivateSubnet();
        String address = frontend("frontend", 3);
        registerPrivate("private", 4);
        stranger(false);
        int written = scripts.get("stranger").size();
        unknown(what, "vpc", "subnet", routes);

        manager.reconcile();

        assertFalse(latest("nat-helper").contains(address), latest("nat-helper"));
        assertFalse(latest("private").contains(" via "), latest("private"));
        assertTrue(latest("private").contains("egress ip daddr 10.0.0.0/16 counter accept"), "its own subnet is open");
        assertFalse(latest("frontend").contains("egress ip daddr 10.0.0.0/16"), latest("frontend"));
        assertEquals(written, scripts.get("stranger").size(), "nothing changes for another account");
    }

    // Catches: such routes that fail the pass, and a guest that keeps its VPC's IPv6 or another VPC's node.
    @ParameterizedTest
    @MethodSource("unknownRoutes")
    void aGuestsIpv6IsClosedWhileItsRoutesLeadNobodyKnowsWhere(String what) throws Exception {
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        VpcIpv6CidrBlockAssociation block = new VpcIpv6CidrBlockAssociation();
        block.setIpv6CidrBlock("2001:db8:7::/56");
        block.setIpv6CidrBlockState("associated");
        Vpc vpc = new Vpc();
        vpc.setIpv6CidrBlockAssociationSet(List.of(block));
        when(ec2.describeVpcs(REGION, List.of("other-vpc"), Map.of())).thenReturn(List.of(vpc));
        List<Route> own = stranger(true);
        ipv6Namespace("node", 2, true);
        publishOverIpv6("node", 2);
        routeOthers();
        Route everything = route(null, "other-igw", "active");
        everything.setDestinationIpv6CidrBlock("::/0");
        own.add(everything);
        manager.reconcile();
        for (String reached : List.of("fd00::2/128", "2001:db8:7::/56")) {
            assertTrue(latest("stranger").contains(" ip6 daddr " + reached + " counter accept"), latest("stranger"));
        }
        String node = latest("node");
        unknown(what, "other-vpc", "other-subnet", own);

        manager.reconcile();

        String shut = latest("stranger");
        assertEquals(List.of(), shut.lines().filter(line -> line.contains(" egress ") && line.contains(" ip6 daddr ")
                && line.endsWith("accept")).toList());
        assertEquals(node, latest("node"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"closed", "starting", "retiring", "gone"})
    void eachFrontendIsRefusedWhileTheGatewayHasNoRoutes(String state) throws Exception {
        installPrivateSubnet();
        String address = frontend("frontend", 3);
        registerPrivate("private", 4);
        switch (state) {
            case "closed" -> unavailable("nat-helper");
            case "starting" -> {
                installedNats().clear();
                ec2.natGatewaysAsStored(REGION).getFirst().setState("pending");
            }
            case "retiring" -> {
                natField("retiring", true);
                ec2.natGatewaysAsStored(REGION).getFirst().setState("deleting");
            }
            default -> when(ec2.natGatewaysAsStored(REGION)).thenReturn(List.of());
        }

        manager.reconcile();

        assertFalse(latest("private").contains("198.51.100.0/24"), latest("private"));
        assertTrue(latest("private").contains("egress ip daddr " + address + " counter drop"), latest("private"));

        manager.prepareNamespaceRemovals(Set.of("frontend"));

        assertFalse(latest("private").contains("198.51.100.0/24"), latest("private"));
        assertFalse(latest("private").lines().anyMatch(line -> line.contains(address) && line.contains("accept")));
    }

    /** Catches: a namespace that loses Floci, its resolver or its metadata with the one route to all frontends. */
    @Test
    void theRangeChangesNothingButTheWayToTheFrontends() throws Exception {
        List<Route> own = installPrivateSubnet();
        String address = frontend("frontend", 3);
        registerPrivate("private", 4);
        List<String> withRange = othersThan("198.51.100.0/24");

        own.add(route("203.0.113.0/24", "igw", "blackhole"));
        manager.reconcile();

        assertTrue(latest("private").contains("\n" + address + " "), latest("private"));
        List<String> withList = othersThan(address);
        withList.removeIf(line -> line.contains("203.0.113.0/24"));
        assertEquals(withRange, withList);
    }

    private List<String> othersThan(String destination) {
        return new ArrayList<>(latest("private").lines().filter(line -> !line.contains(destination)).toList());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> installedNats() throws Exception {
        Field nats = VpcRoutingManager.class.getDeclaredField("nats");
        nats.setAccessible(true);
        return (Map<String, Object>) nats.get(manager);
    }

    @SuppressWarnings("unchecked")
    private void unavailable(String helper) throws Exception {
        Field helpers = VpcRoutingManager.class.getDeclaredField("unavailableNamespaces");
        helpers.setAccessible(true);
        ((Set<String>) helpers.get(manager)).add(helper);
    }

    private void natField(String name, Object value) throws Exception {
        Object runtime = installedNats().values().iterator().next();
        Field field = runtime.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(runtime, value);
    }

    @Test
    void aNamespaceThatRefusedItsRoutesGetsTheRangeFromTheRepeatedPass() throws Exception {
        List<Route> own = installPrivateSubnet();
        manager.retryPause = Duration.ofMillis(1);
        frontend("frontend", 3);
        registerPrivate("private", 4);
        Route other = route("203.0.113.0/24", "igw", "blackhole");
        own.add(other);
        AtomicInteger left = new AtomicInteger(3);
        refuses("private", script -> script.contains("ip -4 route show") && left.getAndDecrement() > 0);
        assertThrows(IllegalStateException.class, manager::reconcile);
        assertFalse(latest("private").contains("accept"));
        own.remove(other);

        routeOthers();

        assertTrue(latest("private").contains("egress ip daddr 198.51.100.0/24 oifname \"eth1\" counter accept"));
    }

    private static NetworkInterface interfaceFor(String helper, int host) {
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId(helper);
        eni.setVpcId("vpc");
        eni.setSubnetId("subnet");
        eni.setPrivateIpAddress("10.0." + host + ".10");
        return eni;
    }

    @Test
    void aStartingInstanceIsRoutedBeforeTheOthersLearnItsAddress() {
        admit("first", 2, true);
        prepareNamespace("second", 3, true);
        SecurityGroupNftCompiler.Endpoint second = identity("second", 3);
        manager.register(second, "second", List.of());
        int written = scripts.get("first").size();

        manager.attachStartingInstance(second, "second", "172.18.0.3");

        assertTrue(latest("second").contains("via 240.0.0.2"), "It reaches the first one from the start");
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        assertEquals(written, scripts.get("first").size(), "The first one is left to a pass that nobody waits for");
        assertEquals(1, queued.size());
        routeOthers();
        assertTrue(latest("first").contains("via 240.0.0.3"));
    }

    @Test
    void aNamespaceThatComesLeavesThePassForTheOthersQueued() {
        admit("first", 2, true);
        prepareNamespace("second", 3, true);
        manager.register(identity("second", 3), "second", List.of());
        manager.attachStartingInstance(identity("second", 3), "second", "172.18.0.3");
        int written = scripts.get("first").size();
        prepareNamespace("third", 4, true);

        manager.register(identity("third", 4), "third", List.of());
        manager.attachStartingInstance(identity("third", 4), "third", "172.18.0.4");

        assertTrue(latest("third").contains("via 240.0.0.2"));
        assertTrue(latest("third").contains("via 240.0.0.3"));
        assertEquals(written, scripts.get("first").size());
        assertEquals(1, queued.size(), "One pass brings the others all that has come");
        routeOthers();
        assertEquals(written + 1, scripts.get("first").size());
        assertTrue(latest("first").contains("via 240.0.0.3"));
        assertTrue(latest("first").contains("via 240.0.0.4"));
        assertTrue(latest("second").contains("via 240.0.0.4"));
    }

    // Catches: the first call through a new gateway, which gets no answer from an address without a way back to it.
    @Test
    void aNewGatewayIsAnsweredBeforeTheWorkloadBehindItStarts() throws Exception {
        frontend("frontend", 5);
        admit("instance", 2, true);
        prepareNamespace("private", 4, true);
        manager.register(identity("private", 4), "private", List.of());
        routeOthers();
        int written = scripts.get("private").size();
        installUnrelatedNat();
        prepareNamespace("function", 3, true);

        manager.register(identity("function", 3), "function", List.of());

        assertTrue(latest("frontend").contains("\n198.51.100.20 via 240.0.0.9 "), latest("frontend"));
        assertTrue(latest("instance").contains("\n198.51.100.20 via 240.0.0.9 "), latest("instance"));
        assertEquals(written, scripts.get("private").size(), "Nothing reaches it through the gateway");
        assertEquals(0, queued.size(), "Nothing is left for a later pass");
    }

    @Test
    void aPublicAddressThatCannotAnswerANewGatewayYetDoesNotFailTheWorkloadBehindIt() throws Exception {
        frontend("frontend", 5);
        installUnrelatedNat();
        when(docker.inspectExecCmd("frontend-exec").exec().getExitCodeLong()).thenReturn(1L, 0L);
        prepareNamespace("function", 3, true);

        manager.register(identity("function", 3), "function", List.of());

        assertTrue(latest("function").contains("accept"));
        assertEquals(VpcRoutingCommands.endpointGuard(), latest("frontend"), "It may hold half of its routes");
        routeOthers();
        assertTrue(latest("frontend").contains("\n198.51.100.20 via 240.0.0.9 "), latest("frontend"));
    }

    // Catches: one that has its way back written again with the next workload, which would fail if that failed.
    @Test
    void aPublicAddressThatAnswersANewGatewayKeepsItsRoutesWhenAnotherOneCannot() throws Exception {
        frontend("failing", 5);
        frontend("frontend", 6);
        installUnrelatedNat();
        CountDownLatch answering = new CountDownLatch(1);
        when(docker.inspectExecCmd("frontend-exec").exec().getExitCodeLong()).thenAnswer(exit -> {
            answering.countDown();
            return 0L;
        });
        when(docker.inspectExecCmd("failing-exec").exec().getExitCodeLong()).thenAnswer(exit -> {
            assertTrue(answering.await(10, TimeUnit.SECONDS));
            return 1L;
        }).thenReturn(0L);
        prepareNamespace("function", 3, true);
        manager.register(identity("function", 3), "function", List.of());
        int written = scripts.get("frontend").size();
        assertTrue(latest("frontend").contains("\n198.51.100.20 via 240.0.0.9 "), latest("frontend"));
        prepareNamespace("other", 4, true);

        manager.register(identity("other", 4), "other", List.of());

        assertEquals(written, scripts.get("frontend").size());
        assertTrue(latest("failing").contains("\n198.51.100.20 via 240.0.0.9 "), latest("failing"));
    }

    @Test
    void aPublicAddressThatHasGoneDoesNotFailTheWorkloadBehindANewGateway() throws Exception {
        frontend("frontend", 5);
        installUnrelatedNat();
        stopped("frontend");
        prepareNamespace("function", 3, true);

        manager.register(identity("function", 3), "function", List.of());
        routeOthers();

        assertTrue(latest("function").contains("accept"));
        verify(docker, never()).stopContainerCmd("frontend");
    }

    // Catches: a gateway taken as answered because its own routes are written, though that pass failed.
    @Test
    void aGatewayWhoseFirstWorkloadCannotBeRoutedIsAnsweredForTheNext() throws Exception {
        frontend("frontend", 5);
        installUnrelatedNat();
        prepareNamespace("function", 3, true);
        when(docker.inspectExecCmd("function-exec").exec().getExitCodeLong()).thenReturn(0L, 1L);
        assertThrows(IllegalStateException.class,
                () -> manager.register(identity("function", 3), "function", List.of()));
        when(docker.inspectExecCmd("function-exec").exec().getExitCodeLong()).thenReturn(0L);
        prepareNamespace("other", 4, true);

        manager.register(identity("other", 4), "other", List.of());

        assertTrue(latest("frontend").contains("\n198.51.100.20 via 240.0.0.9 "), latest("frontend"));
        int written = scripts.get("frontend").size();
        routeOthers();
        assertEquals(written, scripts.get("frontend").size(), "Nothing is left for the pass that repeats");
    }

    @Test
    void aNamespaceThatCannotBeRoutedLeavesTheOthersTheirRoutes() {
        admit("first", 2, true);
        int written = scripts.get("first").size();
        prepareNamespace("second", 3, true);
        // Its guard can be installed, its routes cannot.
        when(docker.inspectExecCmd("second-exec").exec().getExitCodeLong()).thenReturn(0L, 1L);

        assertThrows(IllegalStateException.class,
                () -> manager.register(identity("second", 3), "second", List.of()));

        assertEquals(written, scripts.get("first").size(), "A pass that did not write to it does not close it");
        assertTrue(latest("first").contains("accept"));
    }

    /**
     * Catches: a namespace whose turn had not come keeps a route that the pass withdraws, as the batch ends with the first
     * failure and only the one that failed is closed.
     */
    @Test
    void whatAPassWithdrawsIsGoneEverywhereWhenOneNamespaceRefusesItsRoutes() {
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(1);
        admit("first", 2, true);
        admit("second", 3, true);
        admit("third", 4, true);
        assertTrue(latest("third").contains("via 240.0.0.3"));
        refuses("first", script -> script.contains("ip -4 route show"));
        gateway.setAttachments(List.of());

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcile);

        assertTrue(failure.getMessage().contains("first"), failure.getMessage());
        assertFalse(latest("first").contains("accept"), "The namespace that refused its routes is closed");
        for (String helper : List.of("second", "third")) {
            assertTrue(latest(helper).contains("accept"), helper + " keeps its connections");
            assertFalse(latest(helper).contains("via 240.0.0."), helper + " keeps a route that was withdrawn");
        }
        verify(docker, never()).stopContainerCmd("first");
    }

    @Test
    void aNamespaceThatRefusedItsRoutesIsRoutedAgainWithoutAnotherChange() {
        admit("first", 2, true);
        admit("second", 3, true);
        AtomicBoolean refuses = refuses("first", script -> script.contains("ip -4 route show"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);
        int written = scripts.get("second").size();
        assertFalse(latest("first").contains("accept"));
        refuses.set(false);

        routeOthers();

        assertTrue(latest("first").contains("via 240.0.0.3"));
        assertEquals(written, scripts.get("second").size(), "The other namespace had its routes already");
    }

    /** Catches: instances without a network until somebody changes a route, after a failure that lasted a moment. */
    @Test
    void allThatAFailedPassClosedIsRoutedAgainWithoutAnotherChange() {
        admit("first", 2, true);
        admit("second", 3, true);
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of()))
                .thenThrow(new IllegalStateException("topology unavailable")).thenReturn(List.of(gateway));
        assertThrows(IllegalStateException.class, manager::reconcile);
        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));

        routeOthers();

        assertTrue(latest("first").contains("accept"));
        assertTrue(latest("second").contains("accept"));
    }

    /** Catches: a namespace that stays closed for good because it refused its routes for longer than a few seconds. */
    @Test
    void aNamespaceIsTriedUntilItTakesItsRoutes() {
        manager.retryPause = Duration.ofMillis(1);
        admit("first", 2, true);
        admit("second", 3, true);
        AtomicInteger left = new AtomicInteger(20);
        refuses("first", script -> script.contains("ip -4 route show") && left.getAndDecrement() > 0);
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        for (int call = 0; call < 3; call++) {
            assertThrows(IllegalStateException.class, manager::reconcile);
        }
        assertFalse(latest("first").contains("accept"));
        assertEquals(1, queued.size(), "one pass repeats what all failed calls left");
        int written = scripts.get("second").size();

        List<String> logged = LogCapture.captureFromThisThread(VpcRoutingManager.class, this::routeOthers).stream()
                .filter(line -> line.getLevel().intValue() >= Level.INFO.intValue()).map(LogCapture::formatted).toList();

        assertTrue(left.get() < 0, left + " refusals left");
        assertTrue(latest("first").contains("accept"));
        assertEquals(written, scripts.get("second").size(), "a namespace that has its routes is not written to");
        for (Map.Entry<String, Integer> lines : Map.of("has them now", 1, "Floci keeps trying", 1,
                "failed and is repeated", 4, "Closed VPC namespace", 0).entrySet()) {
            assertEquals(lines.getValue(), (int) logged.stream().filter(line -> line.contains(lines.getKey())).count(),
                    logged.toString());
        }
    }

    /** Catches: a pass that is repeated for as long as Floci runs, for a namespace that is gone or when Floci stops. */
    @ParameterizedTest
    @ValueSource(strings = {"removed", "shutdown", "reset"})
    void aPassIsNoLongerRepeatedWhenNobodyNeedsIt(String end) throws Exception {
        manager.retryPause = Duration.ofMillis(1);
        admit("first", 2, true);
        admit("second", 3, true);
        AtomicInteger asked = new AtomicInteger();
        refuses("first", script -> script.contains("ip -4 route show") && asked.incrementAndGet() > 0);
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);
        Thread pass = Thread.ofVirtual().start(this::routeOthers);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (asked.get() < 10 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(pass.isAlive(), "repeated " + asked + " times");

        switch (end) {
            case "removed" -> {
                manager.prepareNamespaceRemoval("first");
                missing("first");
                manager.unregister(ACCOUNT, REGION, "first");
            }
            case "shutdown" -> manager.beginShutdown();
            default -> manager.beginTeardown();
        }

        assertTrue(pass.join(Duration.ofSeconds(10)), "still repeated");
    }

    /** Catches: a pass that sleeps through the end of Floci, and with it a thread for each manager that failed. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void thePauseOfAFailingPassEndsWithRouting(boolean shutdown) throws Exception {
        manager.retryPause = Duration.ofMinutes(5);
        admit("first", 2, true);
        refuses("first", script -> script.contains("ip -4 route show"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);
        Thread pass = Thread.ofVirtual().start(this::routeOthers);
        awaitPause(pass);

        if (shutdown) {
            manager.beginShutdown();
        } else {
            manager.beginTeardown();
        }

        assertTrue(pass.join(Duration.ofSeconds(10)), "the pause goes on");
    }

    /**
     * Catches: routes that a call has withdrawn and a repeat writes back, as it read them before the call changed them.
     * The repeat stands still between its read and its write, and the change comes in between.
     */
    @Test
    void aChangeDuringARepeatHasTheLastWord() throws Exception {
        admit("first", 2, true);
        admit("second", 3, true);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(invocation -> {
            int nth = reads.incrementAndGet();
            if (nth == 1) {
                throw new IllegalStateException("topology unavailable");
            }
            InternetGateway seen = new InternetGateway();
            seen.setInternetGatewayId("igw");
            seen.setAttachments(List.copyOf(gateway.getAttachments()));
            if (nth == 2) {
                read.countDown();
                assertTrue(changed.await(10, TimeUnit.SECONDS));
            }
            return List.of(seen);
        });
        assertThrows(IllegalStateException.class, manager::reconcile);
        Thread repeat = Thread.ofVirtual().start(this::routeOthers);
        assertTrue(read.await(10, TimeUnit.SECONDS), "the repeat has not read the topology");
        gateway.setAttachments(List.of());
        Thread call = Thread.ofPlatform().start(manager::reconcile);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (call.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(Thread.State.BLOCKED, call.getState(), "the call waits for the pass in progress");
        changed.countDown();

        assertTrue(call.join(Duration.ofSeconds(10)));
        assertTrue(repeat.join(Duration.ofSeconds(10)));

        assertTrue(scripts.get("second").stream().anyMatch(script -> script.contains("via 240.0.0.2")));
        for (String helper : List.of("first", "second")) {
            assertTrue(latest(helper).contains("accept"));
            assertFalse(latest(helper).contains("via 240.0.0."), helper + " has the route that was withdrawn");
        }
    }

    private static void awaitPause(Thread pass) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (pass.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(Thread.State.TIMED_WAITING, pass.getState(), "the pass has not failed");
    }

    /** Catches: a repeat that calls which keep failing push away for as long as they come. */
    @Test
    void callsThatKeepFailingDoNotPutTheRepeatOff() throws Exception {
        manager.retryPause = Duration.ofMillis(300);
        admit("first", 2, true);
        AtomicInteger asked = new AtomicInteger();
        refuses("first", script -> script.contains("ip -4 route show") && asked.incrementAndGet() > 0);
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);
        Thread pass = Thread.ofVirtual().start(this::routeOthers);
        awaitPause(pass);
        int before = asked.get();
        int calls = 0;

        // Always sooner than a pause ends, so one that began anew with each call would never end.
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3); System.nanoTime() < end; calls++) {
            assertThrows(IllegalStateException.class, manager::reconcile);
            Thread.sleep(20);
        }

        assertTrue(asked.get() - before > calls, calls + " calls, and none of the pass that repeats");
        assertEquals(0, queued.size(), "one pass repeats");
        manager.beginShutdown();
        assertTrue(pass.join(Duration.ofSeconds(10)));
    }

    /** Catches: a new instance that its peers learn of only after the pause of a pass that fails for another. */
    @Test
    void anArrivalEndsThePauseOfAFailingPassAndACallThatFailsDoesNot() throws Exception {
        manager.retryPause = Duration.ofMinutes(5);
        admit("first", 2, true);
        admit("peer", 3, true);
        AtomicInteger asked = new AtomicInteger();
        refuses("first", script -> script.contains("ip -4 route show") && asked.incrementAndGet() > 0);
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);
        Thread pass = Thread.ofVirtual().start(this::routeOthers);
        awaitPause(pass);
        int before = asked.get();

        assertThrows(IllegalStateException.class, manager::reconcile);
        Thread.sleep(200);
        assertEquals(before + 1, asked.get(), "the call has asked the closed namespace, and nobody again after it");

        admit("second", 4, true);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!latest("peer").contains("via 240.0.0.4") && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(latest("peer").contains("via 240.0.0.4"), latest("peer"));
        manager.beginShutdown();
        assertTrue(pass.join(Duration.ofSeconds(10)));
    }

    @Test
    void aNamespaceThatRefusesItsRoutesFailsNoStartButItsOwn() {
        admit("first", 2, true);
        refuses("first", script -> script.contains("ip -4 route show"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile, "Who changes a route hears of it");
        prepareNamespace("second", 3, true);

        assertDoesNotThrow(() -> manager.register(identity("second", 3), "second", List.of()));

        assertTrue(latest("second").contains("accept"));
        assertFalse(latest("first").contains("accept"));
        prepareNamespace("third", 4, true);
        refuses("third", script -> script.contains("ip -4 route show"));
        assertThrows(IllegalStateException.class,
                () -> manager.register(identity("third", 4), "third", List.of()));
    }

    /** Catches: an interface that stays in use after its instance is gone, because another instance is closed. */
    @Test
    void aNamespaceLeavesBesideAClosedOne() {
        admit("first", 2, true);
        admit("second", 3, true);
        admit("third", 4, true);
        assertTrue(latest("third").contains("via 240.0.0.3"));
        refuses("first", script -> script.contains("ip -4 route show"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);

        assertDoesNotThrow(() -> manager.prepareNamespaceRemoval("second"));

        assertTrue(latest("third").contains("accept"));
        assertFalse(latest("third").contains("via 240.0.0.3"), "third still has a way to the one that leaves");
        assertFalse(latest("first").contains("accept"), "The one that refused its routes stays closed");
        missing("second");
        assertDoesNotThrow(() -> manager.unregister(ACCOUNT, REGION, "second"));
        assertFalse(manager.publicInstanceAddresses().contains("172.18.0.3"));
    }

    /** Catches: an interface taken for free although not every namespace has given up its way to it. */
    @Test
    void aNamespaceDoesNotLeaveWhileAPassFailsForAll() {
        admit("first", 2, true);
        admit("second", 3, true);
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of()))
                .thenThrow(new IllegalStateException("topology unavailable"));

        assertThrows(IllegalStateException.class, () -> manager.prepareNamespaceRemoval("second"));
    }

    /** Catches: listeners taken for published on a load balancer's own namespace that is closed. */
    @Test
    void listenersArePublishedBesideAClosedNamespaceButNotOnIt() {
        frontend("zone-a", 2);
        frontend("zone-b", 3);
        refuses("zone-a", script -> script.contains("ip -4 route show"));

        assertThrows(IllegalStateException.class,
                () -> manager.publishFrontendListeners(List.of(listeners("zone-a", 2, Set.of(80)))));

        assertDoesNotThrow(() -> manager.publishFrontendListeners(List.of(listeners("zone-b", 3, Set.of(80)))));
        assertFalse(latest("zone-a").contains("accept"));
        assertThrows(IllegalStateException.class,
                () -> manager.publishFrontendListeners(List.of(listeners("zone-a", 2, Set.of(443)))));
    }

    /** Catches: an interface that cannot be attached to an instance because another instance is closed. */
    @Test
    void aNamespaceThatRefusesItsRoutesFailsNoChangeOfAnothersDevices() {
        admit("first", 2, true);
        admit("second", 3, true);
        refuses("first", script -> script.contains("ip -4 route show"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));
        assertThrows(IllegalStateException.class, manager::reconcile);
        ClosedDevices closed = new ClosedDevices(Set.of("eth3"), Set.of());

        assertDoesNotThrow(() -> manager.closeDevices("second", closed));

        assertTrue(latest("second").contains("eth3"), latest("second"));
        assertFalse(latest("first").contains("accept"), "The one that refused its routes stays closed");
        assertThrows(IllegalStateException.class, () -> manager.closeDevices("first", closed));
    }

    /** One that takes no guard either is stopped, and no other namespace leads to its address any more. */
    @Test
    void aNamespaceThatCannotBeClosedIsStoppedAndLeftOut() {
        admit("first", 2, true);
        admit("second", 3, true);
        refuses("first", script -> true);
        endsWhenStopped("first");
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));

        assertDoesNotThrow(manager::reconcile);

        assertEquals(Set.of("172.18.0.3"), manager.publicInstanceAddresses());
        assertTrue(latest("second").contains("accept"));
        assertFalse(latest("second").contains("via 240.0.0.2"), latest("second"));
    }

    @Test
    void aNamespaceThatCanBeNeitherClosedNorStoppedClosesAll() {
        admit("first", 2, true);
        admit("second", 3, true);
        refuses("first", script -> true);
        when(docker.stopContainerCmd("first")).thenThrow(new ConflictException("Docker cannot stop it"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));

        assertThrows(IllegalStateException.class, manager::reconcile);

        assertFalse(latest("second").contains("accept"));
    }

    /** Nothing tells that it is this namespace alone. */
    @Test
    void aWriteThatDockerFailsClosesAll() {
        admit("first", 2, true);
        admit("second", 3, true);
        ExecCreateCmd ordinary = docker.execCreateCmd("first");
        AtomicBoolean once = new AtomicBoolean();
        when(docker.execCreateCmd("first")).thenAnswer(invocation -> {
            if (once.compareAndSet(false, true)) {
                throw new RuntimeException("Docker does not answer");
            }
            return ordinary;
        });
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));

        assertThrows(RuntimeException.class, manager::reconcile);

        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));
    }

    /** Catches: every namespace closed, and its traffic with it, because one helper did not write in time. */
    @Test
    void aNamespaceThatIsLateIsClosedAloneAndTheOthersAreWritten() {
        manager.routeSeconds = 1;
        admit("first", 2, true);
        admit("second", 3, true);
        assertTrue(latest("second").contains("via 240.0.0.2"));
        AtomicBoolean late = late("first");
        gateway.setAttachments(List.of());

        assertThrows(VpcRoutingManager.ClosedNamespaceException.class, manager::reconcile);

        assertEquals(VpcRoutingCommands.endpointGuard(), latest("first"));
        assertTrue(latest("second").contains("accept"));
        assertFalse(latest("second").contains("via 240.0.0.2"), "second keeps a route that this pass withdraws");
        verify(docker, never()).stopContainerCmd(any());
        late.set(false);
        routeOthers();
        assertTrue(latest("first").contains("accept"));
    }

    /** Catches: one that is late and takes no guard: an earlier script may write in it, so it must not run. */
    @Test
    void aLateNamespaceThatCannotBeClosedIsStoppedAndLeftOut() {
        manager.routeSeconds = 1;
        admit("first", 2, true);
        admit("second", 3, true);
        refuses("first", VpcRoutingCommands.endpointGuard()::equals);
        late("first");
        endsWhenStopped("first");
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));

        assertDoesNotThrow(manager::reconcile);

        assertEquals(Set.of("172.18.0.3"), manager.publicInstanceAddresses());
        assertTrue(latest("second").contains("accept"));
        assertFalse(latest("second").contains("via 240.0.0.2"), latest("second"));
    }

    @Test
    void aLateNamespaceThatCanBeNeitherClosedNorStoppedClosesAll() {
        manager.routeSeconds = 1;
        admit("first", 2, true);
        admit("second", 3, true);
        refuses("first", VpcRoutingCommands.endpointGuard()::equals);
        late("first");
        when(docker.stopContainerCmd("first")).thenThrow(new ConflictException("Docker cannot stop it"));
        routes.addFirst(route("172.18.0.9/32", "igw", "blackhole"));

        assertThrows(IllegalStateException.class, manager::reconcile);

        assertEquals(VpcRoutingCommands.endpointGuard(), latest("second"));
    }

    /** Catches: every namespace closed because one NAT gateway did not take its routes. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGatewayThatTakesNoRoutesIsClosedAloneUntilItDoes(boolean isLate) throws Exception {
        manager.routeSeconds = 1;
        admit("first", 2, true);
        installUnrelatedNat();
        AtomicBoolean refusing = isLate ? late("nat-helper")
                : refuses("nat-helper", script -> script.contains("ip -4 route show"));

        assertThrows(VpcRoutingManager.ClosedNamespaceException.class, manager::reconcile);

        assertEquals(VpcRoutingCommands.natGuard(), latest("nat-helper"));
        assertTrue(latest("first").contains("via 240.0.0.9"), latest("first"));
        verify(docker, never()).stopContainerCmd(any());
        refusing.set(false);
        routeOthers();
        assertTrue(latest("nat-helper").contains("accept"));
    }

    @Test
    void aGatewayThatCannotBeClosedIsStoppedAndLeftOut() throws Exception {
        admit("first", 2, true);
        installUnrelatedNat();
        manager.reconcile();
        assertTrue(latest("first").contains("via 240.0.0.9"));
        refuses("nat-helper", script -> true);
        endsWhenStopped("nat-helper");
        ec2.describeInternetGateways(REGION, List.of(), Map.of()).getLast().setAttachments(List.of());

        assertDoesNotThrow(manager::reconcile);

        assertTrue(latest("first").contains("accept"));
        assertFalse(latest("first").contains("via 240.0.0.9"), latest("first"));
    }

    /**
     * The helper runs until Floci stops it. Its worker does that while another one works, so the answers are set
     * before: a mock that is stubbed meanwhile can give the stub to the other's call.
     */
    private void endsWhenStopped(String helper) {
        AtomicBoolean ended = new AtomicBoolean();
        when(docker.inspectContainerCmd(helper).exec().getState().getRunning())
                .thenAnswer(invocation -> !ended.get());
        ExecCreateCmd running = docker.execCreateCmd(helper);
        when(docker.execCreateCmd(helper)).thenAnswer(invocation -> {
            if (ended.get()) {
                throw new ConflictException("container is not running");
            }
            return running;
        });
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(docker.stopContainerCmd(helper)).thenReturn(stop);
        when(stop.exec()).thenAnswer(invocation -> {
            ended.set(true);
            return null;
        });
    }

    /** The helper takes its route scripts and ends none of them, as long as the answer is true. */
    private AtomicBoolean late(String helper) {
        AtomicBoolean late = new AtomicBoolean(true);
        ExecStartCmd start = docker.execStartCmd(helper + "-exec");
        doAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            if (!late.get() || !latest(helper).contains("ip -4 route show")) {
                callback.onComplete();
            }
            return callback;
        }).when(start).exec(any());
        return late;
    }

    /** The helper runs commands, but fails each script that {@code refused} takes, as long as the answer is true. */
    private AtomicBoolean refuses(String helper, Predicate<String> refused) {
        AtomicBoolean refuses = new AtomicBoolean(true);
        AtomicReference<String> last = new AtomicReference<>("");
        ExecCreateCmd create = docker.execCreateCmd(helper);
        doAnswer(invocation -> {
            String[] argv = (String[]) invocation.getRawArguments()[0];
            boolean script = "sh".equals(argv[0]);
            last.set(script ? argv[argv.length - 1] : null);
            if (script) {
                scripts.get(helper).add(argv[argv.length - 1]);
                beginnings.putIfAbsent(helper, argv[2]);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd(helper + "-exec").exec().getExitCodeLong()).thenAnswer(invocation ->
                refuses.get() && last.get() != null && refused.test(last.get()) ? 1L : 0L);
        return refuses;
    }

    @Test
    void aFailedPassForTheOthersIsRepeated() {
        admit("first", 2, true);
        prepareNamespace("second", 3, true);
        manager.register(identity("second", 3), "second", List.of());
        manager.attachStartingInstance(identity("second", 3), "second", "172.18.0.3");
        when(docker.inspectExecCmd("first-exec").exec().getExitCodeLong()).thenReturn(1L, 0L);

        routeOthers();

        assertTrue(latest("first").contains("via 240.0.0.3"), "The second attempt opens what the first has closed");
        assertTrue(latest("second").contains("via 240.0.0.2"));
    }

    @Test
    void aStartingInstanceThatCannotJoinTheTransportNetworkGetsNoPublicAddress() {
        admit("first", 2, true);
        prepareNamespace("second", 3, true);
        manager.register(identity("second", 3), "second", List.of());
        attachmentsWithoutTransport("second", 3);
        ConflictException refused = new ConflictException("no address left");
        when(docker.connectToNetworkCmd().withNetworkId("public-network").withContainerId("second").exec())
                .thenThrow(refused);

        assertSame(refused, assertThrows(ConflictException.class,
                () -> manager.attachStartingInstance(identity("second", 3), "second", "172.18.0.3")));

        assertEquals(Set.of("172.18.0.2"), manager.publicInstanceAddresses());
        assertTrue(latest("first").contains("accept"));
        assertFalse(latest("first").contains("via 240.0.0.3"));
    }

    @Test
    void quarantineFailuresDoNotReplaceTheOriginalException() {
        admit("first", 2, true);
        admit("second", 3, true);
        ConflictException failure = new ConflictException("Docker unavailable during quarantine");
        when(docker.inspectContainerCmd("second").exec()).thenThrow(failure);
        when(docker.execCreateCmd("second")).thenThrow(failure);
        when(docker.stopContainerCmd("second")).thenThrow(failure);
        gateway.setAttachments(List.of());

        assertSame(failure, assertThrows(ConflictException.class, manager::reconcile));

        assertFalse(latest("first").contains("accept"));
    }

    private void admit(String helper, int host, boolean internal) {
        prepareNamespace(helper, host, internal);
        SecurityGroupNftCompiler.Endpoint identity = identity(helper, host);
        manager.register(identity, helper, List.of());
        manager.attachPublicInstance(identity, helper, "172.18.0." + host);
    }

    private void prepareNamespace(String helper, int host, boolean internal) {
        String privateIp = "10.0." + host + ".10";
        NetworkInterface eni = new NetworkInterface();
        eni.setVpcId("vpc");
        eni.setSubnetId("subnet");
        eni.setPrivateIpAddress(privateIp);
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of(helper), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        attachments(helper, host, "");
        when(docker.inspectContainerCmd(helper).exec().getName()).thenReturn("/" + helper);
        when(docker.inspectContainerCmd(helper).exec().getState().getRunning()).thenReturn(true);
        Network control = mock(Network.class);
        when(control.getInternal()).thenReturn(internal);
        when(control.getId()).thenReturn("control-network");
        when(control.getDriver()).thenReturn("bridge");
        Network.ContainerNetworkConfig upstream = JSON.convertValue(
                Map.of("IPv4Address", "172.18.0.20/16"), Network.ContainerNetworkConfig.class);
        when(control.getContainers()).thenReturn(Map.of("frontdoor", upstream));
        when(docker.inspectNetworkCmd().withNetworkId("control-network").exec()).thenReturn(control);
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn(helper + "-exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd(helper)).thenReturn(create);
        scripts.put(helper, new ArrayList<>());
        doAnswer(invocation -> {
            String[] argv = (String[]) invocation.getRawArguments()[0];
            if ("sh".equals(argv[0])) {
                scripts.get(helper).add(argv[argv.length - 1]);
                beginnings.putIfAbsent(helper, argv[2]);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd(helper + "-exec").exec().getExitCodeLong()).thenReturn(0L);
        interfaces(helper, "172.18.0." + host, privateIp, "240.0.0." + host);
    }

    /** The networks of a helper, whose attachments have ids that end with {@code suffix}. */
    private void attachments(String helper, int host, String suffix) {
        when(docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks()).thenReturn(Map.of(
                "control", attachment("control-network", "172.18.0." + host, helper + "-control" + suffix),
                "vpc", attachment("vpc-network", "10.0." + host + ".10", helper + "-vpc" + suffix),
                "public", attachment("public-network", "240.0.0." + host, helper + "-public" + suffix)));
    }

    private void attachmentsWithoutTransport(String helper, int host) {
        when(docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks()).thenReturn(Map.of(
                "control", attachment("control-network", "172.18.0." + host, helper + "-control"),
                "vpc", attachment("vpc-network", "10.0." + host + ".10", helper + "-vpc")));
    }

    /** The helper's interfaces eth0, eth1 and so on have these addresses. */
    private void interfaces(String helper, String... addresses) {
        List<Map<String, Object>> devices = new ArrayList<>();
        for (String address : addresses) {
            devices.add(Map.of("ifname", "eth" + devices.size(), "addr_info", List.of(Map.of("local", address))));
        }
        ExecStartCmd start = docker.execStartCmd(helper + "-exec");
        doAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT,
                    JSON.writeValueAsString(devices).getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        }).when(start).exec(any());
    }

    private String latest(String helper) {
        return scripts.get(helper).getLast();
    }

    private static SecurityGroupNftCompiler.Endpoint identity(String eni, int host) {
        return new SecurityGroupNftCompiler.Endpoint(
                ACCOUNT, REGION, "vpc", eni, "10.0." + host + ".10", "172.18.0." + host,
                Set.of("sg"), List.of(), List.of(), true, Set.of("10.0." + host + ".10"));
    }

    private static ContainerNetwork attachment(String network, String address) {
        return attachment(network, address, network + address);
    }

    private static ContainerNetwork attachment(String network, String address, String id) {
        return JSON.convertValue(Map.of("NetworkID", network, "IPAddress", address, "EndpointID", id),
                ContainerNetwork.class);
    }

    private static Route route(String cidr, String gateway, String state) {
        Route route = new Route();
        route.setDestinationCidrBlock(cidr);
        route.setGatewayId(gateway);
        route.setState(state);
        return route;
    }

    @Test
    void bridgePreparationFailureQuarantinesExistingPeersAndAllowsRecovery() {
        manager = new VpcRoutingManager(config, ec2, vpcs, docker, containers, lifecycle, JSON);
        manager.others = queued::add;
        admit("first", 2, true);
        admit("second", 3, true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcile);

        assertEquals("The public AWS API bridge has no container endpoint resolver", failure.getMessage());
        assertFalse(latest("first").contains("accept"));
        assertFalse(latest("second").contains("accept"));
        assertEquals(Set.of("172.18.0.2", "172.18.0.3"), manager.publicInstanceAddresses());
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(false);
        manager.reconcile();
        assertTrue(latest("first").contains("via 240.0.0.3"));
    }
}
