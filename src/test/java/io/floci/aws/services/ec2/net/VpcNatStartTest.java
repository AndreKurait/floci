package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkResponse;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ListedContainers;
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
import io.floci.aws.testutil.LogCapture;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.LogRecord;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * NAT gateways start beside each other and beside every other VPC's routing work. VPC {@code n} has the gateway
 * {@code nat-n} in a public subnet, and a private subnet that reaches the shared public frontend through it.
 */
class VpcNatStartTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final int VPCS = 2 * VpcRoutingManager.NAT_STARTS;
    private static final int FRONTEND = 100;
    private static final Pattern GATEWAY = Pattern.compile("nat-\\d+");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class));
    private final ContainerBuilder containers = new ContainerBuilder(config, null, null);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final VpcRoutingManager manager = new VpcRoutingManager(config, ec2, vpcs, docker, containers, lifecycle,
            JacksonConfig.jsonMapper());
    private final Map<CompletableFuture<Void>, Thread> callers = new ConcurrentHashMap<>();
    private final Map<String, NatGateway> declared = new ConcurrentHashMap<>();
    private final List<RouteTable> tables = new CopyOnWriteArrayList<>();
    /** The gateways' containers, in the order they were started, and those not removed again. */
    private final List<String> started = new CopyOnWriteArrayList<>();
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Set<String> stopped = ConcurrentHashMap.newKeySet();
    private final AtomicInteger starting = new AtomicInteger();
    private final AtomicInteger mostStarting = new AtomicInteger();
    private final AtomicInteger publicNetworks = new AtomicInteger();
    private final Map<String, List<String>> scripts = new ConcurrentHashMap<>();
    /** What the shell of each helper's first script is given ahead of the script. */
    private final Map<String, String> beginnings = new ConcurrentHashMap<>();
    private final Map<String, String> execs = new ConcurrentHashMap<>();
    private final AtomicInteger execIds = new AtomicInteger();
    private volatile Consumer<String> onStart = gateway -> { };
    private volatile Consumer<String> onAttach = gateway -> { };
    private volatile Consumer<String> onInspect = helper -> { };
    private volatile Consumer<String> onRemove = helper -> { };
    private volatile BiConsumer<String, String> onExec = (helper, script) -> { };
    private String frontend;

    @BeforeEach
    void oneFrontendAndManyVpcs() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(8);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("helper:test");
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(vpcs.enabled()).thenReturn(true);
        when(vpcs.effectiveVpcCidr(eq(ACCOUNT), eq(REGION), anyString())).thenAnswer(call ->
                Optional.of("10." + number(call.getArgument(2)) + ".0.0/16"));
        when(vpcs.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> {
                    onAttach.accept(call.<String>getArgument(4).substring("helper-".length()));
                    return Optional.of("network");
                });
        List<InternetGateway> internet = new ArrayList<>();
        for (int vpc = 1; vpc <= VPCS; vpc++) {
            tables.add(table(vpc, "private-" + vpc, natRoute("0.0.0.0/0", "nat-" + vpc)));
            tables.add(table(vpc, "public-" + vpc,
                    new Route("0.0.0.0/0", "igw-" + vpc, "CreateRoute").withState("active")));
            InternetGateway gateway = new InternetGateway();
            gateway.setInternetGatewayId("igw-" + vpc);
            InternetGatewayAttachment attachment = new InternetGatewayAttachment();
            attachment.setVpcId("vpc-" + vpc);
            attachment.setState("available");
            gateway.setAttachments(List.of(attachment));
            internet.add(gateway);
        }
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(tables);
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(internet);
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of());
        when(ec2.describeNatGateways(eq(REGION), anyList(), eq(Map.of()))).thenAnswer(call -> {
            List<String> ids = call.getArgument(1);
            return declared.values().stream()
                    .filter(gateway -> ids.isEmpty() || ids.contains(gateway.getNatGatewayId())).toList();
        });
        when(ec2.natGatewaysAsStored(REGION)).thenAnswer(call -> List.copyOf(declared.values()));
        when(ec2.describeNetworkInterfaces(eq(ACCOUNT), eq(REGION), anyList(), anyMap())).thenAnswer(call ->
                new NetworkInterfaceListResult(List.of(eni(number(call.<List<String>>getArgument(2).getFirst()))), null));
        when(lifecycle.createAndStart(any(ContainerSpec.class))).thenAnswer(call -> start(call.getArgument(0)));
        doAnswer(call -> {
            onRemove.accept(call.getArgument(0));
            running.remove(call.<String>getArgument(0));
            return null;
        }).when(lifecycle).removeIfExistsStrict(anyString());
        dockerHoldsThePublicNetwork();
        dockerRunsEveryExec();
        when(docker.inspectContainerCmd(anyString())).thenAnswer(call -> inspect(call.getArgument(0)));
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(list.exec()).thenReturn(List.of());
        when(docker.listContainersCmd()).thenReturn(list);
        manager.replacements = new HelperReplacements(Collections.nCopies(3, Duration.ofMillis(20)),
                Duration.ofHours(1));
        frontend = manager.attachPublicFrontend(ACCOUNT, REGION, eni(FRONTEND), "helper-" + FRONTEND);
    }

    @AfterEach
    void stopThreads() {
        callers.values().forEach(Thread::interrupt);
    }

    /** Catches: a helper that takes no routes, as its first script is none that closes it. */
    @AfterEach
    void everyHelperIsClosedBeforeAnyOtherScriptRunsInIt() {
        beginnings.forEach((helper, beginning) ->
                assertTrue(beginning.contains("> \"$floci_scripts-owner\""), helper + " begins with " + beginning));
    }

    @Test
    void anotherVpcIsRoutedWhileAGatewayStarts() throws Exception {
        Block block = blockStarts();
        CompletableFuture<Void> creation = create(1);
        block.entered(1);

        register(2).get(15, TimeUnit.SECONDS);
        async(manager::reconcile).get(15, TimeUnit.SECONDS);
        async(() -> manager.unregister(ACCOUNT, REGION, "eni-2")).get(15, TimeUnit.SECONDS);

        assertFalse(creation.isDone());
        block.release();
        creation.get(15, TimeUnit.SECONDS);
    }

    @Test
    void gatewaysStartSideBySideUpToTheBound() throws Exception {
        Block block = blockStarts();
        List<CompletableFuture<Void>> creations = new ArrayList<>();
        for (int gateway = 1; gateway <= VPCS; gateway++) {
            creations.add(create(gateway));
        }
        // Every start of a full round is in progress at once, so the round takes as long as one gateway.
        block.entered(VpcRoutingManager.NAT_STARTS);
        block.release();
        for (CompletableFuture<Void> creation : creations) {
            creation.get(15, TimeUnit.SECONDS);
        }

        assertEquals(VpcRoutingManager.NAT_STARTS, mostStarting.get());
        assertEquals(VPCS, Set.copyOf(started).size());
        assertEquals(1, publicNetworks.get(), "the gateways share one public network");
    }

    @Test
    void noPassRoutesToAGatewayBeforeItIsReady() throws Exception {
        register(1).get(15, TimeUnit.SECONDS);
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onAttach = gateway -> {
            attaching.countDown();
            await(release);
        };
        CompletableFuture<Void> creation = create(1);
        assertTrue(attaching.await(15, TimeUnit.SECONDS));

        // Declared available already, as a gateway that a restart brings back is.
        declared.get("nat-1").setState("available");
        async(manager::reconcile).get(15, TimeUnit.SECONDS);

        assertFalse(routedThroughNat(1), latest(1));
        assertTrue(latest(1).contains("egress ip daddr " + frontend + " counter drop"), latest(1));
        assertEquals(List.of("nat-1"), started);
        assertEquals(List.of(VpcRoutingCommands.natGuard()), natScripts(1));
        release.countDown();
        creation.get(15, TimeUnit.SECONDS);
        manager.reconcile();
        assertTrue(routedThroughNat(1), latest(1));
        assertTrue(natScripts(1).getLast().contains("ip daddr " + frontend + " snat ip to 203.0.113.1"));
    }

    @Test
    void callsForOneGatewayShareItsStart() throws Exception {
        Block block = blockStarts();
        CompletableFuture<Void> first = create(1);
        block.entered(1);
        CompletableFuture<Void> second = create(1);
        waitUntil(() -> waits(second));
        block.release();

        first.get(15, TimeUnit.SECONDS);
        second.get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1"), started);
    }

    @Test
    void deletionWaitsForAStartAndLeavesNothingBehind() throws Exception {
        register(1).get(15, TimeUnit.SECONDS);
        Block block = blockStarts();
        CompletableFuture<Void> creation = create(1);
        block.entered(1);
        CompletableFuture<Void> deletion = async(() -> manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1"));
        waitUntil(() -> waits(deletion));
        // Neither the start nor its deletion holds other VPCs back.
        register(2).get(15, TimeUnit.SECONDS);
        assertFalse(deletion.isDone(), "the addresses are released when this returns, so the container must be gone");
        block.release();

        creation.get(15, TimeUnit.SECONDS);
        declared.get("nat-1").setState("available");
        async(manager::reconcile).get(15, TimeUnit.SECONDS);
        deletion.get(15, TimeUnit.SECONDS);

        assertEquals(Set.of(), running);
        assertFalse(routedThroughNat(1), latest(1));
        declared.remove("nat-1");
        manager.natDeleted(ACCOUNT, REGION, "nat-1");
        assertFalse(routedThroughNat(1), latest(1));
        assertNothingIsLeft(1, 2);
    }

    @Test
    void aGatewayDeletedBeforeItsTurnIsNeverStarted() throws Exception {
        Block block = blockStarts();
        List<CompletableFuture<Void>> creations = new ArrayList<>();
        for (int gateway = 1; gateway <= VpcRoutingManager.NAT_STARTS; gateway++) {
            creations.add(create(gateway));
        }
        block.entered(VpcRoutingManager.NAT_STARTS);
        CompletableFuture<Void> queued = create(VPCS);
        waitUntil(() -> waits(queued));
        CompletableFuture<Void> deletion = async(() -> manager.prepareNatDeletion(ACCOUNT, REGION, "nat-" + VPCS));
        waitUntil(() -> waits(deletion));
        block.release();

        deletion.get(15, TimeUnit.SECONDS);
        assertEquals("NAT declaration is being deleted", failure(queued).getMessage());
        for (CompletableFuture<Void> creation : creations) {
            creation.get(15, TimeUnit.SECONDS);
        }
        assertFalse(started.contains("nat-" + VPCS), started.toString());
    }

    @Test
    void aFailedStartRemovesItsContainerAndCanBeRetried() throws Exception {
        IllegalStateException refused = new IllegalStateException("no such network");
        onAttach = gateway -> {
            throw refused;
        };
        assertSame(refused, failure(create(1)));
        assertEquals(Set.of(), running);
        onAttach = gateway -> { };
        onInspect = helper -> {
            if (helper.equals("helper-nat-1") && running.contains(helper)) {
                onInspect = ignored -> { };
                throw refused;
            }
        };
        assertSame(refused, failure(create(1)));
        assertEquals(Set.of(), running, "a container that started but could not be inspected is removed too");

        create(1).get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1", "nat-1", "nat-1"), started);
        assertEquals(Set.of("helper-nat-1"), running);
    }

    @Test
    void aFailedStartThatCannotBeRemovedStaysForItsDeletion() throws Exception {
        IllegalStateException refused = new IllegalStateException("no such network");
        IllegalStateException busy = new IllegalStateException("Docker is busy");
        onAttach = gateway -> {
            throw refused;
        };
        onRemove = helper -> {
            throw busy;
        };
        Throwable failure = failure(create(1));
        assertSame(refused, failure);
        assertEquals(List.of(busy), List.of(failure.getSuppressed()));
        assertEquals("NAT packet runtime is retiring", failure(create(1)).getMessage());

        onRemove = helper -> { };
        manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1");
        assertEquals(Set.of(), running);
    }

    // Catches: a gateway that can't start since its container of a killed run still holds the address, and a start that
    // takes a container away that is not certainly that one.
    @Test
    void aStartRemovesOnlyWhatAnEarlierRunLeftOfTheSameGateway() throws Exception {
        String own = ContainerStorageHelper.ownerIdentity(config);
        dockerLists(left("left-1", "nat-1", ACCOUNT, own, null), left("other-gateway-1", "nat-2", ACCOUNT, own, null),
                left("other-account-1", "nat-1", "222222222222", own, null),
                left("other-owner-1", "nat-1", ACCOUNT, "elsewhere/1", null),
                left("other-state-1", "nat-1", ACCOUNT, own, "another-directory"), plain("unlabelled-1"));
        List<String> removed = new CopyOnWriteArrayList<>();
        onRemove = removed::add;
        onStart = gateway -> assertEquals(List.of("left-1"), removed, "the address must be free before the attachment");

        create(1).get(15, TimeUnit.SECONDS);

        assertEquals(List.of("left-1"), removed);
        assertEquals(List.of("nat-1"), started);
    }

    // Catches: the address of a deleted gateway given out again while a killed run's container still holds it.
    @Test
    void theDeletionOfAGatewayWithoutARuntimeRemovesWhatAnEarlierRunLeft() {
        String own = ContainerStorageHelper.ownerIdentity(config);
        dockerLists(left("left-1", "nat-1", ACCOUNT, own, null), left("other-gateway-1", "nat-2", ACCOUNT, own, null));
        List<String> removed = new CopyOnWriteArrayList<>();
        onRemove = removed::add;

        manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1");

        assertEquals(List.of("left-1"), removed);
    }

    // Catches: an address given out while a killed run's container may hold it.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeletionThatCannotRemoveALeftoverFailsAndCanBeRepeated(boolean listed) {
        Container left = refuseDeletion(listed);
        List<String> removed = dockerIsBackWith(left);

        manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1");

        assertEquals(List.of("left-1"), removed);
    }

    // Catches: a gateway that stays declared since its deletion failed, but that no namespace can use any more.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGatewayWhoseDeletionFailedServesTheNextNamespace(boolean listed) throws Exception {
        Container left = refuseDeletion(listed);
        List<String> removed = dockerIsBackWith(left);

        register(1).get(15, TimeUnit.SECONDS);

        assertEquals(List.of("left-1"), removed);
        assertEquals(List.of("nat-1"), started);
        assertTrue(routedThroughNat(1), latest(1));
    }

    /** Fails the deletion of an available gateway, as Docker lists nothing or does not remove what it lists. */
    private Container refuseDeletion(boolean listed) {
        Container left = left("left-1", "nat-1", ACCOUNT, ContainerStorageHelper.ownerIdentity(config), null);
        IllegalStateException away = new IllegalStateException("Docker is away");
        if (listed) {
            dockerLists(left);
            onRemove = helper -> {
                throw away;
            };
        } else {
            when(docker.listContainersCmd()).thenThrow(away);
        }
        declare(1, "nat-1").setState("available");
        assertSame(away, assertThrows(IllegalStateException.class,
                () -> manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1")));
        return left;
    }

    /** What is removed from now on. */
    private List<String> dockerIsBackWith(Container left) {
        dockerLists(left);
        List<String> removed = new CopyOnWriteArrayList<>();
        onRemove = removed::add;
        return removed;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRestartBringsBackAVpcsGatewaysTogetherBeforeItsFirstNamespaceIsRouted(boolean batch) throws Exception {
        for (String id : List.of("nat-1", "nat-12", "nat-13")) {
            declare(1, id).setState("available");
        }
        privateRoutes(1, natRoute("0.0.0.0/0", "nat-1"), natRoute("192.168.12.0/24", "nat-12"),
                natRoute("192.168.13.0/24", "nat-13"));
        Block block = blockStarts();
        CompletableFuture<Void> first = batch ? async(() -> manager.registerAll(
                List.of(new VpcRoutingManager.Namespace(identity(1), "helper-1")), List.of())) : register(1);
        block.entered(3);
        register(2).get(15, TimeUnit.SECONDS);
        assertFalse(first.isDone());
        assertTrue(scripts.get("helper-1").stream().noneMatch(script -> script.contains(frontend)),
                "only its guard is installed before its gateways are ready");
        block.release();
        first.get(15, TimeUnit.SECONDS);

        assertEquals(Set.of("nat-1", "nat-12", "nat-13"), Set.copyOf(started));
        assertEquals(3, started.size());
        // Its other gateways' routes leave the VPC, too, so each frontend has its own.
        assertTrue(latest(1).contains("\n" + frontend + " via 10.1.1.5 "), latest(1));
    }

    /** A VPC of three zones has a gateway in each, and a workload in one zone uses one of them. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGatewayWithoutARouteFromAWorkloadsSubnetIsNotMade(boolean batch) throws Exception {
        for (String id : List.of("nat-1", "nat-12", "nat-13")) {
            declare(1, id).setState("available");
        }
        tables.add(table(1, "private-12", natRoute("0.0.0.0/0", "nat-12")));
        manager.makeNatsAhead(ACCOUNT, REGION, "vpc-1", "public-1");

        (batch ? async(() -> manager.registerAll(
                List.of(new VpcRoutingManager.Namespace(identity(1), "helper-1")), List.of())) : register(1))
                .get(15, TimeUnit.SECONDS);
        manager.makeRoutedNats(List.of("vpc-1"));
        manager.reconcile();

        assertEquals(List.of("nat-1"), started);
        assertTrue(routedThroughNat(1), latest(1));
    }

    @Test
    void aRouteToAnotherGatewayMakesItWhileOtherVpcsAreRouted() throws Exception {
        for (String id : List.of("nat-1", "nat-12")) {
            declare(1, id).setState("available");
        }
        register(1).get(15, TimeUnit.SECONDS);
        privateRoutes(1, natRoute("0.0.0.0/0", "nat-12"));
        Block block = blockStarts();
        CompletableFuture<Void> changed = async(() -> {
            manager.makeRoutedNats(List.of("vpc-1"));
            manager.reconcile();
        });
        block.entered(1);
        register(2).get(15, TimeUnit.SECONDS);
        assertFalse(changed.isDone());
        block.release();
        changed.get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1", "nat-12"), started);
        assertTrue(latest(1).contains("\n198.51.100.0/24 via 10.12.1.5 "), latest(1));
    }

    @Test
    void onlyTheFirstNamespaceOfItsVpcWaitsForAGatewayMadeAhead() throws Exception {
        Block block = blockStarts();
        declare(1, "nat-1").setState("available");
        manager.makeNatsAhead(ACCOUNT, REGION, "vpc-1", "private-1");
        block.entered(1);
        CompletableFuture<Void> first = register(1);
        waitUntil(() -> waits(first));
        register(2).get(15, TimeUnit.SECONDS);
        assertFalse(first.isDone());
        block.release();
        first.get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1"), started);
        assertTrue(routedThroughNat(1), latest(1));
    }

    @Test
    void aNamespaceThatArrivedBeforeTheGatewayWasAvailableIsRoutedToItOnceItIs() throws Exception {
        declare(1, "nat-1");
        register(1).get(15, TimeUnit.SECONDS);
        assertFalse(routedThroughNat(1), latest(1));
        assertEquals(List.of(), started);

        declared.get("nat-1").setState("available");
        manager.makeRoutedNats(List.of("vpc-1"));
        manager.reconcile();

        assertTrue(routedThroughNat(1), latest(1));
        assertEquals(List.of("nat-1"), started);
    }

    @Test
    void theFirstNamespaceMakesAGatewayAgainThatCouldNotBeMadeAhead() throws Exception {
        CountDownLatch removed = new CountDownLatch(1);
        onAttach = gateway -> {
            throw new IllegalStateException("no such network");
        };
        onRemove = helper -> removed.countDown();
        declare(1, "nat-1").setState("available");
        manager.makeNatsAhead(ACCOUNT, REGION, "vpc-1", "private-1");
        assertTrue(removed.await(15, TimeUnit.SECONDS));
        onAttach = gateway -> { };

        register(1).get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1", "nat-1"), started);
        assertEquals(Set.of("helper-nat-1"), running);
        assertTrue(routedThroughNat(1), latest(1));
    }

    @Test
    void aVpcIsIdleBeforeItsFirstNamespaceArrivesAndAfterItsLastOneLeft() throws Exception {
        create(2).get(15, TimeUnit.SECONDS);
        CountDownLatch passing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<InternetGateway> internet = ec2.describeInternetGateways(REGION, List.of(), Map.of());
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(call -> {
            passing.countDown();
            await(release);
            return internet;
        });
        assertTrue(manager.isIdle("vpc-1"));
        CompletableFuture<Void> pass = async(manager::reconcile);
        assertTrue(passing.await(15, TimeUnit.SECONDS));
        CompletableFuture<Void> arrival = register(1);
        waitUntil(() -> !manager.isIdle("vpc-1"));

        assertFalse(arrival.isDone(), "its namespace waits for the next pass");
        assertTrue(manager.isIdle("vpc-2"), "a gateway alone uses no route");
        release.countDown();
        pass.get(15, TimeUnit.SECONDS);
        arrival.get(15, TimeUnit.SECONDS);
        assertFalse(manager.isIdle("vpc-1"));

        manager.unregister(ACCOUNT, REGION, "eni-1");
        assertTrue(manager.isIdle("vpc-1"));
    }

    @Test
    void aRestoredGatewayThatFailsFailsTheRegistrationAndNoOther() throws Exception {
        register(2).get(15, TimeUnit.SECONDS);
        String before = latest(2);
        declare(1, "nat-1").setState("available");
        IllegalStateException refused = new IllegalStateException("no such network");
        onAttach = gateway -> {
            throw refused;
        };
        assertSame(refused, failure(register(1)));

        assertEquals(before, latest(2), "the other VPC's namespace was not quarantined");
        assertEquals(Set.of(), running);
        onAttach = gateway -> { };
        register(1).get(15, TimeUnit.SECONDS);
        assertTrue(routedThroughNat(1), latest(1));
    }

    @Test
    void aPassLeavesOutAGatewayThatIsBeingDeleted() throws Exception {
        declare(1, "nat-1").setState("available");
        register(1).get(15, TimeUnit.SECONDS);
        register(2).get(15, TimeUnit.SECONDS);
        assertTrue(routedThroughNat(1), latest(1));
        String before = latest(2);

        // Its record is available until the runtime is gone.
        manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1");
        assertDoesNotThrow(manager::reconcile);
        register(3).get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1"), started);
        assertFalse(routedThroughNat(1), latest(1));
        assertEquals(before, latest(2));
    }

    @Test
    void theNextRetirementWithdrawsTheRoutesToAGatewayWhoseDeletionFailed() throws Exception {
        declare(1, "nat-1").setState("available");
        register(1).get(15, TimeUnit.SECONDS);
        assertTrue(routedThroughNat(1), latest(1));
        IllegalStateException busy = new IllegalStateException("Docker is busy");
        onRemove = helper -> {
            throw busy;
        };
        assertSame(busy, assertThrows(IllegalStateException.class,
                () -> manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1")));

        manager.unregister(ACCOUNT, REGION, "eni-unknown");

        assertFalse(routedThroughNat(1), latest(1));
    }

    @Test
    void teardownRetiresAGatewayThatWasStarting() throws Exception {
        Block block = blockStarts();
        CompletableFuture<Void> creation = create(1);
        block.entered(1);
        CompletableFuture<Void> teardown = async(manager::stopManagedContainers);
        waitUntil(() -> waits(teardown));
        assertTrue(failure(create(2)).getMessage().contains("shutting down"));
        block.release();

        creation.get(15, TimeUnit.SECONDS);
        teardown.get(15, TimeUnit.SECONDS);

        assertEquals(List.of("nat-1"), started);
        assertEquals(Set.of(), running);
    }

    @Test
    void aPassWritesItsGatewaysSideBySideEachInOneExec() throws Exception {
        for (int gateway = 1; gateway <= 4; gateway++) {
            create(gateway).get(15, TimeUnit.SECONDS);
        }
        scripts.clear();
        CountDownLatch together = new CountDownLatch(4);
        onExec = (helper, script) -> {
            if (helper.startsWith("helper-nat-")) {
                together.countDown();
                await(together);
            }
        };

        async(manager::reconcile).get(15, TimeUnit.SECONDS);

        for (int gateway = 1; gateway <= 4; gateway++) {
            assertEquals(1, natScripts(gateway).size());
            String script = natScripts(gateway).getFirst();
            assertFalse(script.startsWith(VpcRoutingCommands.natGuard()), "Its other connections must go on");
            assertTrue(script.contains("ip daddr " + frontend + " snat ip to 203.0.113." + gateway), script);
        }
    }

    @Test
    void callsThatWaitForAPassShareTheNextOne() throws Exception {
        create(1).get(15, TimeUnit.SECONDS);
        AtomicInteger passes = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        List<InternetGateway> internet = ec2.describeInternetGateways(REGION, List.of(), Map.of());
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenAnswer(call -> {
            if (passes.incrementAndGet() == 1) {
                await(release);
            }
            return internet;
        });
        CompletableFuture<Void> first = async(manager::reconcile);
        waitUntil(() -> passes.get() == 1);
        List<CompletableFuture<Void>> others = new ArrayList<>();
        for (int call = 0; call < 5; call++) {
            others.add(async(manager::reconcile));
        }
        waitUntil(() -> others.stream().allMatch(call -> callers.get(call).getState() == Thread.State.BLOCKED));
        release.countDown();
        first.get(15, TimeUnit.SECONDS);
        for (CompletableFuture<Void> other : others) {
            other.get(15, TimeUnit.SECONDS);
        }
        assertEquals(2, passes.get());

        manager.reconcile();
        assertEquals(3, passes.get(), "a later call runs its own pass");
    }

    @Test
    void aCallThatWaitedForAFailedPassRunsItsOwn() throws Exception {
        create(1).get(15, TimeUnit.SECONDS);
        AtomicInteger writes = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        onExec = (helper, script) -> {
            if (helper.equals("helper-nat-1") && writes.incrementAndGet() == 1) {
                await(release);
                throw new IllegalStateException("Docker is unavailable");
            }
        };
        CompletableFuture<Void> first = async(manager::reconcile);
        waitUntil(() -> writes.get() == 1);
        CompletableFuture<Void> second = async(manager::reconcile);
        waitUntil(() -> callers.get(second).getState() == Thread.State.BLOCKED);
        release.countDown();

        assertTrue(failure(first).getMessage().contains("Docker is unavailable"));
        second.get(15, TimeUnit.SECONDS);
        assertTrue(natScripts(1).getLast().contains("ip daddr " + frontend + " snat ip to 203.0.113.1"));
    }

    /**
     * Catches: the private subnets of a gateway whose container Floci had stopped stayed without a way out until Floci
     * started again. The new container is closed first, as {@link #everyHelperIsClosedBeforeAnyOtherScriptRunsInIt}
     * checks, and has the same addresses.
     */
    @Test
    void aGatewayWhoseContainerFlociStoppedIsMadeAgain() throws Exception {
        declare(1, "nat-1").setState("available");
        register(1).get(15, TimeUnit.SECONDS);
        assertTrue(routedThroughNat(1));
        List<String> order = new CopyOnWriteArrayList<>();
        onRemove = order::add;
        onStart = gateway -> order.add("start " + gateway);
        onAttach = helper -> {
            order.add("attach " + helper);
            scripts.remove("helper-nat-1");
        };

        List<LogRecord> records = LogCapture.capture(HelperReplacements.class, () -> {
            stopsWhatRefuses("helper-nat-1");
            waitUntil(() -> order.contains("attach nat-1") && scripts.containsKey("helper-nat-1")
                    && scripts.get("helper-nat-1").getLast().contains(" snat ip to 203.0.113.1"));
        });

        assertEquals(List.of("helper-nat-1", "start nat-1", "attach nat-1"), order);
        assertEquals(List.of("Stopped network helper helper-nat-1 of NAT gateway nat-1 at 10.1.1.5, which did not take"
                + " its rules: Status 409: it is paused. Floci makes a new one"), LogCapture.warnings(records).stream()
                .filter(line -> line.contains("NAT gateway nat-1 ")).toList());
        manager.reconcile();
        assertTrue(latest(1).contains("\n198.51.100.2 via 10.1.1.5 "), latest(1));
        assertEquals(List.of("nat-1", "nat-1"), started);
    }

    /** Catches: a gateway that is still needed but could not be made, taken for one that nobody needs. */
    @Test
    void aStoppedGatewayThatCannotBeMadeIsTriedAgain() throws Exception {
        declare(1, "nat-1").setState("available");
        register(1).get(15, TimeUnit.SECONDS);
        AtomicInteger starts = new AtomicInteger();
        onStart = gateway -> {
            if (starts.incrementAndGet() <= 2) {
                throw new IllegalStateException("no address left");
            }
        };

        stopsWhatRefuses("helper-nat-1");

        waitUntil(() -> starts.get() == 3 && running.contains("helper-nat-1"));
    }

    @Test
    void aStoppedGatewayThatIsDeletedStaysAway() throws Exception {
        manager.replacements = new HelperReplacements(List.of(Duration.ofMillis(200)), Duration.ofHours(1));
        declare(1, "nat-1").setState("available");
        register(1).get(15, TimeUnit.SECONDS);
        stopsWhatRefuses("helper-nat-1");

        manager.prepareNatDeletion(ACCOUNT, REGION, "nat-1");
        declared.remove("nat-1");
        manager.natDeleted(ACCOUNT, REGION, "nat-1");
        List<String> until = List.copyOf(started);

        Awaitility.await().pollDelay(600, TimeUnit.MILLISECONDS).until(() -> true);
        assertEquals(until, started);
        assertEquals(Set.of(), running);
    }

    /** Catches: a stop that is told of again by each pass, or for a namespace that is leaving. */
    @Test
    void theOwnerOfAStoppedNamespaceIsToldOnce() throws Exception {
        List<String> told = new CopyOnWriteArrayList<>();
        manager.onHelperStop(stop -> told.add(stop.helper() + " " + stop.interfaceId() + " " + stop.reason()));
        register(1).get(15, TimeUnit.SECONDS);
        register(2).get(15, TimeUnit.SECONDS);

        stopsWhatRefuses("helper-1");
        manager.reconcile();

        assertEquals(List.of("helper-1 eni-1 Status 409: it is paused"), told);
        verify(docker).stopContainerCmd("helper-1");
    }

    /** A pass with other routes and frontends for VPC 1, in which Floci stops a helper that takes no command. */
    private void stopsWhatRefuses(String refusing) {
        when(docker.stopContainerCmd(refusing)).thenAnswer(call -> {
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            when(stop.exec()).thenAnswer(run -> {
                if (!stopped.add(refusing)) {
                    throw new NotModifiedException("stopped already");
                }
                return null;
            });
            return stop;
        });
        int starts = started.size();
        onExec = (helper, script) -> {
            if (helper.equals(refusing) && started.size() == starts) {
                throw new ConflictException("it is paused");
            }
        };
        privateRoutes(1, natRoute("0.0.0.0/0", "nat-1"), natRoute("192.0.2.0/24", "nat-1"));
        manager.attachPublicFrontend(ACCOUNT, REGION, eni(FRONTEND + 1), "helper-" + (FRONTEND + 1));
        manager.reconcile();
        assertTrue(stopped.contains(refusing));
    }

    /** After the gateways are deleted and the given namespaces and the frontend are gone, routing holds nothing. */
    private void assertNothingIsLeft(int... namespaces) {
        for (int namespace : namespaces) {
            manager.unregister(ACCOUNT, REGION, "eni-" + namespace);
        }
        onInspect = helper -> {
            throw new NotFoundException("gone");
        };
        manager.unregister(ACCOUNT, REGION, "eni-" + FRONTEND);
        assertDoesNotThrow(manager::clear);
    }

    /** Holds every container start until {@link Block#release}. */
    private Block blockStarts() {
        Block block = new Block();
        onStart = gateway -> {
            block.count.incrementAndGet();
            await(block.released);
        };
        return block;
    }

    private static final class Block {
        private final AtomicInteger count = new AtomicInteger();
        private final CountDownLatch released = new CountDownLatch(1);

        void entered(int starts) {
            waitUntil(() -> count.get() == starts);
        }

        void release() {
            released.countDown();
        }
    }

    private NatGateway declare(int vpc, String id) {
        NatGateway gateway = new NatGateway();
        gateway.setNatGatewayId(id);
        gateway.setState("pending");
        gateway.setVpcId("vpc-" + vpc);
        gateway.setSubnetId("public-" + vpc);
        gateway.setConnectivityType("public");
        NatGatewayAddress address = new NatGatewayAddress();
        address.setPrivateIp("10." + number(id) + ".1.5");
        address.setPublicIp("203.0.113." + number(id));
        gateway.getNatGatewayAddresses().add(address);
        declared.put(id, gateway);
        return gateway;
    }

    private CompletableFuture<Void> create(int number) {
        NatGateway gateway = declared.containsKey("nat-" + number) ? declared.get("nat-" + number)
                : declare(number, "nat-" + number);
        return async(() -> manager.createNat(ACCOUNT, REGION, gateway));
    }

    private CompletableFuture<Void> register(int number) {
        return async(() -> manager.register(identity(number), "helper-" + number, List.of()));
    }

    private static SecurityGroupNftCompiler.Endpoint identity(int number) {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION,
                "vpc-" + number, "eni-" + number, "10." + number + ".0.10", "172.18.0." + number, Set.of("sg"),
                List.of(), List.of(), false, Set.of("10." + number + ".0.10"));
    }

    private CompletableFuture<Void> async(Runnable call) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        callers.put(result, Thread.ofVirtual().unstarted(() -> {
            try {
                call.run();
                result.complete(null);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
        }));
        callers.get(result).start();
        return result;
    }

    private boolean waits(CompletableFuture<Void> call) {
        return callers.get(call).getState() == Thread.State.WAITING;
    }

    private static Throwable failure(CompletableFuture<Void> call) {
        return assertThrows(ExecutionException.class, () -> call.get(15, TimeUnit.SECONDS)).getCause();
    }

    private String latest(int namespace) {
        return scripts.get("helper-" + namespace).getLast();
    }

    private boolean routedThroughNat(int vpc) {
        assertFalse(latest(vpc).contains("\n" + frontend + " via "), "The range stands for each frontend");
        return latest(vpc).contains("\n198.51.100.0/24 via 10." + vpc + ".1.5 ");
    }

    private List<String> natScripts(int gateway) {
        return scripts.get("helper-nat-" + gateway).stream().filter(script -> script.contains("floci_public_nat"))
                .toList();
    }

    private static Route natRoute(String destination, String gateway) {
        Route route = new Route(destination, null, "CreateRoute").withState("active");
        route.setNatGatewayId(gateway);
        return route;
    }

    private void privateRoutes(int vpc, Route... ways) {
        tables.removeIf(table -> ("rtb-private-" + vpc).equals(table.getRouteTableId()));
        tables.add(table(vpc, "private-" + vpc, ways));
    }

    private static RouteTable table(int vpc, String subnet, Route... ways) {
        RouteTable table = new RouteTable();
        table.setRouteTableId("rtb-" + subnet);
        table.setVpcId("vpc-" + vpc);
        List<Route> routes = new ArrayList<>(List.of(ways));
        routes.addFirst(new Route("10." + vpc + ".0.0/16", "local", "CreateRouteTable").withState("active"));
        table.setRoutes(routes);
        RouteTableAssociation association = new RouteTableAssociation();
        association.setSubnetId(subnet);
        association.setAssociationState("associated");
        table.getAssociations().add(association);
        return table;
    }

    private static NetworkInterface eni(int number) {
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-" + number);
        eni.setVpcId("vpc-" + number);
        eni.setSubnetId("private-" + number);
        eni.setPrivateIpAddress("10." + number + ".0.10");
        return eni;
    }

    private ContainerLifecycleManager.ContainerInfo start(ContainerSpec spec) {
        Matcher name = GATEWAY.matcher(spec.name());
        assertTrue(name.find(), spec.name());
        assertEquals("public", spec.networkMode());
        assertTrue(spec.init(), "a process that a script leaves behind is waited for");
        String gateway = name.group();
        started.add(gateway);
        mostStarting.accumulateAndGet(starting.incrementAndGet(), Math::max);
        try {
            onStart.accept(gateway);
        } finally {
            starting.decrementAndGet();
        }
        running.add("helper-" + gateway);
        stopped.remove("helper-" + gateway);
        beginnings.remove("helper-" + gateway);
        return new ContainerLifecycleManager.ContainerInfo("helper-" + gateway, Map.of());
    }

    private InspectContainerCmd inspect(String helper) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenAnswer(call -> {
            onInspect.accept(helper);
            if (helper.startsWith("helper-nat-") && !running.contains(helper)) {
                throw new NotFoundException(helper);
            }
            ContainerNetwork transport = mock(ContainerNetwork.class);
            when(transport.getNetworkID()).thenReturn("public");
            when(transport.getIpAddress()).thenReturn(transport(helper));
            InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
            when(response.getState().getRunning()).thenReturn(!stopped.contains(helper));
            when(response.getName()).thenReturn("/" + helper);
            when(response.getNetworkSettings().getNetworks()).thenReturn(Map.of("public", transport));
            return response;
        });
        return inspect;
    }

    /** Docker lists these containers, and of them those that carry the labels it is asked for. */
    private void dockerLists(Container... present) {
        doAnswer(call -> {
            Map<String, String> wanted = new HashMap<>();
            ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
            when(list.withLabelFilter(anyMap())).thenAnswer(filter -> {
                wanted.putAll(filter.getArgument(0));
                return list;
            });
            when(list.exec()).thenAnswer(ignored -> List.of(present).stream()
                    .filter(container -> container.getLabels().entrySet().containsAll(wanted.entrySet())).toList());
            return list;
        }).when(docker).listContainersCmd();
    }

    private static Container left(String id, String gateway, String account, String owner, String state) {
        Map<String, String> labels = new HashMap<>(
                ContainerStorageHelper.resourceIdentityLabels("vpc-nat", gateway, account, REGION));
        labels.put(ContainerStorageHelper.OWNER_LABEL, owner);
        if (state != null) {
            labels.put(ContainerStorageHelper.STATE_LABEL, state);
        }
        Container container = plain(id);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    private static Container plain(String id) {
        Container container = mock(Container.class, RETURNS_DEEP_STUBS);
        when(container.getId()).thenReturn(id);
        when(container.getNames()).thenReturn(new String[]{"/" + id});
        when(container.getLabels()).thenReturn(Map.of());
        when(container.getHostConfig().getNetworkMode()).thenReturn("public");
        return container;
    }

    private static String transport(String helper) {
        return "240.0." + (helper.startsWith("helper-nat-") ? 1 : 0) + "." + number(helper);
    }

    private void dockerHoldsThePublicNetwork() {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(inspect.exec()).thenThrow(new NotFoundException("no public network"));
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        CreateNetworkResponse created = mock(CreateNetworkResponse.class);
        when(created.getId()).thenReturn("public");
        when(create.exec()).thenAnswer(call -> {
            publicNetworks.incrementAndGet();
            return created;
        });
        when(docker.createNetworkCmd()).thenReturn(create);
        when(docker.connectToNetworkCmd()).thenAnswer(call ->
                mock(ConnectToNetworkCmd.class, RETURNS_SELF));
        when(docker.removeNetworkCmd(anyString())).thenReturn(mock(RemoveNetworkCmd.class));
    }

    private void dockerRunsEveryExec() {
        when(docker.execCreateCmd(anyString())).thenAnswer(call -> {
            String helper = call.getArgument(0);
            String id = helper + "/" + execIds.incrementAndGet();
            ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
            when(create.withCmd(any(String[].class))).thenAnswer(words -> {
                String[] command = (String[]) words.getRawArguments()[0];
                execs.put(id, command[command.length - 1]);
                if ("sh".equals(command[0]) && command.length > 3) {
                    beginnings.putIfAbsent(helper, command[2]);
                }
                return create;
            });
            ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
            when(created.getId()).thenReturn(id);
            when(create.exec()).thenReturn(created);
            return create;
        });
        when(docker.execStartCmd(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0);
            String helper = id.substring(0, id.indexOf('/'));
            ExecStartCmd start = mock(ExecStartCmd.class);
            when(start.exec(any())).thenAnswer(run -> {
                onExec.accept(helper, execs.get(id));
                scripts.computeIfAbsent(helper, ignored -> new CopyOnWriteArrayList<>()).add(execs.get(id));
                ResultCallback.Adapter<Frame> callback = run.getArgument(0);
                String address = "10." + number(helper) + (helper.startsWith("helper-nat-") ? ".1.5" : ".0.10");
                callback.onNext(new Frame(StreamType.STDOUT, """
                        [{"ifname":"eth0","addr_info":[{"local":"%s"}]},{"ifname":"eth1","addr_info":[{"local":"%s"}]}]
                        """.formatted(transport(helper), address).getBytes(StandardCharsets.UTF_8)));
                callback.onComplete();
                return callback;
            });
            return start;
        });
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        InspectExecResponse exited = mock(InspectExecResponse.class);
        when(exited.getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(exited);
        when(docker.inspectExecCmd(anyString())).thenReturn(inspect);
    }

    private static int number(String name) {
        return Integer.parseInt(name.substring(name.lastIndexOf('-') + 1));
    }

    private static void waitUntil(Callable<Boolean> condition) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(condition);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }
}
