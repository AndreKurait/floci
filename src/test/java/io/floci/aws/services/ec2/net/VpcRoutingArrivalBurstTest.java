package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ListedContainers;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.logging.LogRecord;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The route passes of namespaces that arrive in a burst or leave in a shutdown. */
class VpcRoutingArrivalBurstTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class));
    private final VpcRoutingManager manager = new VpcRoutingManager(config, ec2, vpcs, docker,
            mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), JacksonConfig.jsonMapper());
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    /** Every helper that ran its guard, and every helper whose routes were written, in order. */
    private final List<String> guarded = Collections.synchronizedList(new ArrayList<>());
    private final List<String> routed = Collections.synchronizedList(new ArrayList<>());
    private final List<Thread> arrivalThreads = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Boolean> guards = new ConcurrentHashMap<>();
    private final AtomicInteger execs = new AtomicInteger();
    /** The last script each helper was given. */
    private final Map<String, String> scripts = new ConcurrentHashMap<>();
    private final RouteTable table = new RouteTable();
    private volatile BiConsumer<String, Boolean> beforeExec = (helper, guard) -> { };

    @BeforeEach
    void oneVpcWithoutAWayOut() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(8);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(vpcs.enabled()).thenReturn(true);
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, "vpc")).thenReturn(Optional.of("10.0.0.0/16"));
        table.setRouteTableId("rtb");
        table.setVpcId("vpc");
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        main.setAssociationState("associated");
        table.getAssociations().add(main);
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(List.of(table));
        when(ec2.describeNatGateways(REGION, List.of(), Map.of())).thenReturn(List.of());
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of());
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of());
        when(ec2.describeNetworkInterfaces(eq(ACCOUNT), eq(REGION), anyList(), anyMap())).thenAnswer(call -> {
            NetworkInterface eni = new NetworkInterface();
            eni.setVpcId("vpc");
            eni.setSubnetId("subnet");
            eni.setPrivateIpAddress("10.0.0.1" + call.<List<String>>getArgument(2).getFirst().substring("eni-".length()));
            return new NetworkInterfaceListResult(List.of(eni), null);
        });
        // Stubbed once, before any thread runs: a mock must not be stubbed while another thread calls it.
        when(docker.execCreateCmd(anyString())).thenAnswer(call -> create(call.getArgument(0)));
        when(docker.execStartCmd(anyString())).thenAnswer(call -> start(call.getArgument(0)));
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        InspectExecResponse exited = mock(InspectExecResponse.class);
        when(exited.getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(exited);
        when(docker.inspectExecCmd(anyString())).thenReturn(inspect);
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void namespacesThatArriveDuringAPassAreAllRoutedByTheNextOne() throws Exception {
        int burst = 6;
        CountDownLatch firstPass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch together = new CountDownLatch(burst);
        AtomicInteger waves = new AtomicInteger();
        beforeExec = (helper, guard) -> {
            if (guard) {
                return;
            }
            if (helper.equals("helper-0")) {
                firstPass.countDown();
                await(release);
            } else {
                // Only one pass that writes the whole burst lets every write get past here.
                together.countDown();
                await(together);
                waves.incrementAndGet();
            }
        };
        CompletableFuture<Void> first = register(0);
        assertTrue(firstPass.await(15, TimeUnit.SECONDS));
        List<CompletableFuture<Void>> others = new ArrayList<>();
        for (int index = 1; index <= burst; index++) {
            others.add(register(index));
        }
        // The guards of the burst finish while the first pass still holds the routing monitor.
        waitUntil(() -> guarded.size() == burst + 1);
        assertEquals(List.of(), routed);
        assertTrue(others.stream().noneMatch(CompletableFuture::isDone), "no registration returns before its routes");
        waitUntil(() -> waiting() == burst);
        release.countDown();

        first.get(15, TimeUnit.SECONDS);
        for (CompletableFuture<Void> other : others) {
            other.get(15, TimeUnit.SECONDS);
        }
        assertEquals(burst, waves.get());
        assertEquals(burst + 1, routed.size(), "each namespace's routes are written once: " + routed);
    }

    @Test
    void namespacesThatStartTogetherAreGuardedSideBySideAndRoutedInOnePass() throws Exception {
        CountDownLatch guarding = new CountDownLatch(3);
        CountDownLatch routing = new CountDownLatch(3);
        beforeExec = (helper, guard) -> {
            // Each wave gets past here only when all three run at once.
            CountDownLatch wave = guard ? guarding : routing;
            assertTrue(guard || guarded.size() == 3, "no routes before every guard");
            wave.countDown();
            await(wave);
        };

        CompletableFuture.runAsync(() -> manager.registerAll(List.of(namespace(1), namespace(2), namespace(3)),
                List.of()), threads).get(15, TimeUnit.SECONDS);

        assertEquals(Set.of("helper-1", "helper-2", "helper-3"), Set.copyOf(routed));
        assertEquals(3, routed.size());
        verify(ec2, times(1)).describeRouteTables(REGION, List.of(), Map.of());
    }

    @Test
    void batchesThatArriveDuringAPassAreAllRoutedByTheNextOne() throws Exception {
        CountDownLatch firstPass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch together = new CountDownLatch(6);
        beforeExec = (helper, guard) -> {
            if (guard) {
                return;
            }
            if (helper.equals("helper-0")) {
                firstPass.countDown();
                await(release);
            } else {
                // Only one pass that writes both batches lets every write get past here.
                together.countDown();
                await(together);
            }
        };
        CompletableFuture<Void> first = register(0);
        assertTrue(firstPass.await(15, TimeUnit.SECONDS));
        List<CompletableFuture<Void>> batches = List.of(registerAll(1, 2, 3), registerAll(4, 5, 6));
        waitUntil(() -> waiting() == 2);
        assertEquals(List.of(), routed);
        release.countDown();

        first.get(15, TimeUnit.SECONDS);
        for (CompletableFuture<Void> batch : batches) {
            batch.get(15, TimeUnit.SECONDS);
        }
        assertEquals(7, routed.size(), "each namespace's routes are written once: " + routed);
    }

    @Test
    void theTimeABatchWaitsIsToldFromTheTimeItsRoutesTake() {
        beforeExec = (helper, guard) -> {
            if (!guard && helper.equals("helper-1")) {
                pause();
            }
        };
        StartTimes times = new StartTimes();
        Thread start = new Thread(() -> times.during(() -> {
            manager.registerAll(List.of(namespace(1), namespace(2)), List.of());
            return null;
        }));
        synchronized (manager) {
            start.start();
            waitUntil(() -> start.getState() == Thread.State.BLOCKED);
            pause();
        }
        assertDoesNotThrow(() -> start.join());

        String summary = times.summary(TimeUnit.SECONDS.toNanos(60));
        Matcher found = Pattern.compile("waiting (\\S+) s, policies 0.0 s, routes (\\S+) s").matcher(summary);
        assertTrue(found.find(), summary);
        assertTrue(Double.parseDouble(found.group(1)) >= 0.3, "waited for the monitor: " + summary);
        assertTrue(Double.parseDouble(found.group(2)) >= 0.3, "wrote its routes: " + summary);
    }

    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void oneNamespaceThatCannotBeGuardedLeavesNoneOfItsBatchRouted() throws Exception {
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-2")) {
                throw new IllegalStateException("Docker is unavailable");
            }
        };

        assertThrows(IllegalStateException.class,
                () -> manager.registerAll(List.of(namespace(1), namespace(2), namespace(3)), List.of()));
        register(4).get(15, TimeUnit.SECONDS);

        assertEquals(List.of("helper-4"), routed);
    }

    @Test
    void anotherNamespacesFailureLeavesAnArrivalToRouteItself() throws Exception {
        AtomicInteger failures = new AtomicInteger();
        beforeExec = (helper, guard) -> {
            if (!guard && helper.equals("helper-0") && failures.getAndIncrement() == 0) {
                throw new IllegalStateException("Docker is unavailable");
            }
        };
        assertTrue(assertThrows(ExecutionException.class, () -> register(0).get(15, TimeUnit.SECONDS))
                .getCause().getMessage().contains("Docker is unavailable"));

        register(1).get(15, TimeUnit.SECONDS);

        assertTrue(routed.contains("helper-1"));
    }

    @Test
    void nothingArrivesOnceRoutingShutsDown() {
        manager.beginTeardown();

        ExecutionException refused = assertThrows(ExecutionException.class, () -> register(0).get(15, TimeUnit.SECONDS));

        assertTrue(refused.getCause().getMessage().contains("shutting down"), refused.getCause().getMessage());
        assertEquals(List.of(), guarded);
    }

    @Test
    void publicInstanceAddressesAreReadWithoutWaitingForAPass() throws Exception {
        CountDownLatch pass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeExec = (helper, guard) -> {
            if (!guard) {
                pass.countDown();
                await(release);
            }
        };
        CompletableFuture<Void> registration = register(0);
        assertTrue(pass.await(15, TimeUnit.SECONDS));
        try {
            assertEquals(Set.of(), CompletableFuture.supplyAsync(manager::publicInstanceAddresses, threads)
                    .get(2, TimeUnit.SECONDS));
            assertFalse(registration.isDone());
        } finally {
            release.countDown();
        }
        registration.get(15, TimeUnit.SECONDS);
    }

    @Test
    void theShutdownEndsARetirementsPassAtItsNextHelperAndStartsNoOther() throws Exception {
        registerOneByOne(4);
        changeEveryNamespacesRoutes();
        CountDownLatch pass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeExec = (helper, guard) -> {
            pass.countDown();
            await(release);
        };
        CompletableFuture<Void> retirement =
                CompletableFuture.runAsync(() -> manager.prepareNamespaceRemoval("helper-0"), threads);
        assertTrue(pass.await(15, TimeUnit.SECONDS));

        manager.beginShutdown();
        release.countDown();
        retirement.get(15, TimeUnit.SECONDS);

        assertEquals(List.of("helper-1"), written(4), "neither routes nor a quarantine for the others");
        manager.unregister(ACCOUNT, REGION, "eni-0");
        manager.prepareNamespaceRemoval("helper-1");
        manager.unregister(ACCOUNT, REGION, "eni-1");
        assertEquals(List.of("helper-1"), written(4));
    }

    /** An instance can be terminated while its launch waits for its routes. */
    @Test
    void aNamespaceThatIsWithdrawnWhileItArrivesIsWrittenToByNoPass() throws Exception {
        registerOneByOne(1);
        CompletableFuture<Void> arrival;
        synchronized (manager) {
            arrival = register(1);
            waitUntil(() -> waiting() == 1);
            assertTrue(manager.prepareNamespaceRemoval("helper-1"));
        }
        arrival.get(15, TimeUnit.SECONDS);
        manager.reconcile();

        assertEquals(List.of("helper-0"), routed);
        manager.unregister(ACCOUNT, REGION, "eni-1");
    }

    @Test
    void onlyANamespaceThatIsRoutedHereCanBeWithdrawn() throws Exception {
        registerOneByOne(1);
        assertTrue(manager.prepareNamespaceRemoval("helper-0"));
        assertFalse(manager.prepareNamespaceRemoval("helper-1"), "it may still arrive");
        when(config.network().vpcRouting().enabled()).thenReturn(false);
        assertTrue(manager.prepareNamespaceRemoval("helper-1"), "without routing nothing arrives");
    }

    // Catches: a policy change taken as made by the pass it waited for, which the shutdown ended.
    @Test
    void aPolicyChangeThatWaitedForAPassTheShutdownEndsStillReachesEveryNamespace() throws Exception {
        registerOneByOne(4);
        changeEveryNamespacesRoutes();
        CountDownLatch pass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeExec = (helper, guard) -> {
            pass.countDown();
            await(release);
        };
        CompletableFuture<Void> retirement =
                CompletableFuture.runAsync(() -> manager.prepareNamespaceRemoval("helper-0"), threads);
        assertTrue(pass.await(15, TimeUnit.SECONDS));
        Thread change = Thread.startVirtualThread(manager::reconcile);
        waitUntil(() -> change.getState() == Thread.State.BLOCKED);

        manager.beginShutdown();
        release.countDown();
        retirement.get(15, TimeUnit.SECONDS);
        assertTrue(change.join(Duration.ofSeconds(15)));

        assertEquals(List.of("helper-1", "helper-2", "helper-3"), written(4), "the first had it when the pass ended");
    }

    // Catches: a namespace that may hold half of its new policy being left open, as the others need no quarantine.
    @Test
    void aWriteThatFailsInTheShutdownClosesItsOwnNamespaceOnly() throws Exception {
        registerOneByOne(4);
        changeEveryNamespacesRoutes();
        AtomicInteger writes = new AtomicInteger();
        beforeExec = (helper, guard) -> {
            if (writes.getAndIncrement() == 0) {
                manager.beginShutdown();
                throw new IllegalStateException("Docker is unavailable");
            }
        };

        manager.prepareNamespaceRemoval("helper-0");

        assertEquals(List.of("helper-1"), written(4));
        assertEquals(VpcRoutingCommands.endpointGuard(), scripts.get("helper-1"));
    }

    @Test
    void aPolicyChangeStillReachesEveryNamespaceInTheShutdown() throws Exception {
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        manager.beginShutdown();

        manager.reconcile();

        assertEquals(List.of("helper-0", "helper-1", "helper-2"), written(3));
    }

    @Test
    void aNamespaceTheShutdownOvertakesStaysClosedAndALaterOneIsRefused() throws Exception {
        registerOneByOne(1);
        beforeExec = (helper, guard) -> manager.beginShutdown();

        ExecutionException overtaken =
                assertThrows(ExecutionException.class, () -> register(1).get(15, TimeUnit.SECONDS));
        ExecutionException late = assertThrows(ExecutionException.class, () -> register(2).get(15, TimeUnit.SECONDS));

        assertTrue(overtaken.getCause().getMessage().contains("shutting down"), overtaken.getCause().getMessage());
        assertTrue(late.getCause().getMessage().contains("shutting down"), late.getCause().getMessage());
        assertEquals(List.of("helper-0", "helper-1"), guarded);
        assertEquals(List.of("helper-0"), routed);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBatchTheShutdownOvertakesIsRefusedAsALaterOneIs(boolean guarding) throws Exception {
        registerOneByOne(1);
        beforeExec = (helper, guard) -> {
            if (guard == guarding) {
                manager.beginShutdown();
            }
        };

        IllegalStateException overtaken = assertThrows(IllegalStateException.class,
                () -> manager.registerAll(List.of(namespace(1), namespace(2)), List.of()));
        IllegalStateException late = assertThrows(IllegalStateException.class,
                () -> manager.registerAll(List.of(namespace(3), namespace(4)), List.of()));

        assertTrue(overtaken.getMessage().contains("shutting down"), overtaken.getMessage());
        assertTrue(late.getMessage().contains("shutting down"), late.getMessage());
        assertEquals(List.of("helper-0", "helper-1", "helper-2"), guarded);
        assertEquals(guarding ? List.of() : List.of("helper-1"), written(1));
    }

    // Catches: every other namespace losing its network because Docker still lists a dead helper as running.
    @Test
    void aDeadHelperThatDockerStillListsAsRunningClosesNoOtherNamespace() throws Exception {
        registerOneByOne(4);
        changeEveryNamespacesRoutes();
        Set<String> stopped = dockerListsAsRunningUntilItStopsThem();
        List<String> closed = Collections.synchronizedList(new ArrayList<>());
        // The second one dies when the pass runs again without the first.
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-1") || helper.equals("helper-3") && stopped.contains("helper-1")) {
                throw new ConflictException("container " + helper + " is not running");
            }
            if (scripts.get(helper).equals(VpcRoutingCommands.endpointGuard())) {
                closed.add(helper);
            }
        };

        manager.reconcile();

        assertEquals(Set.of("helper-1", "helper-3"), stopped, "only the dead ones are stopped, and Docker says so");
        assertEquals(List.of(), closed, "namespaces closed because another one was stopping");
        assertTrue(scripts.get("helper-0").contains("10.9.0.0/16"), "helper-0 has its new route");
        assertTrue(scripts.get("helper-2").contains("10.9.0.0/16"), "helper-2 has its new route");
    }

    // Catches: old routes that stay, or a workload that is stopped, because a helper that lives refuses its routes.
    @Test
    void aRunningHelperThatTakesNoRoutesClosesEveryNamespaceAtOnce() throws Exception {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        Set<String> stopped = dockerListsAsRunningUntilItStopsThem();
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-1") && scripts.get(helper).contains("10.9.0.0/16")) {
                throw new ConflictException("the routes are refused");
            }
        };

        assertThrows(ConflictException.class, manager::reconcile);

        assertEquals(Set.of(), stopped);
        for (int index = 0; index < 3; index++) {
            assertEquals(VpcRoutingCommands.endpointGuard(), scripts.get("helper-" + index), "helper-" + index);
        }
    }

    // Catches: a helper that lives, taken for dead because one command found no answer.
    @Test
    void aHelperThatOnlySeemsDeadClosesEveryNamespace() throws Exception {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        Set<String> stopped = dockerListsAsRunningUntilItStopsThem();
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-1") && !scripts.get(helper).equals(VpcRoutingCommands.endpointGuard())) {
                throw new ConflictException("no answer");
            }
        };

        assertThrows(ConflictException.class, manager::reconcile);

        assertEquals(Set.of(), stopped);
        for (int index = 0; index < 3; index++) {
            assertEquals(VpcRoutingCommands.endpointGuard(), scripts.get("helper-" + index), "helper-" + index);
        }
    }

    // Catches: a pass that goes on without a helper that may still have its old routes.
    @Test
    void aDeadHelperWhoseStopIsNotConfirmedClosesEveryNamespace() throws Exception {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        dockerListsAsRunningUntilItStopsThem();
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(docker.stopContainerCmd("helper-1")).thenReturn(stop);
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-1")) {
                throw new ConflictException("container helper-1 is not running");
            }
        };

        assertThrows(ConflictException.class, manager::reconcile);

        assertEquals(VpcRoutingCommands.endpointGuard(), scripts.get("helper-0"));
        assertEquals(VpcRoutingCommands.endpointGuard(), scripts.get("helper-2"));
    }

    // Catches: an error in the log for a helper that ended just before its stop, which Docker answers with 304.
    @Test
    void aDeadHelperThatDockerSeesEndJustBeforeItsStopIsNoError() throws Exception {
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        Set<String> stopped = dockerListsAsRunningUntilItStopsThem();
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(stop.exec()).thenAnswer(call -> {
            stopped.add("helper-1");
            throw new NotModifiedException("already stopped");
        });
        when(docker.stopContainerCmd("helper-1")).thenReturn(stop);
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-1")) {
                throw new ConflictException("container helper-1 is not running");
            }
        };

        List<LogRecord> records = LogCapture.captureFromThisThread(VpcRoutingManager.class, manager::reconcile);

        assertEquals(List.of(), records.stream().map(LogCapture::formatted)
                .filter(line -> line.contains("Could not quarantine") || line.contains("Closing ")).toList());
        assertTrue(scripts.get("helper-0").contains("10.9.0.0/16"), "helper-0 has its new route");
        assertTrue(scripts.get("helper-2").contains("10.9.0.0/16"), "helper-2 has its new route");
    }

    // Catches: a helper that lives, stopped because the shutdown made its commands fail.
    @Test
    void aShutdownThatBeginsAfterTheFailureStopsNoHelper() throws Exception {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        Set<String> stopped = dockerListsAsRunningUntilItStopsThem();
        AtomicInteger closings = new AtomicInteger();
        beforeExec = (helper, guard) -> {
            if (helper.equals("helper-1") && closings.get() == 0) {
                if (scripts.get(helper).equals(VpcRoutingCommands.endpointGuard())) {
                    closings.incrementAndGet();
                    manager.beginShutdown();
                }
                throw new ConflictException("the shutdown broke it off");
            }
        };

        assertThrows(ConflictException.class, manager::reconcile);

        assertEquals(1, closings.get());
        assertEquals(Set.of(), stopped);
    }

    /** The helpers it stopped. */
    private Set<String> dockerListsAsRunningUntilItStopsThem() {
        Set<String> stopped = ConcurrentHashMap.newKeySet();
        for (int index = 0; index < 4; index++) {
            String helper = "helper-" + index;
            InspectContainerCmd inspect = inspecting(() -> !stopped.contains(helper));
            when(docker.inspectContainerCmd(helper)).thenReturn(inspect);
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            when(stop.exec()).thenAnswer(call -> {
                stopped.add(helper);
                return null;
            });
            when(docker.stopContainerCmd(helper)).thenReturn(stop);
        }
        return stopped;
    }

    private static InspectContainerCmd inspecting(BooleanSupplier running) {
        InspectContainerResponse container = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(container.getState().getRunning()).thenAnswer(call -> running.getAsBoolean());
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(container);
        return inspect;
    }

    // Catches: one failure and stack trace per namespace, when Docker answers for none of them.
    @Test
    void namespacesThatCannotBeQuarantinedAreNamedInOneError() throws Exception {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        registerOneByOne(3);
        changeEveryNamespacesRoutes();
        beforeExec = (helper, guard) -> {
            throw new IllegalStateException("Docker is unavailable");
        };
        when(docker.stopContainerCmd(anyString())).thenThrow(new IllegalStateException("Docker is unavailable"));

        List<LogRecord> records = LogCapture.captureFromThisThread(VpcRoutingManager.class, () ->
                assertEquals(0, assertThrows(IllegalStateException.class, manager::reconcile).getSuppressed().length));

        List<LogRecord> errors = records.stream()
                .filter(record -> LogCapture.formatted(record).contains("Could not quarantine")).toList();
        assertEquals(1, errors.size(), () -> records.stream().map(LogCapture::formatted).toList().toString());
        assertTrue(LogCapture.formatted(errors.getFirst()).contains("3 VPC namespace(s): helper-0, helper-1, helper-2"),
                LogCapture.formatted(errors.getFirst()));
        assertEquals(0, errors.getFirst().getThrown().getSuppressed().length);
    }

    /** Registers this many namespaces, whose routes later passes then write one at a time. */
    private void registerOneByOne(int count) throws Exception {
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(1);
        for (int index = 0; index < count; index++) {
            register(index).get(15, TimeUnit.SECONDS);
        }
        assertEquals(count, routed.size());
    }

    private void changeEveryNamespacesRoutes() {
        Route route = new Route();
        route.setDestinationCidrBlock("10.9.0.0/16");
        route.setGatewayId("local");
        route.setState("active");
        table.getRoutes().add(route);
    }

    /** The helpers that ran a script other than an arrival's guard after the first {@code count} did. */
    private List<String> written(int count) {
        return List.copyOf(routed.subList(count, routed.size()));
    }

    /** Registrations blocked on the routing monitor. */
    private long waiting() {
        return arrivalThreads.stream().filter(thread -> thread.getState() == Thread.State.BLOCKED).count();
    }

    private CompletableFuture<Void> register(int index) {
        SecurityGroupNftCompiler.Endpoint identity = namespace(index).identity();
        return CompletableFuture.runAsync(() -> {
            arrivalThreads.add(Thread.currentThread());
            manager.register(identity, "helper-" + index, List.of());
        }, threads);
    }

    private CompletableFuture<Void> registerAll(int... indexes) {
        List<VpcRoutingManager.Namespace> batch = Arrays.stream(indexes)
                .mapToObj(VpcRoutingArrivalBurstTest::namespace).toList();
        return CompletableFuture.runAsync(() -> {
            arrivalThreads.add(Thread.currentThread());
            manager.registerAll(batch, List.of());
        }, threads);
    }

    private static VpcRoutingManager.Namespace namespace(int index) {
        return new VpcRoutingManager.Namespace(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc",
                "eni-" + index, "10.0.0.1" + index, "172.18.0.1" + index, Set.of("sg"), List.of(), List.of(), false,
                Set.of("10.0.0.1" + index)), "helper-" + index);
    }

    private ExecCreateCmd create(String helper) {
        String id = helper + "/" + execs.incrementAndGet();
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        when(create.withCmd(any(String[].class))).thenAnswer(call -> {
            Object last = call.getArguments()[call.getArguments().length - 1];
            String script = last instanceof String[] words ? words[words.length - 1] : (String) last;
            guards.put(id, script.endsWith("ip -j -4 address"));
            scripts.put(helper, script);
            return create;
        });
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn(id);
        when(create.exec()).thenReturn(created);
        return create;
    }

    private ExecStartCmd start(String id) {
        String helper = id.substring(0, id.indexOf('/'));
        ExecStartCmd start = mock(ExecStartCmd.class);
        when(start.exec(any())).thenAnswer(call -> {
            boolean guard = guards.get(id);
            beforeExec.accept(helper, guard);
            (guard ? guarded : routed).add(helper);
            ResultCallback.Adapter<Frame> callback = call.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT, ("[{\"ifname\":\"eth1\",\"addr_info\":[{\"local\":\"10.0.0.1"
                    + helper.substring("helper-".length()) + "\"}]}]").getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
        return start;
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
