package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.HelperReplacements;
import io.floci.aws.services.ec2.net.InterfaceLaunches;
import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager.StoppedHelper;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.testutil.LogCapture;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A load balancer's zones, and an endpoint's interfaces, connect and leave as one batch. */
class ElbV2ZoneBatchTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String BALANCER =
            "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/api/123";
    private static final String SECOND = BALANCER + "4";
    private static final List<String> ZONES = List.of("a", "b", "c");
    private static final Duration REPLACEMENT_PAUSE = Duration.ofMillis(300);

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final VpcNetworkManager networks = mock(VpcNetworkManager.class);
    private final VpcRoutingManager routing = mock(VpcRoutingManager.class);
    private final LoadBalancerProxySources sources = new LoadBalancerProxySources();
    private final ElbV2FrontendManager frontends = new ElbV2FrontendManager(config, lifecycle, routing, sources);
    private final HelperReplacements replacements =
            new HelperReplacements(Collections.nCopies(3, REPLACEMENT_PAUSE), Duration.ofHours(1));
    private final ElbV2VpcNetworkManager manager =
            new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks, frontends, replacements);

    /** Called with the step a zone takes and the zone, before the step has its effect. */
    private volatile BiConsumer<String, String> onStep = (step, zone) -> { };
    /** Each step a zone took, and "protected" once the batch holds its policies and routes. */
    private final List<String> steps = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, List<String>> commands = new ConcurrentHashMap<>();
    private final AtomicInteger execs = new AtomicInteger();
    private Predicate<StoppedHelper> onHelperStop;
    /** Helpers that Floci stopped: Docker runs no command in them, and routing publishes nothing of them. */
    private final Set<String> halted = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<Integer>> published = new ConcurrentHashMap<>();
    /** What a new network process waits for before anything of it is made. */
    private volatile CountDownLatch replacing = new CountDownLatch(0);

    @BeforeEach
    void nativeNetworks() {
        ArgumentCaptor<Predicate<StoppedHelper>> owner = ArgumentCaptor.captor();
        verify(firewall).onHelperStop(owner.capture());
        onHelperStop = owner.getValue();
        when(firewall.enabled()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        when(routing.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("this-run"));
        // Asked from several threads, which cannot have the mock make up an answer at the same time.
        when(config.storage().persistentPath()).thenReturn(null);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        // A start asks this from its threads only, and a deep stub cannot make up an answer in two threads at once.
        when(config.services().elbv2().mock()).thenReturn(false);
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenAnswer(call -> eni(call.<String>getArgument(1).substring("subnet-".length())));
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-node");
        when(ec2.describeSecurityGroups(REGION, List.of("sg-node"), List.of(), Map.of())).thenReturn(List.of(group));
        Answer<SecurityGroupFirewallManager.Namespace> created = call -> {
            String zone = last(call.getArgument(1));
            step("create", zone);
            halted.remove("helper-" + zone);
            published.remove("helper-" + zone);
            return new SecurityGroupFirewallManager.Namespace("helper-" + zone, transport(zone), null, null);
        };
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenAnswer(created);
        when(firewall.createNamespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap(), anyMap()))
                .thenAnswer(created);
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> {
                    step("attach", last(call.getArgument(4)));
                    return Optional.of("vpc-network");
                });
        when(routing.attachPublicFrontend(anyString(), anyString(), any(), anyString())).thenAnswer(call -> {
            step("public", last(call.getArgument(3)));
            return "198.51.100.1";
        });
        when(routing.publicFrontendTransport(anyString(), anyString(), anyString()))
                .thenAnswer(call -> Optional.of("240.0.0.1" + ZONES.indexOf(last(call.getArgument(2)))));
        doAnswer(call -> {
            for (SecurityGroupFirewallManager.Protection member : call.<List<SecurityGroupFirewallManager.Protection>>getArgument(0)) {
                step("protect", last(member.helperId()));
            }
            steps.add("protected");
            return null;
        }).when(firewall).registerAll(anyList());
        doAnswer(call -> {
            for (VpcRoutingManager.FrontendListeners member : call.<List<VpcRoutingManager.FrontendListeners>>getArgument(0)) {
                if (halted.contains(member.helper())
                        && !member.ports().equals(published.getOrDefault(member.helper(), Set.of()))) {
                    throw new IllegalStateException("Public listeners have no matching protected frontend");
                }
                step("publish", last(member.helper()));
                published.put(member.helper(), member.ports());
            }
            return null;
        }).when(routing).publishFrontendListeners(anyList());
        DockerClient docker = docker();
        when(lifecycle.getDockerClient()).thenReturn(docker);
    }

    @Test
    void theZonesTakeEachStepTogetherAndNothingRunsInOneBeforeAllAreProtected() {
        togetherIn(Set.of("create", "attach", "public", "sockd"), 3);
        LoadBalancer balancer = balancer();

        List<String> lines = LogCapture.formattedFromThisThread(StartTimes.class,
                () -> manager.reconcile(balancer, () -> { }));

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("Started 3 network interfaces of " + BALANCER + " in "), lines.getFirst());
        int protectedAt = steps.indexOf("protected");
        assertEquals(protectedAt, steps.lastIndexOf("protected"), "the zones share one registration");
        for (int index = 0; index < protectedAt; index++) {
            assertTrue(Set.of("create", "attach", "public", "protect").contains(steps.get(index).split(" ")[0]),
                    steps.get(index) + " ran before the security groups' rules were in place");
        }
        assertEquals(List.of("protect a", "protect b", "protect c"), steps.subList(protectedAt - 3, protectedAt));
        verify(firewall, never()).register(any(), anyString(), anyMap());
        verify(firewall, never()).unregister(anyString());
        assertEquals(List.of(transport("a"), transport("b"), transport("c")),
                ZONES.stream().map(zone -> manager.backendProxy(BALANCER).host()).toList(), "the zones keep their order");
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "attach", "public", "protect", "sockd", "publish"})
    void aZoneThatFailsLeavesNothingOfTheOthers(String failing) {
        LoadBalancer balancer = balancer();
        AtomicBoolean failed = new AtomicBoolean();
        onStep = (step, zone) -> {
            if (step.equals(failing) && zone.equals("b") && failed.compareAndSet(false, true)) {
                throw new IllegalStateException(step + " failed");
            }
        };

        assertEquals(failing + " failed", assertThrows(IllegalStateException.class,
                () -> manager.reconcile(balancer, () -> { })).getMessage());

        Set<String> started = new TreeSet<>(ZONES);
        if (failing.equals("create")) {
            started.remove("b");
        }
        verify(firewall).unregisterAll(any());
        for (String zone : ZONES) {
            verify(lifecycle, started.contains(zone) ? times(1) : never()).removeIfExistsStrict("helper-" + zone);
            verify(routing, started.contains(zone) ? times(1) : never()).unregister(ACCOUNT, REGION, "eni-" + zone);
        }
        assertTrue(frontends.addresses(balancer, null).isEmpty());
        assertThrows(IllegalStateException.class, () -> manager.backendProxy(BALANCER));
        assertEquals(List.of("eni-a", "eni-b", "eni-c"), balancer.getBackendNetworkInterfaceIds(),
                "every interface stays recorded for the delete that cleans up");

        onStep = (step, zone) -> { };
        when(ec2.describeNetworkInterfaces(anyString(), anyList(), anyMap())).thenAnswer(call -> new NetworkInterfaceListResult(
                List.of(eni(last(call.<List<String>>getArgument(1).getFirst()))), null));
        manager.reconcile(balancer, () -> { });
        assertEquals(transport("a"), manager.backendProxy(BALANCER).host(), "a retry finds no leftover in its way");
    }

    @Test
    void aBatchThatCannotBeWithdrawnTogetherIsWithdrawnZoneByZone() {
        LoadBalancer balancer = balancer();
        onStep = (step, zone) -> {
            if (step.equals("sockd") && zone.equals("c")) {
                throw new IllegalStateException("no proxy");
            }
        };
        doThrow(new IllegalStateException("batch refresh failed")).when(firewall).unregisterAll(any());
        doThrow(new IllegalStateException("still in use")).when(firewall).unregister("eni-b");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.reconcile(balancer, () -> { }));

        assertEquals("no proxy", failure.getMessage());
        assertEquals(List.of("still in use"), Arrays.stream(failure.getSuppressed()).map(Throwable::getMessage).toList());
        verify(lifecycle).removeIfExistsStrict("helper-a");
        verify(lifecycle, never()).removeIfExistsStrict("helper-b");
        verify(lifecycle).removeIfExistsStrict("helper-c");
    }

    @Test
    void aReleaseWithdrawsAllZonesOnceBeforeItDeletesTheirInterfaces() {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        List<List<String>> persisted = new ArrayList<>();

        manager.release(balancer, () -> persisted.add(List.copyOf(balancer.getBackendNetworkInterfaceIds())));

        InOrder ordered = inOrder(firewall, ec2);
        ordered.verify(firewall).unregisterForGood(List.of("eni-a", "eni-b", "eni-c"));
        for (String zone : ZONES) {
            ordered.verify(ec2).releaseNetworkInterfaceFromService(REGION, "eni-" + zone);
            ordered.verify(ec2).deleteNetworkInterface(REGION, "eni-" + zone);
        }
        verify(firewall, never()).unregister(anyString());
        assertEquals(List.of(List.of("eni-b", "eni-c"), List.of("eni-c"), List.of()), persisted);
        assertTrue(frontends.addresses(balancer, null).isEmpty());
    }

    /** Each call can wait for a pass over the routes of every namespace, one after another where the calls are. */
    @Test
    void aReleaseGivesUpTheRoutesOfAllZonesInOneCallAndBeforeAnInterfaceIsFree() {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });

        manager.release(balancer, () -> { });

        InOrder ordered = inOrder(firewall, routing, ec2);
        ordered.verify(firewall).unregisterForGood(List.of("eni-a", "eni-b", "eni-c"));
        ordered.verify(routing).unregisterRestForGood(ACCOUNT, REGION, List.of("eni-a", "eni-b", "eni-c"));
        ordered.verify(ec2).releaseNetworkInterfaceFromService(REGION, "eni-a");
        verify(routing, never()).unregister(anyString(), anyString(), anyString());
    }

    @Test
    void aReleaseOfASingleInterfaceGivesUpOnlyWhatIsLeftOfItsRoutes() {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        balancer.getBackendNetworkInterfaceIds().removeAll(List.of("eni-b", "eni-c"));

        manager.release(balancer, () -> { });

        verify(firewall).unregisterForGood(List.of("eni-a"));
        verify(routing).unregisterRestForGood(ACCOUNT, REGION, List.of("eni-a"));
        verify(routing, never()).unregister(anyString(), anyString(), anyString());
        assertEquals(List.of(), balancer.getBackendNetworkInterfaceIds());
    }

    @Test
    void aReleaseWaitsForNoMoreThanTheZoneInWhichAListenerIsJustClosing() throws Exception {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        steps.clear();
        CompletableFuture<String> closing = new CompletableFuture<>();
        CountDownLatch proceed = new CountDownLatch(1);
        onStep = (step, zone) -> {
            if (step.equals("publish") && closing.complete(zone)) {
                await(proceed);
            }
        };
        manager.forgetFrontend("listener");
        CompletableFuture<Void> listener = CompletableFuture.runAsync(
                () -> manager.withdrawFrontend("listener", this), Thread::startVirtualThread);
        String first = "publish " + closing.get(10, TimeUnit.SECONDS);
        Thread release = Thread.ofPlatform().start(() -> manager.release(balancer, () -> { }));
        for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                release.getState() != Thread.State.BLOCKED && System.nanoTime() < until; ) {
            Thread.sleep(5);
        }
        assertEquals(Thread.State.BLOCKED, release.getState(), "the release waits for the listener's turn");

        proceed.countDown();
        listener.get(10, TimeUnit.SECONDS);
        release.join(TimeUnit.SECONDS.toMillis(10));

        assertEquals(List.of(first, "publish a", "publish b", "publish c"),
                steps.stream().filter(step -> step.startsWith("publish")).toList(),
                "the zone that was closing, and then all of them once");
        assertEquals(List.of(), balancer.getBackendNetworkInterfaceIds());
    }

    @Test
    void aReleaseDuringTheConnectionLeavesNothingBehind() throws Exception {
        LoadBalancer balancer = balancer();
        CountDownLatch attaching = new CountDownLatch(3);
        CountDownLatch proceed = new CountDownLatch(1);
        onStep = (step, zone) -> {
            if (step.equals("attach")) {
                attaching.countDown();
                await(proceed);
            }
        };
        CompletableFuture<Void> connection = CompletableFuture.runAsync(
                () -> manager.reconcile(balancer, () -> { }), Thread::startVirtualThread);
        await(attaching);
        CompletableFuture<Void> release = CompletableFuture.runAsync(
                () -> manager.release(balancer, () -> { }), Thread::startVirtualThread);
        assertThrows(TimeoutException.class, () -> release.get(200, TimeUnit.MILLISECONDS));
        verify(firewall, never()).unregisterForGood(any());

        proceed.countDown();
        connection.get(10, TimeUnit.SECONDS);
        release.get(10, TimeUnit.SECONDS);

        verify(firewall).unregisterForGood(List.of("eni-a", "eni-b", "eni-c"));
        assertEquals(List.of(), balancer.getBackendNetworkInterfaceIds());
        assertTrue(frontends.addresses(balancer, null).isEmpty());
        assertThrows(IllegalStateException.class, () -> manager.backendProxy(BALANCER));
    }

    @Test
    void aStartIsBackWithTheInterfacesAndAReleaseWaitsForTheirProcesses() throws Exception {
        LoadBalancer balancer = balancer();
        CountDownLatch creating = new CountDownLatch(3);
        CountDownLatch proceed = new CountDownLatch(1);
        onStep = (step, zone) -> {
            if (step.equals("create")) {
                creating.countDown();
                await(proceed);
            }
        };
        CompletableFuture<Optional<RuntimeException>> ended = new CompletableFuture<>();

        manager.start(balancer, () -> { }, () -> true, failure -> ended.complete(Optional.ofNullable(failure)));

        assertEquals(List.of("eni-a", "eni-b", "eni-c"), balancer.getBackendNetworkInterfaceIds());
        await(creating);
        CompletableFuture<Void> release = CompletableFuture.runAsync(
                () -> manager.release(balancer, () -> { }), Thread::startVirtualThread);
        assertThrows(TimeoutException.class, () -> release.get(200, TimeUnit.MILLISECONDS));

        proceed.countDown();
        assertEquals(Optional.empty(), ended.get(10, TimeUnit.SECONDS));
        release.get(10, TimeUnit.SECONDS);
        verify(firewall).unregisterForGood(List.of("eni-a", "eni-b", "eni-c"));
        assertEquals(List.of(), balancer.getBackendNetworkInterfaceIds());
    }

    @Test
    void aStartThatFailsForTheMomentIsTriedAgain() throws Exception {
        manager.startPause = Duration.ofMillis(1);
        AtomicBoolean failed = new AtomicBoolean();
        onStep = (step, zone) -> {
            if (step.equals("protect") && zone.equals("b") && failed.compareAndSet(false, true)) {
                throw new IllegalStateException("another namespace failed the pass");
            }
        };
        when(ec2.describeNetworkInterfaces(anyString(), anyList(), anyMap())).thenAnswer(call -> new NetworkInterfaceListResult(
                List.of(eni(last(call.<List<String>>getArgument(1).getFirst()))), null));
        CompletableFuture<Optional<RuntimeException>> ended = new CompletableFuture<>();

        manager.start(balancer(), () -> { }, () -> true, failure -> ended.complete(Optional.ofNullable(failure)));

        assertEquals(Optional.empty(), ended.get(10, TimeUnit.SECONDS));
        assertEquals(transport("a"), manager.backendProxy(BALANCER).host());
    }

    @Test
    void aStartTellsWhyItFailedAndMakesNothingForALoadBalancerThatIsGone() throws Exception {
        manager.startPause = Duration.ofMillis(1);
        LoadBalancer balancer = balancer();
        onStep = (step, zone) -> {
            if (step.equals("attach") && zone.equals("b")) {
                throw new IllegalStateException("no network");
            }
        };
        when(ec2.describeNetworkInterfaces(anyString(), anyList(), anyMap())).thenAnswer(call -> new NetworkInterfaceListResult(
                List.of(eni(last(call.<List<String>>getArgument(1).getFirst()))), null));
        CompletableFuture<Optional<RuntimeException>> failed = new CompletableFuture<>();
        manager.start(balancer, () -> { }, () -> true, failure -> failed.complete(Optional.ofNullable(failure)));
        assertEquals("no network", failed.get(10, TimeUnit.SECONDS).orElseThrow().getMessage());
        ZONES.forEach(zone -> verify(lifecycle, times(5)).removeIfExistsStrict("helper-" + zone));
        assertEquals(List.of("eni-a", "eni-b", "eni-c"), balancer.getBackendNetworkInterfaceIds(),
                "every interface stays recorded for the delete that cleans up");

        steps.clear();
        CompletableFuture<Optional<RuntimeException>> gone = new CompletableFuture<>();
        manager.start(balancer(), () -> { }, () -> false, failure -> gone.complete(Optional.ofNullable(failure)));
        assertEquals(Optional.empty(), gone.get(10, TimeUnit.SECONDS));
        assertEquals(List.of(), steps);
    }

    @Test
    void aSlowListenerHoldsUpNoOtherLoadBalancerAndNoFurtherListenerOfItsOwn() throws Exception {
        manager.reconcile(balancer(), () -> { });
        CountDownLatch listening = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        onStep = (step, zone) -> {
            if (step.equals("listen")) {
                listening.countDown();
                await(proceed);
            }
        };
        assertTrue(manager.selectFrontend("slow", BALANCER, 8443));
        CompletableFuture<Void> slow = CompletableFuture.runAsync(() -> manager.publishFrontend("slow", BALANCER, 8443,
                this, new Backend(18443, false, () -> true)), Thread::startVirtualThread);
        await(listening);

        CompletableFuture<Boolean> others = CompletableFuture.supplyAsync(() -> {
            boolean selected = manager.selectFrontend("other", SECOND, 443);
            manager.publishFrontend("other", SECOND, 443, this, new Backend(10443, true, () -> true));
            return selected && manager.selectFrontend("second", BALANCER, 9443);
        }, Thread::startVirtualThread);
        assertTrue(others.get(5, TimeUnit.SECONDS));
        proceed.countDown();
        slow.get(10, TimeUnit.SECONDS);
        assertNull(sources.ticket(transport("a")), "it serves again only with every listener that is asked for");

        manager.publishFrontend("second", BALANCER, 9443, this, new Backend(19443, false, () -> true));
        assertNotNull(sources.ticket(transport("a")));
        steps.clear();
        manager.reconcileFrontends(BALANCER);
        assertEquals(List.of(), steps, "nothing is left to do for what the turn before has found");
        assertNotNull(sources.ticket(transport("a")));
    }

    @Test
    void aReleaseWhoseBatchFailsKeepsOnlyTheInterfacesFromTheOneThatFailsOn() {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        doThrow(new IllegalStateException("batch refresh failed")).when(firewall)
                .unregisterForGood(List.of("eni-a", "eni-b", "eni-c"));
        doThrow(new IllegalStateException("still in use")).when(firewall).unregisterForGood(List.of("eni-b"));

        assertEquals("still in use", assertThrows(IllegalStateException.class,
                () -> manager.release(balancer, () -> { })).getMessage());

        assertEquals(List.of("eni-b", "eni-c"), balancer.getBackendNetworkInterfaceIds());
        verify(ec2).deleteNetworkInterface(REGION, "eni-a");
        verify(ec2, never()).deleteNetworkInterface(REGION, "eni-b");
    }

    @Test
    void anEndpointsInterfacesListenTogetherOnlyAfterAllAreProtectedAndServeOnlyWhenAllListen() {
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        togetherIn(Set.of("create", "attach", "listen"), 2);
        BiConsumer<String, String> together = onStep;
        onStep = (step, zone) -> {
            together.accept(step, zone);
            if (step.equals("listen")) {
                assertTrue(steps.contains("protected"), "a listener started before the security groups' rules");
                assertNull(sources.ticket(transport("a")));
                assertNull(sources.ticket(transport("b")));
            }
        };

        manager.attachPrivateLinks(ACCOUNT, REGION, List.of(launch("a"), launch("b")));

        assertNotNull(sources.ticket(transport("a")));
        assertNotNull(sources.ticket(transport("b")));
        assertEquals(1, Collections.frequency(steps, "protected"));

        clearInvocations(firewall);
        manager.detachPrivateLinks(List.of("eni-a", "eni-b"));

        verify(firewall).unregisterAll(List.of("eni-a", "eni-b"));
        verify(firewall, never()).unregister(anyString());
        assertNull(sources.ticket(transport("a")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "attach", "protect", "listen"})
    void anEndpointInterfaceThatFailsLeavesNothingOfTheOthers(String failing) {
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        onStep = (step, zone) -> {
            if (step.equals(failing) && zone.equals("b")) {
                throw new IllegalStateException(step + " failed");
            }
        };

        assertEquals(failing + " failed", assertThrows(IllegalStateException.class,
                () -> manager.attachPrivateLinks(ACCOUNT, REGION, List.of(launch("a"), launch("b")))).getMessage());

        verify(lifecycle).removeIfExistsStrict("helper-a");
        verify(lifecycle, failing.equals("create") ? never() : times(1)).removeIfExistsStrict("helper-b");
        assertNull(sources.ticket(transport("a")));
        onStep = (step, zone) -> { };
        manager.attachPrivateLinks(ACCOUNT, REGION, List.of(launch("a"), launch("b")));
        assertNotNull(sources.ticket(transport("a")));
    }

    @Test
    void anEndpointsInterfaceServesThoughAnotherLoadBalancerOfTheServiceChangesMeanwhile() {
        servedByTwo();
        AtomicBoolean changed = new AtomicBoolean();
        onStep = (step, zone) -> {
            if (step.equals("listen") && zone.equals("b") && changed.compareAndSet(false, true)) {
                manager.selectFrontend("added", SECOND, 9443);
            }
        };

        manager.attachPrivateLinks(ACCOUNT, REGION, List.of(launch("a"), launch("b", SECOND), launch("c")));

        assertNotNull(sources.ticket(transport("a")));
        assertNotNull(sources.ticket(transport("c")));
        assertNull(sources.ticket(transport("b")), "it serves again only with every listener that is asked for");
        manager.publishFrontend("added", SECOND, 9443, this, new Backend(19443, false, () -> true));
        assertNotNull(sources.ticket(transport("b")));
    }

    @Test
    void anInterfaceThatFailsLeavesNothingOfAnotherLoadBalancersEither() {
        servedByTwo();
        onStep = (step, zone) -> {
            if (step.equals("listen") && zone.equals("b")) {
                throw new IllegalStateException("listen failed");
            }
        };

        assertEquals("listen failed", assertThrows(IllegalStateException.class, () -> manager.attachPrivateLinks(
                ACCOUNT, REGION, List.of(launch("a"), launch("b", SECOND)))).getMessage());

        verify(lifecycle).removeIfExistsStrict("helper-a");
        verify(lifecycle).removeIfExistsStrict("helper-b");
        assertNull(sources.ticket(transport("a")));
        assertNull(sources.ticket(transport("b")));
    }

    /**
     * Catches: a node whose network process Floci had stopped stayed without one until something changed its load
     * balancer. The new one has the interface's rules before anything runs in it, and the other zones go on.
     */
    @ParameterizedTest
    @ValueSource(strings = {"internet-facing", "internal"})
    void aNodeWhoseNetworkProcessFlociStoppedGetsAnotherAlone(String scheme) {
        LoadBalancer balancer = balancer();
        balancer.setScheme(scheme);
        manager.reconcile(balancer, () -> { });
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        interfacesAreKept();
        steps.clear();
        clearInvocations(firewall);
        replacing = new CountDownLatch(1);

        assertTrue(stopped("b"));

        assertEquals(Set.of(transport("a"), transport("c")), proxies(), "the other zones serve meanwhile");
        assertNull(sources.ticket(transport("b")));
        replacing.countDown();
        awaitProxies(ZONES);
        assertEquals(Stream.of("create b", "attach b", "public b", "protect b", "protected", "sockd b", "listen b")
                .filter(step -> scheme.equals("internet-facing") || !step.startsWith("public")).toList(), starts());
        assertNotNull(sources.ticket(transport("b")), "its listener serves again");
        ArgumentCaptor<List<SecurityGroupFirewallManager.Protection>> policies = ArgumentCaptor.captor();
        InOrder order = inOrder(firewall);
        order.verify(firewall).unregister("eni-b");
        order.verify(firewall).createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap());
        order.verify(firewall).registerAll(policies.capture());
        // Rules of other resources name the node by its interface, its private address or its groups.
        SecurityGroupNftCompiler.Endpoint node = policies.getValue().getFirst().endpoint();
        assertEquals("eni-b", node.eniId());
        assertEquals("10.0.1.10", node.logicalAddress());
        assertEquals(Set.of("sg-node"), node.groupIds());
        assertEquals(List.of("eni-a", "eni-b", "eni-c"), balancer.getBackendNetworkInterfaceIds());
    }

    /** Catches: a zone whose network process is stopped keeping a new listener from the zones behind it. */
    @Test
    void theOtherZonesGetANewListenerWhileOneHasNoNetworkProcess() {
        manager.reconcile(balancer(), () -> { });
        interfacesAreKept();
        stopped("b");

        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));

        assertNotNull(sources.ticket(transport("a")));
        assertNotNull(sources.ticket(transport("c")));
        awaitProxies(ZONES);
        assertNotNull(sources.ticket(transport("b")));
    }

    /**
     * Catches: a node that is stopped while its listeners change and holds its address as a proxy source afterwards,
     * so that another load balancer's node to which Docker gives that address cannot serve.
     */
    @Test
    void aNodeThatIsStoppedWhileItsListenersChangeGivesItsAddressUp() {
        LoadBalancer balancer = balancer();
        balancer.setScheme("internal");
        manager.reconcile(balancer, () -> { });
        interfacesAreKept();
        replacing = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean();
        onStep = (step, zone) -> {
            if (!zone.equals("b")) {
                return;
            }
            // The command behind the start of the listener is the last one of the turn.
            if (started.getAndSet(step.equals("listen"))) {
                assertTrue(stopped("b"));
            }
        };

        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));

        assertNotNull(sources.ticket(transport("a")));
        assertNull(sources.ticket(transport("b")));
        assertNotNull(sources.ticket(transport("c")));
        onStep = (step, zone) -> { };
        replacing.countDown();
        awaitProxies(ZONES);
        assertNotNull(sources.ticket(transport("b")));
    }

    /**
     * Catches: a node that is stopped while its load balancer gets another zone and is listed again at the end of that
     * change, for good beside the one that takes its place, and the next change failing on the two.
     */
    @Test
    void aNodeThatIsStoppedDuringAChangeOfItsLoadBalancerIsListedNoMore() {
        LoadBalancer balancer = balancer();
        List<AvailabilityZone> zones = balancer.getAvailabilityZones();
        balancer.setAvailabilityZones(zones.subList(0, 2));
        manager.reconcile(balancer, () -> { });
        interfacesAreKept();
        onStep = (step, zone) -> {
            if (step.equals("attach") && zone.equals("c")) {
                assertTrue(stopped("b"));
            }
        };
        balancer.setAvailabilityZones(zones);
        replacing = new CountDownLatch(1);

        manager.reconcile(balancer, () -> { });

        assertEquals(Set.of(transport("a"), transport("c")), proxies());
        replacing.countDown();
        awaitProxies(ZONES);
        theNextChangeFindsEachZoneOnce(balancer);
    }

    /** Catches: the same for a new network process that is stopped before it is listed. */
    @Test
    void aNewNetworkProcessThatIsStoppedAtOnceIsListedNoMore() {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        interfacesAreKept();
        AtomicInteger listed = new AtomicInteger();
        doAnswer(call -> {
            // The listeners are the last step of an attempt.
            if (Thread.currentThread().getName().startsWith("network-helper") && listed.getAndIncrement() == 0) {
                assertTrue(stopped("b"));
            }
            return null;
        }).when(routing).publishFrontendListeners(anyList());

        stopped("b");

        awaitProxies(ZONES);
        afterAnAttempt();
        afterAnAttempt();
        assertTrue(listed.get() > 1, "made once more");
        theNextChangeFindsEachZoneOnce(balancer);
    }

    private void theNextChangeFindsEachZoneOnce(LoadBalancer balancer) {
        steps.clear();
        manager.reconcile(balancer, () -> { });
        assertEquals(List.of(), starts());
        List<String> served = ZONES.stream().map(zone -> manager.backendProxy(BALANCER).host()).sorted().toList();
        assertEquals(transports(ZONES).stream().sorted().toList(), served);
    }

    /** Catches: a new network process that is stopped in turn, whose own report ended the attempts. */
    @Test
    void aNodeIsTriedAgainAlsoWhenItsNewNetworkProcessIsStoppedToo() {
        manager.reconcile(balancer(), () -> { });
        interfacesAreKept();
        AtomicBoolean failed = new AtomicBoolean();
        onStep = (step, zone) -> {
            if (step.equals("protect") && failed.compareAndSet(false, true)) {
                assertTrue(stopped("b"));
                throw new IllegalStateException("it takes no policy");
            }
        };

        stopped("b");

        awaitProxies(ZONES);
        assertTrue(failed.get());
    }

    @Test
    void aChangeOfTheLoadBalancerMakesTheStoppedNodeAndNothingMakesItTwice() {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        interfacesAreKept();
        steps.clear();
        stopped("b");

        manager.reconcile(balancer, () -> { });

        assertEquals(transports(ZONES), proxies());
        afterAnAttempt();
        assertEquals(1, Collections.frequency(steps, "create b"), steps::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"release", "purge", "reset"})
    void aStoppedNodeThatIsNotNeededAnyMoreStaysAway(String end) {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        interfacesAreKept();
        stopped("b");

        switch (end) {
            case "release" -> manager.release(balancer, () -> { });
            case "purge" -> manager.purgeAccount(ACCOUNT);
            default -> {
                manager.beforeReset();
                manager.stopManagedContainers();
                manager.clear();
                manager.afterReset();
            }
        }
        steps.clear();

        afterAnAttempt();
        assertEquals(List.of(), starts());
        assertFalse(stopped("b"));
    }

    /**
     * Catches: a load balancer that can neither be deleted nor give a zone up any more, as the network process that
     * took no command there was stopped only after the first attempt.
     */
    @ParameterizedTest
    @ValueSource(strings = {"deletion", "zone"})
    void aNodeThatIsStoppedOnceItsWithdrawalHasFailedIsWithdrawnByTheNext(String end) {
        LoadBalancer balancer = balancer();
        manager.reconcile(balancer, () -> { });
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        interfacesAreKept();
        List<AvailabilityZone> zones = balancer.getAvailabilityZones();
        Runnable change = () -> manager.release(balancer, () -> { });
        if (end.equals("zone")) {
            balancer.setAvailabilityZones(List.of(zones.getFirst(), zones.getLast()));
            change = () -> manager.reconcile(balancer, () -> { });
        }
        onStep = (step, zone) -> {
            if (step.equals("command") && zone.equals("b")) {
                throw new IllegalStateException("it takes no command");
            }
        };
        assertThrows(IllegalStateException.class, change::run);
        onStep = (step, zone) -> { };

        assertFalse(stopped("b"), "no other one takes its place");
        change.run();

        assertEquals(end.equals("zone") ? List.of("eni-a", "eni-c") : List.of(),
                balancer.getBackendNetworkInterfaceIds());
        verify(ec2).deleteNetworkInterface(REGION, "eni-b");
    }

    @Test
    void anEndpointsInterfaceWhoseNetworkProcessFlociStoppedGetsAnotherAlone() {
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        manager.attachPrivateLinks(ACCOUNT, REGION, List.of(launch("a"), launch("b")));
        interfacesAreKept();
        steps.clear();

        assertTrue(stopped("b"));

        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(
                () -> assertEquals(List.of("create b", "attach b", "protect b", "protected", "listen b"),
                        starts()));
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> sources.ticket(transport("b")) != null);
        manager.detachPrivateLinks(List.of("eni-a", "eni-b"));
        assertFalse(stopped("b"), "nobody has it any more");
    }

    /** What the firewall tells of a helper that took no rules and that it has stopped. */
    private boolean stopped(String zone) {
        halted.add("helper-" + zone);
        return onHelperStop.test(new StoppedHelper("helper-" + zone, "eni-" + zone, "it did not answer"));
    }

    private void interfacesAreKept() {
        when(ec2.describeNetworkInterfaces(anyString(), anyList(), anyMap())).thenAnswer(call -> {
            if (Thread.currentThread().getName().startsWith("network-helper")) {
                await(replacing);
            }
            NetworkInterface eni = eni(last(call.<List<String>>getArgument(1).getFirst()));
            eni.setGroups(List.of(new GroupIdentifier("sg-node", "node")));
            return new NetworkInterfaceListResult(List.of(eni), null);
        });
    }

    private Set<String> proxies() {
        return ZONES.stream().map(zone -> manager.backendProxy(BALANCER).host()).collect(Collectors.toSet());
    }

    private static Set<String> transports(List<String> zones) {
        return zones.stream().map(ElbV2ZoneBatchTest::transport).collect(Collectors.toSet());
    }

    private void awaitProxies(List<String> zones) {
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> proxies().equals(transports(zones)));
    }

    private static void afterAnAttempt() {
        Awaitility.await().pollDelay(REPLACEMENT_PAUSE.multipliedBy(2)).until(() -> true);
    }

    /** The steps so far, without the withdrawal and the check of what an earlier network process had. */
    private List<String> starts() {
        return steps.stream().filter(step -> !step.startsWith("command") && !step.startsWith("publish")).toList();
    }

    /** Gives each of the two load balancers of an endpoint's service a listener. */
    private void servedByTwo() {
        manager.selectFrontend("listener", BALANCER, 8443);
        manager.publishFrontend("listener", BALANCER, 8443, this, new Backend(18443, false, () -> true));
        manager.selectFrontend("second", SECOND, 8443);
        manager.publishFrontend("second", SECOND, 8443, this, new Backend(28443, false, () -> true));
    }

    @Test
    void noMoreInterfacesStartAtOnceThanTheBound() {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch full = new CountDownLatch(InterfaceLaunches.CONCURRENCY);
        List<Integer> results = InterfaceLaunches.together(ACCOUNT, REGION, Collections.nCopies(20, () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            full.countDown();
            await(full);
            return running.getAndDecrement();
        }));

        assertEquals(20, results.size());
        assertEquals(InterfaceLaunches.CONCURRENCY, most.get());
    }

    /** Lets a zone finish one of {@code together} only when all {@code zones} take it at the same time. */
    private void togetherIn(Set<String> together, int zones) {
        Map<String, CountDownLatch> waves = new ConcurrentHashMap<>();
        together.forEach(step -> waves.put(step, new CountDownLatch(zones)));
        onStep = (step, zone) -> {
            CountDownLatch wave = waves.get(step);
            if (wave != null) {
                wave.countDown();
                await(wave);
            }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the zones did not take this step together");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private void step(String step, String zone) {
        onStep.accept(step, zone);
        steps.add(step + " " + zone);
    }

    private static String last(String name) {
        return name.substring(name.length() - 1);
    }

    private static String transport(String zone) {
        return "127.0.0.1" + ZONES.indexOf(zone);
    }

    private static NetworkInterface eni(String zone) {
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-" + zone);
        eni.setSubnetId("subnet-" + zone);
        eni.setVpcId("vpc-a");
        eni.setPrivateIpAddress("10.0." + ZONES.indexOf(zone) + ".10");
        return eni;
    }

    private static ElbV2VpcNetworkManager.Launch launch(String zone) {
        return launch(zone, BALANCER);
    }

    private static ElbV2VpcNetworkManager.Launch launch(String zone, String balancer) {
        return new ElbV2VpcNetworkManager.Launch(balancer, eni(zone), List.of("sg-node"));
    }

    private static LoadBalancer balancer() {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setType("network");
        balancer.setScheme("internet-facing");
        balancer.setRegion(REGION);
        balancer.setVpcId("vpc-a");
        balancer.setLoadBalancerArn(BALANCER);
        balancer.setSecurityGroups(List.of("sg-node"));
        balancer.setAvailabilityZones(ZONES.stream().map(name -> {
            AvailabilityZone zone = new AvailabilityZone();
            zone.setSubnetId("subnet-" + name);
            return zone;
        }).toList());
        return balancer;
    }

    /** Runs every command at once and successfully; the start of a proxy or a listener is a step of its zone. */
    private DockerClient docker() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        when(docker.copyArchiveToContainerCmd(anyString()))
                .thenAnswer(call -> mock(CopyArchiveToContainerCmd.class, RETURNS_SELF));
        when(docker.inspectExecCmd(anyString()).exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execCreateCmd(anyString())).thenAnswer(call -> {
            if (halted.contains(call.<String>getArgument(0))) {
                throw new ConflictException("the container is not running");
            }
            String id = call.getArgument(0) + "/" + execs.incrementAndGet();
            ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
            when(create.withCmd(any(String[].class))).thenAnswer(cmd -> {
                commands.put(id, Arrays.stream((String[]) cmd.getRawArguments()[0]).toList());
                return create;
            });
            ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
            when(created.getId()).thenReturn(id);
            when(create.exec()).thenReturn(created);
            return create;
        });
        when(docker.execStartCmd(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0);
            ExecStartCmd start = mock(ExecStartCmd.class);
            when(start.exec(any())).thenAnswer(run -> {
                List<String> command = commands.get(id);
                String step = command.getLast().contains("exec sockd") ? "sockd"
                        : command.contains("floci-alb-start") ? "listen" : "command";
                step(step, last(id.substring(0, id.indexOf('/'))));
                ResultCallback.Adapter<Frame> callback = run.getArgument(0);
                callback.onComplete();
                return callback;
            });
            return start;
        });
        return docker;
    }
}
