package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.HostListenerAddresses.Listener;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class HostListenerAddressesTest {

    private static final Listener PROXY = new Listener("test proxy", "floci.test.bind", "FLOCI_TEST_BIND");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);

    private HostListenerAddresses addresses(String apiHost, Set<String> hostAddresses) {
        return new HostListenerAddresses(config, () -> apiHost, detector, bridge, hostAddresses::contains);
    }

    private HostListenerAddresses addresses(String apiHost) {
        return addresses(apiHost, Set.of());
    }

    @Test
    void nativelyALoopbackApiMeansLoopbackAndTheDockerBridgeOnly() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        List<String> resolved = addresses("127.0.0.1").resolve(PROXY);

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), resolved);
        assertFalse(resolved.contains("0.0.0.0"), resolved::toString);
    }

    @Test
    void nativelyWithoutADockerBridgeItIsLoopbackAlone() {
        when(bridge.resolve()).thenReturn(Optional.empty());

        assertEquals(List.of("127.0.0.1"), addresses("localhost").resolve(PROXY));
    }

    @Test
    void nativelyTheApisOwnHostIsAddedAfterLoopback() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of("127.0.0.1", "192.0.2.5", "172.17.0.1"), addresses("192.0.2.5").resolve(PROXY));
        assertEquals(List.of("127.0.0.1", "::1", "172.17.0.1"), addresses("[::1]").resolve(PROXY));
    }

    @Test
    void nativelyAWildcardApiMeansTheSameWildcard() {
        assertEquals(List.of("0.0.0.0"), addresses("0.0.0.0").resolve(PROXY));
        assertEquals(List.of("::"), addresses("[::]").resolve(PROXY));
        verifyNoInteractions(bridge);
    }

    @Test
    void inAContainerWhoseApiListensEverywhereItIsEveryAddress() {
        when(detector.isRunningInContainer()).thenReturn(true);

        assertEquals(List.of("0.0.0.0"), addresses("0.0.0.0").resolve(PROXY));
        verifyNoInteractions(bridge);
    }

    /**
     * A {@code container} environment variable, a Flatpak terminal, a toolbox or host networking makes Floci seem to
     * run in a container. With its API on loopback it never listens everywhere: it listens where it would natively,
     * plus the addresses its Docker networks give it that this host holds.
     */
    @Test
    void inAContainerWithALoopbackApiItListensOnItsOwnAddressesOnly() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                Set.of("172.18.0.5")::contains,
                () -> Map.of("floci-net", "172.18.0.5", "other", "10.99.0.7", "host", ""));

        List<String> resolved = addresses.resolve(PROXY);

        assertEquals(List.of("127.0.0.1", "172.17.0.1", "172.18.0.5"), resolved);
        assertFalse(resolved.contains("0.0.0.0"), resolved::toString);
    }

    @Test
    void inAContainerDockerThatCannotSayLeavesTheNativeAddresses() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> true, () -> {
                    throw new IllegalStateException("not a Docker container");
                });

        assertEquals(List.of("127.0.0.1"), addresses.resolve(PROXY));
    }

    @Test
    void nativelyFlocisDockerNetworkAddressesAreNotRead() {
        when(bridge.resolve()).thenReturn(Optional.empty());
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> true, () -> {
                    throw new AssertionError("read natively");
                });

        assertEquals(List.of("127.0.0.1"), addresses.resolve(PROXY));
    }

    @Test
    void relayTargetsLeaveOutTheApisHost() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses("192.0.2.5").relayTargets(PROXY));
    }

    @Test
    void consentAloneDoesNotWidenANativeLoopbackListener() {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);

        assertEquals(List.of("127.0.0.1"), addresses("127.0.0.1").resolve(PROXY));
    }

    @Test
    void anOwnAddressHostOverrideOutsideLoopbackNeedsConsent() {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("192.0.2.10"));

        assertEquals(List.of("127.0.0.1"), addresses("127.0.0.1", Set.of("192.0.2.10")).resolve(PROXY));

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of("127.0.0.1", "192.0.2.10"),
                addresses("127.0.0.1", Set.of("192.0.2.10")).resolve(PROXY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.10", "floci.example", "0.0.0.0", "::"})
    void aHostOverrideThatIsNotAnAddressOfThisHostIsLeftOut(String override) {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        when(config.docker().hostOverride()).thenReturn(Optional.of(override));

        assertEquals(List.of("127.0.0.1"), addresses("127.0.0.1", Set.of("0.0.0.0", "::")).resolve(PROXY));
    }

    @Test
    void aLoopbackHostOverrideIsAddedOnce() {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("127.0.0.1"));

        assertEquals(List.of("127.0.0.1"), addresses("127.0.0.1").resolve(PROXY));
    }

    @Test
    void aConfiguredLoopbackAddressIsTheOneAddressEvenInAContainerWithAWildcardApi() {
        when(detector.isRunningInContainer()).thenReturn(true);

        assertEquals(List.of("::1"), addresses("0.0.0.0").resolve(Optional.of(" [::1] "), PROXY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "192.0.2.10"})
    void aConfiguredAddressOutsideLoopbackNeedsConsent(String configured) {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> addresses("127.0.0.1").resolve(Optional.of(configured), PROXY));
        assertTrue(refused.getMessage().contains("floci.test.bind (FLOCI_TEST_BIND)"), refused.getMessage());
        assertTrue(refused.getMessage().contains("test proxy"), refused.getMessage());

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of(configured), addresses("127.0.0.1").resolve(Optional.of(configured), PROXY));
    }

    @Test
    void aBlankConfiguredAddressCountsAsUnset() {
        when(bridge.resolve()).thenReturn(Optional.empty());

        assertEquals(List.of("127.0.0.1"), addresses("127.0.0.1").resolve(Optional.of("  "), PROXY));
    }

    @Test
    void resolveInetParsesEachAddress() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("172.17.0.1")),
                addresses("127.0.0.1").resolveInet(Optional.empty(), PROXY));
    }

    @Test
    void aFixedResolverAlwaysGivesItsAddresses() {
        assertEquals(List.of("127.0.0.1"), HostListenerAddresses.fixed("127.0.0.1").resolve(PROXY));
    }

    private HostListenerAddresses bridgeSide(Set<String> hostAddresses, List<String> subnets, int[] reads) {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                hostAddresses::contains, Map::of, () -> {
                    reads[0]++;
                    return subnets;
                });
        addresses.resolve(PROXY);
        return addresses;
    }

    private static InetAddress ip(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    @Test
    void aConnectionOnAnAddressOutsideTheBridgeSideIsAdmittedAtOnce() throws Exception {
        int[] reads = {0};
        HostListenerAddresses addresses = bridgeSide(Set.of(), List.of(), reads);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("127.0.0.1"), ip("192.0.2.77")));
        assertEquals(0, reads[0]);
    }

    @Test
    void onTheBridgeAddressAPeerOnADockerNetworkIsAdmittedAfterOneRead() throws Exception {
        int[] reads = {0};
        HostListenerAddresses addresses = bridgeSide(Set.of(), List.of("172.17.0.0/16", "172.20.0.0/16"), reads);

        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, addresses.verdict(ip("172.17.0.1"), ip("172.20.0.9")));
        assertTrue(addresses.admits(ip("172.17.0.1"), ip("172.20.0.9")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("172.17.0.1"), ip("172.20.0.9")));
        assertEquals(1, reads[0], "a known network needs no second read");
    }

    /** A LAN neighbour that routes the bridge address through this host reaches its socket, and is refused. */
    @Test
    void onTheBridgeAddressAPeerOnNoDockerNetworkIsRefused() throws Exception {
        int[] reads = {0};
        HostListenerAddresses addresses = bridgeSide(Set.of(), List.of("172.17.0.0/16"), reads);

        assertFalse(addresses.admits(ip("172.17.0.1"), ip("192.168.1.50")));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, addresses.verdict(ip("172.17.0.1"), ip("192.168.1.50")),
                "refused without another read for a few seconds");
        assertFalse(addresses.admits(ip("172.17.0.1"), ip("192.168.1.50")));
        assertEquals(1, reads[0], "at most one read of Docker's networks every few seconds");
    }

    @Test
    void onTheBridgeAddressLoopbackAndThisHostsOwnAddressesAreAdmitted() throws Exception {
        int[] reads = {0};
        HostListenerAddresses addresses = bridgeSide(Set.of("192.168.1.10"), List.of(), reads);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("172.17.0.1"), ip("127.0.0.1")));
        assertTrue(addresses.admits(ip("172.17.0.1"), ip("192.168.1.10")));
    }

    @Test
    void onTheBridgeAddressDockerThatCannotBeReadRefusesAStranger() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    throw new IllegalStateException("Docker is unreachable");
                });
        addresses.resolve(PROXY);

        assertFalse(addresses.admits(ip("172.17.0.1"), ip("172.20.0.9")));
    }

    @Test
    void flocisOwnDockerNetworkAddressesAreOnTheBridgeSideToo() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                Set.of("172.18.0.5")::contains, () -> Map.of("floci-net", "172.18.0.5"), () -> List.of("172.18.0.0/16"));
        addresses.resolve(PROXY);

        assertFalse(addresses.admits(ip("172.18.0.5"), ip("192.168.1.50")));
        assertTrue(addresses.admits(ip("172.18.0.5"), ip("172.18.0.9")));
    }

    @Test
    void aFixedResolverAdmitsEveryConnection() throws Exception {
        assertEquals(ConnectionAdmission.Verdict.ADMIT,
                HostListenerAddresses.fixed("127.0.0.1").verdict(ip("172.17.0.1"), ip("192.168.1.50")));
    }

    /**
     * Two VPC Lambdas, awsvpc tasks or RDS instances launched in quick succession each make a network: the second's
     * first connection must not be refused because the first's caused a read a moment ago.
     */
    @Test
    void twoNewNetworksInARowAreBothAdmitted() throws Exception {
        int[] reads = {0};
        List<String> networks = new CopyOnWriteArrayList<>(List.of("172.17.0.0/16", "10.1.0.0/24"));
        HostListenerAddresses addresses = bridgeSideOver(networks, reads);

        assertTrue(addresses.admits(ip("172.17.0.1"), ip("10.1.0.5")));
        networks.add("10.2.0.0/24");
        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, addresses.verdict(ip("172.17.0.1"), ip("10.2.0.5")),
                "a first-time peer is never refused without a read");
        assertTrue(addresses.admits(ip("172.17.0.1"), ip("10.2.0.5")));
        assertEquals(2, reads[0]);
    }

    @Test
    void aRefusedStrangerDoesNotHoldBackANewNetworksFirstPeer() throws Exception {
        int[] reads = {0};
        List<String> networks = new CopyOnWriteArrayList<>(List.of("172.17.0.0/16"));
        HostListenerAddresses addresses = bridgeSideOver(networks, reads);

        assertFalse(addresses.admits(ip("172.17.0.1"), ip("192.168.1.50")));
        networks.add("10.3.0.0/24");
        assertTrue(addresses.admits(ip("172.17.0.1"), ip("10.3.0.9")));
        assertFalse(addresses.admits(ip("172.17.0.1"), ip("192.168.1.50")), "the stranger stays refused");
        assertEquals(2, reads[0], "the repeat stranger caused no read");
    }

    @Test
    void aNetworkRegisteredAsFlociCreatesItIsAdmittedWithoutARead() throws Exception {
        int[] reads = {0};
        DockerNetworkSubnets known = new DockerNetworkSubnets();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    reads[0]++;
                    return List.of();
                }, known);
        addresses.resolve(PROXY);

        known.register(List.of("10.4.0.0/24"));

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("172.17.0.1"), ip("10.4.0.2")));
        assertEquals(0, reads[0]);
    }

    /** The Vert.x listeners ask {@link HostListenerAddresses#verdict} first, which agrees with the blocking path. */
    @Test
    void aHostAddressPeerAdmittedOnceIsAdmittedAtOnceAfter() throws Exception {
        int[] reads = {0};
        HostListenerAddresses addresses = bridgeSide(Set.of("192.168.1.10"), List.of("172.17.0.0/16"), reads);

        assertTrue(addresses.admits(ip("172.17.0.1"), ip("192.168.1.10")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("172.17.0.1"), ip("192.168.1.10")));
    }

    @Test
    void concurrentFirstTimePeersShareReads() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    reads.incrementAndGet();
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return List.of("10.5.0.0/24");
                });
        addresses.resolve(PROXY);
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Boolean>> admitted = new ArrayList<>();
        for (int peer = 1; peer <= 8; peer++) {
            String address = "10.5.0." + peer;
            admitted.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                    return addresses.admits(ip("172.17.0.1"), ip(address));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, Executors.newVirtualThreadPerTaskExecutor()));
        }
        go.countDown();
        for (CompletableFuture<Boolean> each : admitted) {
            assertTrue(each.get(10, TimeUnit.SECONDS));
        }
        assertTrue(reads.get() <= 2, "eight first-time peers shared " + reads.get() + " reads");
    }

    private HostListenerAddresses bridgeSideOver(List<String> networks, int[] reads) {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    reads[0]++;
                    return List.copyOf(networks);
                });
        addresses.resolve(PROXY);
        return addresses;
    }

    @Test
    void anAddressAListenerGuardsItselfIsOnTheBridgeSide() throws Exception {
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> List.of("172.18.0.0/16"));
        addresses.guardBridgeSide("172.18.0.1");
        addresses.guardBridgeSide("127.0.0.1");

        assertFalse(addresses.admits(ip("172.18.0.1"), ip("192.168.1.50")));
        assertTrue(addresses.admits(ip("172.18.0.1"), ip("172.18.0.7")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("127.0.0.1"), ip("192.168.1.50")),
                "loopback is never on the bridge side");
    }

    /** A Docker read that fails says nothing about the peer: it is refused this once, not for the next seconds. */
    @Test
    void aRefusalFromAFailedReadIsNotRemembered() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    if (reads.incrementAndGet() == 1) {
                        throw new IllegalStateException("Docker hiccup");
                    }
                    return List.of("10.9.0.0/24");
                });
        addresses.resolve(PROXY);

        assertFalse(addresses.admits(ip("172.17.0.1"), ip("10.9.0.5")));
        assertTrue(addresses.admits(ip("172.17.0.1"), ip("10.9.0.5")), "admitted once Docker answers");
        assertEquals(2, reads.get());
    }

    @Test
    void anAddressOfThisHostIsCheckedAgainAfterAMinute() throws Exception {
        long[] now = {0};
        Set<String> held = new HashSet<>(Set.of("192.168.1.10"));
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                held::contains, Map::of, List::of);
        addresses.nanoTime(() -> now[0]);
        addresses.resolve(PROXY);

        assertTrue(addresses.admits(ip("172.17.0.1"), ip("192.168.1.10")));
        held.clear();
        now[0] += TimeUnit.SECONDS.toNanos(59);
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip("172.17.0.1"), ip("192.168.1.10")));
        now[0] += TimeUnit.SECONDS.toNanos(2);
        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, addresses.verdict(ip("172.17.0.1"), ip("192.168.1.10")),
                "an address the host no longer holds is not admitted on an old answer");
        assertFalse(addresses.admits(ip("172.17.0.1"), ip("192.168.1.10")));
    }

    /**
     * In a container whose API listens everywhere, as the Docker images', nothing is guarded: a DNS query through a
     * published port, or one Floci cannot check without a Docker socket, is still answered.
     */
    @Test
    void inAContainerWithAWildcardApiNothingIsOnTheBridgeSide() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "0.0.0.0", detector, bridge,
                address -> false, Map::of, () -> {
                    throw new IllegalStateException("no Docker socket");
                });

        addresses.guardBridgeSide("172.18.0.5");

        assertTrue(addresses.admits(ip("172.18.0.5"), ip("192.168.65.1")));
    }

    @Test
    void inAContainerWithALoopbackApiItsOwnAddressesAreGuarded() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> List.of("172.18.0.0/16"));

        addresses.guardBridgeSide("172.18.0.5");

        assertFalse(addresses.admits(ip("172.18.0.5"), ip("192.168.1.50")));
        assertTrue(addresses.admits(ip("172.18.0.5"), ip("172.18.0.9")));
    }

    /**
     * A flood of new datagram sources, spoofed or not, shares reads at least a quarter of a second apart and holds no
     * worker.
     */
    @Test
    void datagramPeersAreLearnedInTheBackgroundWithFewReads() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    reads.incrementAndGet();
                    return List.of("10.6.0.0/24");
                });
        addresses.resolve(PROXY);
        InetAddress local = ip("172.17.0.1");

        long started = System.nanoTime();
        for (int i = 0; i < 500; i++) {
            addresses.learnInBackground(ip("198.51." + ((i >> 8) & 255) + "." + (i & 255)));
        }
        addresses.learnInBackground(ip("10.6.0.9"));
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "queuing never waits for a read");

        for (int attempt = 0; attempt < 100
                && addresses.verdict(local, ip("10.6.0.9")) != ConnectionAdmission.Verdict.ADMIT; attempt++) {
            Thread.sleep(20);
        }
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(local, ip("10.6.0.9")));
        assertTrue(reads.get() <= 2, "501 new sources caused " + reads.get() + " reads");
    }

    /**
     * A flood of new TCP peers, one after another, shares reads at least a quarter of a second apart: each waits for
     * the next read rather than starting its own, so Docker sees about four reads a second however fast they come.
     */
    @Test
    void aFloodOfNewPeersCausesAboutFourReadsASecond() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    reads.incrementAndGet();
                    return List.of("172.17.0.0/16");
                });
        addresses.resolve(PROXY);
        InetAddress local = ip("172.17.0.1");

        List<Thread> peers = new ArrayList<>();
        long started = System.nanoTime();
        for (int i = 0; i < 300; i++) {
            InetAddress stranger = ip("198.51." + ((i >> 8) & 255) + "." + (i & 255));
            peers.add(Thread.ofVirtual().start(() -> addresses.admits(local, stranger)));
            Thread.sleep(5);
        }
        for (Thread peer : peers) {
            peer.join(10_000);
        }
        double seconds = (System.nanoTime() - started) / 1e9;

        assertTrue(reads.get() <= Math.ceil(seconds * 4) + 1,
                reads.get() + " reads in " + seconds + " s for 300 new peers");
    }

    /**
     * A flood of datagram sources, spoofed by the thousand, fills its own refusal map and never pushes out the
     * refusals the blocking path made; and a full map drops only expired refusals, never every one.
     *
     * <p>Refusals last a few seconds, so the clock is the test's: each read of Docker's networks moves it by the least
     * gap between two reads, and a read in the flood waits until its wave is queued in full, so each wave costs at
     * most two reads. However slowly this machine runs the flood, it takes well under a refusal's five seconds of
     * that clock.
     */
    @Test
    void aDatagramFloodKeepsEveryRefusalItCannotReplace() throws Exception {
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        AtomicBoolean gated = new AtomicBoolean();
        Semaphore readsLetThrough = new Semaphore(0);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    if (gated.get()) {
                        readsLetThrough.acquireUninterruptibly();
                    }
                    clock.addAndGet(HostListenerAddresses.READ_GAP_NANOS);
                    return List.of("172.17.0.0/16");
                });
        addresses.nanoTime(clock::get);
        addresses.resolve(PROXY);
        InetAddress local = ip("172.17.0.1");
        InetAddress tcpStranger = ip("192.0.2.200");
        assertFalse(addresses.admits(local, tcpStranger));

        gated.set(true);
        try {
            int sent = 0;
            for (int wave = 0; wave < 5; wave++) {
                InetAddress last = null;
                for (int i = 0; i < 1000; i++, sent++) {
                    last = InetAddress.getByAddress(new byte[] {(byte) 203, (byte) (sent >> 16), (byte) (sent >> 8),
                            (byte) sent});
                    addresses.learnInBackground(last);
                }
                for (int attempt = 0; attempt < 200
                        && addresses.datagramVerdict(local, last) != ConnectionAdmission.Verdict.REFUSE; attempt++) {
                    if (readsLetThrough.hasQueuedThreads()) {
                        readsLetThrough.release();
                    }
                    Thread.sleep(10);
                }
            }
        } finally {
            gated.set(false);
            readsLetThrough.release(2);
        }

        assertTrue(clock.get() - TimeUnit.SECONDS.toNanos(100) < TimeUnit.SECONDS.toNanos(4),
                "the flood took " + (clock.get() - TimeUnit.SECONDS.toNanos(100)) + " ns of Floci's clock");
        assertEquals(ConnectionAdmission.Verdict.REFUSE, addresses.verdict(local, tcpStranger),
                "the blocking path's refusal survives the flood");
        assertEquals(ConnectionAdmission.Verdict.REFUSE,
                addresses.datagramVerdict(local, InetAddress.getByAddress(new byte[] {(byte) 203, 0, 0, 0})),
                "the first datagram source's refusal is not flushed when the map fills");
    }

    /**
     * A datagram's source can be forged, so its refusal counts for datagrams only: a spoofed datagram from an address
     * a network then takes never refuses that network's first TCP peer, which waits for a read and is admitted.
     */
    @Test
    void aSpoofedDatagramNeverRefusesALaterTcpPeerFromItsAddress() throws Exception {
        List<String> networks = new ArrayList<>(List.of("172.17.0.0/16"));
        int[] reads = {0};
        HostListenerAddresses addresses = bridgeSideOver(networks, reads);
        InetAddress local = ip("172.17.0.1");
        InetAddress spoofed = ip("10.9.0.5");

        addresses.learnInBackground(spoofed);
        for (int attempt = 0; attempt < 200
                && addresses.datagramVerdict(local, spoofed) != ConnectionAdmission.Verdict.REFUSE; attempt++) {
            Thread.sleep(10);
        }
        assertEquals(ConnectionAdmission.Verdict.REFUSE, addresses.datagramVerdict(local, spoofed),
                "the datagram path remembers its own refusal");

        networks.add("10.9.0.0/24");
        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, addresses.verdict(local, spoofed),
                "a TCP peer is not refused for a datagram's refusal");
        assertTrue(addresses.admits(local, spoofed));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(local, spoofed));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.datagramVerdict(local, spoofed));
    }

    /**
     * A learner interrupted during a read settles that batch and stops: it reads no more with the interrupt pending,
     * which an interrupt-aware Docker client would fail, and the peers still queued go to the next learner.
     */
    @Test
    void anInterruptedLearnerStopsAndLeavesTheQueueToTheNext() throws Exception {
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger readsWhileInterrupted = new AtomicInteger();
        InetAddress first = ip("10.6.0.5");
        InetAddress queued = ip("10.7.0.5");
        HostListenerAddresses[] holder = new HostListenerAddresses[1];
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    if (Thread.currentThread().isInterrupted()) {
                        readsWhileInterrupted.incrementAndGet();
                        throw new IllegalStateException("interrupted");
                    }
                    if (reads.incrementAndGet() == 1) {
                        holder[0].learnInBackground(queued);
                        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
                        Thread.currentThread().interrupt();
                        return List.of("10.6.0.0/24");
                    }
                    return List.of("10.6.0.0/24", "10.7.0.0/24");
                });
        holder[0] = addresses;
        addresses.nanoTime(clock::get);
        addresses.resolve(PROXY);
        InetAddress local = ip("172.17.0.1");

        addresses.learnInBackground(first);
        for (int attempt = 0; attempt < 200
                && addresses.datagramVerdict(local, first) != ConnectionAdmission.Verdict.ADMIT; attempt++) {
            Thread.sleep(10);
        }
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.datagramVerdict(local, first));
        for (int attempt = 0; attempt < 200
                && addresses.datagramVerdict(local, queued) != ConnectionAdmission.Verdict.ADMIT; attempt++) {
            addresses.learnInBackground(ip("10.6.0.6"));
            Thread.sleep(10);
        }

        assertEquals(0, readsWhileInterrupted.get(), "the interrupted learner read again");
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.datagramVerdict(local, queued),
                "the next learner settles the peer still queued");
    }

    /**
     * A learner that stopped with its queue full, as an interrupted one does, leaves the queue to the next: a datagram
     * arriving then starts one even though the queue has no room for its own source, and the queued sources are
     * learned.
     */
    @Test
    void aFullQueueLeftByAStoppedLearnerStillStartsTheNext() throws Exception {
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        AtomicInteger reads = new AtomicInteger();
        HostListenerAddresses[] holder = new HostListenerAddresses[1];
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    if (reads.incrementAndGet() == 1) {
                        for (int i = 0; i <= HostListenerAddresses.MAX_PENDING_PEERS; i++) {
                            try {
                                holder[0].learnInBackground(InetAddress.getByAddress(
                                        new byte[] {10, 7, (byte) (i >> 8), (byte) i}));
                            } catch (UnknownHostException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
                        Thread.currentThread().interrupt();
                        return List.of("10.6.0.0/24");
                    }
                    return List.of("10.6.0.0/24", "10.7.0.0/16");
                });
        holder[0] = addresses;
        addresses.nanoTime(clock::get);
        addresses.resolve(PROXY);
        InetAddress local = ip("172.17.0.1");
        InetAddress queued = ip("10.7.0.0");

        addresses.learnInBackground(ip("10.6.0.5"));
        for (int attempt = 0; attempt < 200
                && addresses.datagramVerdict(local, ip("10.6.0.5")) != ConnectionAdmission.Verdict.ADMIT; attempt++) {
            Thread.sleep(10);
        }
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.datagramVerdict(local, ip("10.6.0.5")));
        for (int attempt = 0; attempt < 200
                && addresses.datagramVerdict(local, queued) != ConnectionAdmission.Verdict.ADMIT; attempt++) {
            addresses.learnInBackground(ip("10.6.0.6"));
            Thread.sleep(10);
        }

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.datagramVerdict(local, queued),
                "a datagram arriving at a full queue starts the learner that drains it");
        assertEquals(2, reads.get());
    }
}
