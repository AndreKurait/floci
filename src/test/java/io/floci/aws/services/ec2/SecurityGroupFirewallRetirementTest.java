package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.elbv2.ElbV2VpcNetworkManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SecurityGroupFirewallRetirementTest {
    @TempDir
    Path writerDirectory;

    private final List<SecurityGroupFirewallPeerFixture> fixtures = new ArrayList<>();

    @AfterEach
    void finishFixtureRefreshes() throws InterruptedException {
        for (SecurityGroupFirewallPeerFixture fixture : fixtures) {
            fixture.finishPeerRefreshBeforeDeletingWriterJournal();
        }
    }

    private SecurityGroupFirewallPeerFixture fixture() {
        SecurityGroupFirewallPeerFixture fixture = new SecurityGroupFirewallPeerFixture();
        fixture.writerDirectory = writerDirectory;
        fixture.prepareWriterJournal();
        fixtures.add(fixture);
        return fixture;
    }

    private static final String QUARANTINE = SecurityGroupNftCompiler.quarantineRuleset();

    @Test
    void albShutdownRefreshesSurvivingPeerPoliciesOnceForTheWholeOwnedBatch() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager firewall = fixture.manager();
        for (int index = 0; index < 8; index++) {
            firewall.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(8);
        fixture.installs.clear();
        fixture.violations.clear();
        EmulatorConfig config = StateDirectories.config();
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("batch-run"));
        when(config.docker().extraLabels()).thenReturn(List.of());
        VpcNetworkManager networks = mock(VpcNetworkManager.class);
        when(networks.enabled()).thenReturn(true);
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(fixture.lifecycle.getDockerClient()).thenReturn(docker);
        List<Container> helpers = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            Container helper = mock(Container.class);
            when(helper.getId()).thenReturn(fixture.helper(index));
            when(helper.getLabels()).thenReturn(Map.of(
                    ContainerStorageHelper.OWNER_LABEL, "batch-run/4566",
                    ContainerStorageHelper.SERVICE_LABEL, "elbv2",
                    ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true",
                    "io.floci.elbv2.network-interface", "eni-" + index,
                    "io.floci.elbv2.load-balancer", "alb"));
            helpers.add(helper);
        }
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(helpers);
        Ec2Service ec2 = mock(Ec2Service.class);
        ElbV2VpcNetworkManager albs =
                new ElbV2VpcNetworkManager(config, ec2, firewall, fixture.lifecycle, networks);

        albs.stopManagedContainers();

        assertEquals(8, fixture.installs.size(),
                "One quarantine per retired helper and one policy refresh per survivor");
        assertEquals(3, fixture.installs.stream().filter(install -> install[1].equals(QUARANTINE)).count());
        assertTrue(fixture.violations.isEmpty(), fixture.violations.toString());
        for (int index = 0; index < 3; index++) {
            verify(fixture.lifecycle, times(2)).removeIfExistsStrict(fixture.helper(index));
        }
        for (int index = 3; index < 8; index++) {
            verify(fixture.lifecycle, never()).removeIfExistsStrict(fixture.helper(index));
            for (int retired = 0; retired < 3; retired++) {
                assertFalse(fixture.installed.get(fixture.helper(index)).contains("172.18.0." + (retired + 2)));
            }
        }
        verifyNoInteractions(ec2);
    }

    @Test
    void retiringTogetherDoesNotReinstallPoliciesOnOtherRetiringHelpers() throws Exception {
        int count = 8;
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < count; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(count);
        fixture.installs.clear();
        fixture.violations.clear();

        List<Throwable> failures = retireTogether(fixture, manager, count);

        assertTrue(failures.isEmpty(), failures.toString());
        assertEquals(count, fixture.installs.size(),
                "Each retiring helper needs its quarantine, not another complete peer policy");
        assertTrue(fixture.installs.stream().allMatch(install -> install[1].equals(QUARANTINE)));
        assertTrue(fixture.violations.isEmpty(), fixture.violations.toString());
        for (int index = 0; index < count; index++) {
            verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(index));
        }
    }

    @Test
    void survivingPeerLosesTheRetiredAddressBeforeItsHelperIsRemoved() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        manager.register(fixture.endpoint(0), fixture.helper(0), Map.of());
        manager.register(fixture.endpoint(1), fixture.helper(1), Map.of());
        fixture.assertFinal(2);
        doAnswer(ignored -> {
            assertFalse(fixture.installed.get(fixture.helper(1)).contains("172.18.0.2"),
                    "The retired transport address must not remain in a surviving peer's policy");
            return null;
        }).when(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));

        manager.unregister("eni-0");

        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
    }

    @Test
    void aClosedAccountsNamespaceGoesOnceNoContainerUsesIt() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        manager.register(fixture.endpoint(0), fixture.helper(0), Map.of());
        Container workload = mock(Container.class, RETURNS_DEEP_STUBS);
        when(workload.getHostConfig().getNetworkMode()).thenReturn("container:" + fixture.helper(0));
        fixture.listed.add(workload);

        manager.purgeAccount("999999999999");
        assertThrows(IllegalStateException.class, () -> manager.purgeAccount(fixture.endpoint(0).accountId()));
        verify(fixture.lifecycle, never()).removeIfExistsStrict(anyString());

        fixture.listed.clear();
        manager.purgeAccount(fixture.endpoint(0).accountId());

        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
    }

    @Test
    void failedBatchQuarantinesTheSurvivorAndRetainsEveryRequestedCleanup() throws Exception {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(3);
        fixture.failNextInstall.add(fixture.helper(2));

        List<Throwable> failures = retireTogether(fixture, manager, 2);

        assertEquals(2, failures.size(), failures.toString());
        assertTrue(failures.stream().allMatch(failure -> failure instanceof IllegalStateException));
        assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(2)));
        verifyNoInteractions(fixture.lifecycle);

        manager.unregister("eni-0");
        manager.unregister("eni-1");

        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.2"));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.3"));
    }

    @Test
    void explicitBatchRefreshesSurvivorsOnceBeforeRemovingHelpers() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 8; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(8);
        fixture.installs.clear();
        fixture.violations.clear();

        manager.unregisterAll(List.of("eni-0", "eni-1", "eni-2"));

        assertEquals(8, fixture.installs.size(), "Three quarantines and one refresh per survivor");
        assertEquals(3, fixture.installs.stream().filter(install -> install[1].equals(QUARANTINE)).count());
        assertTrue(fixture.violations.isEmpty(), fixture.violations.toString());
        for (int index = 0; index < 3; index++) {
            verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(index));
        }
        for (int index = 3; index < 8; index++) {
            verify(fixture.lifecycle, never()).removeIfExistsStrict(fixture.helper(index));
            for (int retired = 0; retired < 3; retired++) {
                assertFalse(fixture.installed.get(fixture.helper(index)).contains("172.18.0." + (retired + 2)));
            }
        }
    }

    @Test
    void failedExplicitBatchRefreshRetainsEveryCleanupForIndividualRetry() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(3);
        fixture.failNextInstall.add(fixture.helper(2));

        assertThrows(IllegalStateException.class, () -> manager.unregisterAll(List.of("eni-0", "eni-1")));

        assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(2)));
        verifyNoInteractions(fixture.lifecycle);
        manager.unregister("eni-0");
        manager.unregister("eni-1");
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.2"));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.3"));
    }

    @Test
    void failedExplicitBatchPreparationKeepsEarlierAndFailedCleanupForRetry() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(3);
        synchronized (manager) {
            fixture.failNextInstall.add(fixture.helper(1));
            AtomicBoolean failStop = new AtomicBoolean(true);
            fixture.beforeStop = helper -> {
                if (helper.equals(fixture.helper(1)) && failStop.getAndSet(false)) {
                    throw new IllegalStateException("Namespace retirement failed");
                }
            };
            assertThrows(IllegalStateException.class, () -> manager.unregisterAll(List.of("eni-0", "eni-1")));
        }

        verifyNoInteractions(fixture.lifecycle);
        manager.unregister("eni-0");
        manager.unregister("eni-1");
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
        verify(fixture.lifecycle, never()).removeIfExistsStrict(fixture.helper(2));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.2"));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.3"));
    }

    /**
     * A helper container that has stopped but still exists answers Docker's exec with 409 "is not
     * running", not 404. While another instance retires, that helper must be retired as a removed one
     * is, and the surviving peers must end with their complete policies, not flushed chains.
     */
    @Test
    void aHelperThatStopsDuringAnotherRetirementIsRetiredAndThePeersKeepTheirPolicies() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 4; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(4);
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(1))) {
                fixture.stoppedHelpers.add(helper);
                throw new ConflictException("container " + helper + " is not running");
            }
        };

        RuntimeException failure = null;
        try {
            manager.unregister("eni-3");
        } catch (RuntimeException e) {
            failure = e;
        }

        for (int index : new int[]{0, 2}) {
            String survivor = fixture.helper(index);
            assertFalse(QUARANTINE.equals(fixture.installed.get(survivor)),
                    "helper " + index + " was left flushed because another helper stopped");
        }
        assertNull(failure, "the retirement failed because another helper stopped");
        for (int index : new int[]{0, 2}) {
            String survivor = fixture.helper(index);
            assertFalse(fixture.installed.get(survivor).contains(" 172.18.0.3 "),
                    "helper " + index + " still enforces the stopped helper's address");
            assertFalse(fixture.installed.get(survivor).contains(" 172.18.0.5 "),
                    "helper " + index + " still enforces the retired instance's address");
        }
        assertTrue(fixture.violations.isEmpty(), () -> String.join("\n", fixture.violations));
    }

    /**
     * A container that goes away while policies are written takes only its own namespace with it. Docker says so with
     * 409 or 404, or the write breaks off without a word of the reason. The other namespaces must not be closed
     * meanwhile: in each of them every new connection and DNS query would fail until its turn came again.
     */
    @ParameterizedTest
    @ValueSource(strings = {"conflict", "not found", "broken off"})
    void aHelperThatStopsDuringAPassClosesNoOtherNamespace(String answer) {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 4; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(4);
        fixture.installs.clear();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(3))) {
                // The others have their new policies by then, as most have in a pass over many.
                await().atMost(Duration.ofSeconds(5)).until(() -> fixture.installs.size() >= 3);
                fixture.stoppedHelpers.add(helper);
                throw switch (answer) {
                    case "conflict" -> new ConflictException("container " + helper + " is not running");
                    case "not found" -> new NotFoundException("No such container: " + helper);
                    default -> new IllegalStateException("The policy writer ended with 137");
                };
            }
        };

        manager.reconcileAll();

        assertEquals(List.of(), fixture.installs.stream().filter(install -> QUARANTINE.equals(install[1]))
                .map(install -> install[0]).toList(), "namespaces closed because another one stopped");
        for (String[] install : List.copyOf(fixture.installs)) {
            for (int peer = 0; peer < 3; peer++) {
                assertTrue(install[0].equals(fixture.helper(peer)) || install[1].lines().anyMatch(acceptsFrom(peer)),
                        install[0] + " refused new connections of helper " + peer + ", which still runs");
            }
        }
        fixture.assertFinal(3);
        assertTrue(fixture.violations.isEmpty(), () -> String.join("\n", fixture.violations));
    }

    private static Predicate<String> acceptsFrom(int peer) {
        return line -> line.startsWith("add rule inet floci_sg ingress ip saddr 172.18.0." + (peer + 2) + " ")
                && line.endsWith(" accept");
    }

    /** Docker breaks off a write before it lists the helper as stopped. No peer may be closed for that. */
    @Test
    void aDeadHelperThatDockerStillListsAsRunningClosesNoOtherNamespace() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 5; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(5);
        fixture.installs.clear();
        // The second one dies when the pass runs again without the first.
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(3))
                    || helper.equals(fixture.helper(4)) && fixture.stoppedHelpers.contains(fixture.helper(3))) {
                fixture.deadHelpers.add(helper);
                throw new IllegalStateException("The policy writer ended with 137");
            }
        };

        manager.reconcileAll();

        assertEquals(Set.of(fixture.helper(3), fixture.helper(4)), fixture.stoppedHelpers,
                "only the dead ones are stopped, and Docker says so");
        assertEquals(List.of(), fixture.installs.stream().filter(install -> QUARANTINE.equals(install[1]))
                .map(install -> install[0]).toList(), "namespaces closed because another one was stopping");
        fixture.assertFinal(3);
        assertTrue(fixture.violations.isEmpty(), () -> String.join("\n", fixture.violations));
    }

    /** Without Docker's word that it stopped, nobody knows whether it still has its old policy. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeadHelperWhoseStopIsNotConfirmedClosesEveryNamespace(boolean saysStoppedAlready) {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(1))) {
                fixture.deadHelpers.add(helper);
                throw new IllegalStateException("The policy writer ended with 137");
            }
        };
        fixture.beforeStop = helper -> {
            throw saysStoppedAlready ? new NotModifiedException("already stopped")
                    : new IllegalStateException("Docker does not answer");
        };

        assertThrows(IllegalStateException.class, manager::reconcileAll);

        assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(0)));
        assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(2)));
    }

    /** Docker answers the stop with 304 then. */
    @Test
    void aDeadHelperThatDockerSeesEndJustBeforeItsStopClosesNoOtherNamespace() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.installs.clear();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(2))) {
                fixture.deadHelpers.add(helper);
                throw new IllegalStateException("The policy writer ended with 137");
            }
        };
        fixture.beforeStop = helper -> {
            fixture.stoppedHelpers.add(helper);
            throw new NotModifiedException("already stopped");
        };

        manager.reconcileAll();

        assertEquals(Set.of(fixture.helper(2)), fixture.stoppedHelpers);
        assertEquals(List.of(), fixture.installs.stream().filter(install -> QUARANTINE.equals(install[1]))
                .map(install -> install[0]).toList(), "namespaces closed because another one was stopping");
        fixture.assertFinal(2);
    }

    /** In a shutdown commands fail in helpers that live, too, such as those of nodes that stay. */
    @Test
    void aShutdownThatBeginsAfterTheFailureStopsNoHelper() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        AtomicInteger closings = new AtomicInteger();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(1))) {
                fixture.deadHelpers.add(helper);
                if (QUARANTINE.equals(script)) {
                    closings.incrementAndGet();
                    manager.beginShutdown();
                }
                throw new IllegalStateException("The policy writer ended with 137");
            }
        };

        assertThrows(IllegalStateException.class, manager::reconcileAll);

        assertEquals(1, closings.get());
        assertEquals(Set.of(), fixture.stoppedHelpers);
    }

    /** Docker cannot say how the last write in a dead helper ended, so nothing is written to it any more. */
    @Test
    void aDeadHelperWithAnUnresolvedWriteClosesNoOtherNamespace() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 5; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(5);
        fixture.installs.clear();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(3))) {
                fixture.stoppedHelpers.add(helper);
                fixture.deadHelpers.add(helper);
                throw new IllegalStateException("The policy writer ended with 137");
            }
            if (helper.equals(fixture.helper(4))) {
                fixture.unresolvedHelpers.add(helper);
            }
        };

        manager.reconcileAll();

        assertEquals(Set.of(fixture.helper(3), fixture.helper(4)), fixture.stoppedHelpers);
        assertEquals(List.of(), fixture.installs.stream().filter(install -> QUARANTINE.equals(install[1]))
                .map(install -> install[0]).toList(), "namespaces closed because another one was stopping");
        fixture.assertFinal(3);
    }

    /** A new helper is prepared while a pass runs. That it lives says nothing about the one the pass failed on. */
    @Test
    void aNewHelperThatFailsWhileAnotherDiesClosesNoOtherNamespace() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 4; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(4);
        fixture.installs.clear();
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        doReturn(new ContainerSpec("example/network-helper:test")).when(builder).build();
        when(fixture.containers.newContainer(anyString())).thenReturn(builder);
        when(fixture.lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("helper-new", Map.of()));
        when(fixture.lifecycle.resolveContainerNetworkIp(any(), any())).thenReturn("172.18.0.99");
        AtomicInteger refused = new AtomicInteger();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals("helper-new")) {
                refused.incrementAndGet();
                throw new IllegalStateException("nft refused the first table");
            }
            if (helper.equals(fixture.helper(3))) {
                if (fixture.deadHelpers.add(helper)) {
                    assertThrows(IllegalStateException.class, () -> manager.createNamespace("ec2", "i-new",
                            "000000000000", "us-east-1", Optional.empty(), Map.of(), Map.of(), null));
                }
                throw new IllegalStateException("The policy writer ended with 137");
            }
        };

        manager.reconcileAll();

        assertEquals(1, refused.get());
        assertEquals(Set.of(fixture.helper(3)), fixture.stoppedHelpers);
        assertEquals(List.of(), fixture.installs.stream().filter(install -> QUARANTINE.equals(install[1]))
                .map(install -> install[0]).toList(), "namespaces closed because another one was stopping");
        fixture.assertFinal(3);
    }

    /** No answer is no proof that a helper died. If it can be closed, it lives, and has refused its policy. */
    @Test
    void aHelperThatOnlySeemsDeadClosesEveryNamespace() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(3);
        fixture.beforeInstall = (helper, script) -> {
            fixture.deadHelpers.clear();
            if (helper.equals(fixture.helper(1)) && !QUARANTINE.equals(script)) {
                fixture.deadHelpers.add(helper);
                throw new IllegalStateException("nft refused the policy");
            }
        };

        assertThrows(IllegalStateException.class, manager::reconcileAll);

        assertEquals(Set.of(), fixture.stoppedHelpers);
        for (int index = 0; index < 3; index++) {
            assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(index)), "helper " + index);
        }
    }

    /** A namespace that runs and takes no policy still closes all, also when another one stopped in the same pass. */
    @Test
    void aRunningHelperThatTakesNoPolicyClosesEveryNamespaceThoughAnotherStopped() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 4; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(4);
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(1)) && !QUARANTINE.equals(script)) {
                fixture.stoppedHelpers.add(fixture.helper(3));
                throw new IllegalStateException("nft refused the policy");
            }
        };

        assertThrows(IllegalStateException.class, manager::reconcileAll);

        for (int index = 0; index < 3; index++) {
            assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(index)), "helper " + index);
        }
    }

    /** Its old rules may no longer hold, so nothing is waited for. */
    @Test
    void aRunningHelperThatTakesNoPolicyClosesEveryNamespaceAtOnce() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(3);
        AtomicInteger asked = new AtomicInteger();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(1)) && !QUARANTINE.equals(script)) {
                asked.set(0);
                throw new IllegalStateException("nft refused the policy");
            }
        };
        fixture.beforeList = helpers -> asked.incrementAndGet();

        assertThrows(IllegalStateException.class, manager::reconcileAll);

        assertEquals(0, asked.get(), "nothing is asked of Docker's list after the refusal");
        assertEquals(Set.of(), fixture.stoppedHelpers);
        for (int index = 0; index < 3; index++) {
            assertEquals(QUARANTINE, fixture.installed.get(fixture.helper(index)), "helper " + index);
        }
    }

    private static List<Throwable> retireTogether(SecurityGroupFirewallPeerFixture fixture,
                                                  SecurityGroupFirewallManager manager, int count)
            throws InterruptedException {
        CountDownLatch firstQuarantine = new CountDownLatch(1);
        CountDownLatch releaseQuarantine = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(count);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        fixture.beforeInstall = (helper, script) -> {
            if (helper.equals(fixture.helper(0)) && script.equals(QUARANTINE)) {
                firstQuarantine.countDown();
                try {
                    assertTrue(releaseQuarantine.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
            }
        };
        try {
            threads.add(retire(manager, 0, completed, failures));
            assertTrue(firstQuarantine.await(5, TimeUnit.SECONDS));
            for (int index = 1; index < count; index++) {
                threads.add(retire(manager, index, completed, failures));
            }
            await().atMost(Duration.ofSeconds(5)).until(() -> threads.stream().skip(1)
                    .allMatch(thread -> thread.getState() == Thread.State.BLOCKED));
            releaseQuarantine.countDown();
            assertTrue(completed.await(10, TimeUnit.SECONDS));
            return List.copyOf(failures);
        } finally {
            releaseQuarantine.countDown();
            for (Thread thread : threads) {
                thread.join(Duration.ofSeconds(10));
            }
        }
    }

    private static Thread retire(SecurityGroupFirewallManager manager, int index,
                                 CountDownLatch completed, ConcurrentLinkedQueue<Throwable> failures) {
        return Thread.ofVirtual().name("retire-" + index).start(() -> {
            try {
                manager.unregister("eni-" + index);
            } catch (Throwable error) {
                failures.add(error);
            } finally {
                completed.countDown();
            }
        });
    }

    /** Docker deletes interfaces in the queue in which it attaches those of whatever starts meanwhile. */
    @Test
    void aNamespaceThatLeavesHasNoInterfaceLeftWhenDockerRemovesIt() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        manager.register(fixture.endpoint(0), fixture.helper(0), Map.of());
        List<Boolean> deleted = new ArrayList<>();
        doAnswer(call -> {
            deleted.add(fixture.deletedInterfaces(fixture.helper(0)));
            return null;
        }).when(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));

        manager.unregister("eni-0");

        assertEquals(List.of(true), deleted);
    }

    /** A routing pass that cannot find an interface of a running namespace fails, and closes the others. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyAWithdrawnNamespaceLosesItsInterfacesBeforeDockerRemovesIt(boolean withdrawn) {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        when(routing.prepareNamespaceRemoval(fixture.helper(0))).thenReturn(withdrawn);
        @SuppressWarnings("unchecked")
        Instance<VpcRoutingManager> routingInstance = mock(Instance.class);
        when(routingInstance.get()).thenReturn(routing);
        manager.vpcRouting = routingInstance;
        manager.register(fixture.endpoint(0), fixture.helper(0), Map.of());
        List<Boolean> deleted = new ArrayList<>();
        doAnswer(call -> {
            deleted.add(fixture.deletedInterfaces(fixture.helper(0)));
            return null;
        }).when(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));

        manager.unregister("eni-0");

        assertEquals(List.of(withdrawn), deleted);
    }

    @Test
    void helpersWhoseRoutesAreWithdrawnTogetherDoNotWaitForARoutingPassOfTheirOwn() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 2; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        // The second one may still arrive, so it asks again.
        when(routing.prepareNamespaceRemovals(Set.of(fixture.helper(0), fixture.helper(1))))
                .thenReturn(Set.of(fixture.helper(0)));
        @SuppressWarnings("unchecked")
        Instance<VpcRoutingManager> routingInstance = mock(Instance.class);
        when(routingInstance.get()).thenReturn(routing);
        manager.vpcRouting = routingInstance;

        manager.unregisterAll(List.of("eni-0", "eni-1"));

        verify(routing, never()).prepareNamespaceRemoval(fixture.helper(0));
        verify(routing).prepareNamespaceRemoval(fixture.helper(1));
        assertTrue(fixture.deletedInterfaces(fixture.helper(0)));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
    }

    // Catches: a retirement that has done everything and still waits for the firewall's monitor, which passes for other
    // namespaces hold most of the time while many start and end.
    @Test
    void aRetirementWaitsForNoOtherPassOnceItsRoutesAreGone() throws Exception {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 2; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = routing(manager);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch retired = new CountDownLatch(1);
        AtomicBoolean retiredInTime = new AtomicBoolean();
        Thread pass = new Thread(() -> {
            synchronized (manager) {
                held.countDown();
                try {
                    retiredInTime.set(retired.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        doAnswer(ignored -> {
            pass.start();
            assertTrue(held.await(10, TimeUnit.SECONDS));
            return null;
        }).when(routing).unregisterAll(any(), any());

        manager.unregister("eni-0");
        retired.countDown();
        pass.join();

        assertTrue(retiredInTime.get(), "the retirement waited for the monitor");
        assertFalse(fixture.installed.get(fixture.helper(1)).contains("172.18.0.2"));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
    }

    // Catches: the observer that takes over a removal while its deletion waits for the routes, and asks for another pass.
    @Test
    void theObserverLeavesARemovalToTheDeletionThatStillWaitsForItsRoutes() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = routing(manager);
        Set<String> leaving = Set.of(fixture.helper(0), fixture.helper(1));
        when(routing.prepareNamespaceRemovals(leaving)).thenAnswer(ignored -> {
            manager.retireDnsOrigins();
            verify(fixture.lifecycle, never()).removeIfExistsStrict(anyString());
            return leaving;
        });

        manager.unregisterAll(List.of("eni-0", "eni-1"));

        verify(routing, never()).prepareNamespaceRemoval(anyString());
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
    }

    // Catches: a shutdown that leaves a removal to a deletion which the end of the process cuts short.
    @Test
    void aShutdownRemovesWhatADeletionThatStillWaitsForItsRoutesHasAskedFor() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = routing(manager);
        Set<String> leaving = Set.of(fixture.helper(0), fixture.helper(1));
        AtomicBoolean shutDown = new AtomicBoolean();
        when(routing.prepareNamespaceRemovals(leaving)).thenAnswer(ignored -> {
            manager.beginShutdown();
            manager.stopManagedContainers();
            verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
            verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
            shutDown.set(true);
            return leaving;
        });

        manager.unregisterAll(List.of("eni-0", "eni-1"));

        assertTrue(shutDown.get());
        verify(fixture.lifecycle, never()).removeIfExistsStrict(fixture.helper(2));
    }

    // Catches: a removal that nobody tries again once its deletion has given up.
    @Test
    void theObserverTriesARemovalAgainOnceItsDeletionHasFailed() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = routing(manager);
        Set<String> leaving = Set.of(fixture.helper(0), fixture.helper(1));
        when(routing.prepareNamespaceRemovals(leaving)).thenReturn(leaving);
        doThrow(new IllegalStateException("Docker is busy")).doNothing()
                .when(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        assertThrows(IllegalStateException.class, () -> manager.unregisterAll(List.of("eni-0", "eni-1")));
        verify(routing, never()).prepareNamespaceRemoval(anyString());

        manager.retireDnsOrigins();

        verify(routing).prepareNamespaceRemoval(fixture.helper(0));
        verify(fixture.lifecycle, times(2)).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
    }

    // Catches: a load balancer that is deleted and waits for the monitor as another instance's address came or went.
    @Test
    void anInterfaceThatIsDeletedDoesNotWaitBecauseTheAddressOfAnotherChanges() throws Exception {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 2; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = routing(manager);
        AtomicBoolean changed = new AtomicBoolean();
        when(routing.publicInstanceAddresses()).thenAnswer(ignored ->
                changed.get() ? Set.of("198.51.100.7") : Set.of());
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch retired = new CountDownLatch(1);
        AtomicBoolean retiredInTime = new AtomicBoolean();
        Thread pass = new Thread(() -> {
            synchronized (manager) {
                held.countDown();
                try {
                    retiredInTime.set(retired.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        doAnswer(ignored -> {
            changed.set(true);
            pass.start();
            assertTrue(held.await(10, TimeUnit.SECONDS));
            return null;
        }).when(routing).unregisterForGood(any(), any());

        manager.unregisterForGood(List.of("eni-0"));
        retired.countDown();
        pass.join();

        assertTrue(retiredInTime.get(), "the release waited for the monitor");
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
    }

    // Catches: a peer that still admits a public address which went with the routes of what left.
    @Test
    void aPublicAddressThatGoesWithTheRoutesRefreshesThePeers() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 2; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        VpcRoutingManager routing = routing(manager);
        AtomicBoolean gone = new AtomicBoolean();
        AtomicInteger readsAfterwards = new AtomicInteger();
        when(routing.publicInstanceAddresses()).thenAnswer(ignored -> {
            if (gone.get()) {
                readsAfterwards.incrementAndGet();
                return Set.of();
            }
            return Set.of("198.51.100.7");
        });
        doAnswer(ignored -> {
            gone.set(true);
            return null;
        }).when(routing).unregisterAll(any(), any());

        manager.unregister("eni-0");

        assertTrue(readsAfterwards.get() > 1, "one read compares, and the pass over the peers makes its own");
    }

    private static VpcRoutingManager routing(SecurityGroupFirewallManager manager) {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        @SuppressWarnings("unchecked")
        Instance<VpcRoutingManager> routingInstance = mock(Instance.class);
        when(routingInstance.get()).thenReturn(routing);
        manager.vpcRouting = routingInstance;
        return routing;
    }

    @Test
    void failedRouteRetirementCanBeRetriedAfterTheHelpersWereRemoved() {
        SecurityGroupFirewallPeerFixture fixture = fixture();
        SecurityGroupFirewallManager manager = fixture.manager();
        for (int index = 0; index < 3; index++) {
            manager.register(fixture.endpoint(index), fixture.helper(index), Map.of());
        }
        fixture.assertFinal(3);
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        @SuppressWarnings("unchecked")
        Instance<VpcRoutingManager> routingInstance = mock(Instance.class);
        when(routingInstance.get()).thenReturn(routing);
        manager.vpcRouting = routingInstance;
        doThrow(new IllegalStateException("Route retirement failed")).when(routing)
                .unregisterAll(eq(List.of("eni-0", "eni-1")), any());

        assertThrows(IllegalStateException.class, () -> manager.unregisterAll(List.of("eni-0", "eni-1")));

        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
        manager.unregister("eni-0");
        manager.unregister("eni-1");
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(0));
        verify(fixture.lifecycle).removeIfExistsStrict(fixture.helper(1));
        verify(fixture.lifecycle, never()).removeIfExistsStrict(fixture.helper(2));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.2"));
        assertFalse(fixture.installed.get(fixture.helper(2)).contains("172.18.0.3"));
        verify(routing).prepareNamespaceRemovals(Set.of(fixture.helper(0), fixture.helper(1)));
        verify(routing).unregisterAll(eq(List.of("eni-0")), any());
        verify(routing).unregisterAll(eq(List.of("eni-1")), any());
    }
}
