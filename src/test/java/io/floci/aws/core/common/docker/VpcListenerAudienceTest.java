package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RepeatedWarnings;
import io.floci.aws.core.common.docker.ConnectionAdmission.Verdict;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.core.common.docker.WorkloadVpcsTest.container;
import static io.floci.aws.core.common.docker.WorkloadVpcsTest.network;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link HostListenerAddresses#forVpc}: a listener of a resource in a VPC refuses another VPC's workloads, at Floci's
 * bridge-side addresses and at any other address it listens on, a wildcard's included.
 */
@Timeout(30)
class VpcListenerAudienceTest {

    private static final VpcNetworkOwner X = new VpcNetworkOwner("111111111111", "us-east-1", "vpc-x");
    private static final VpcNetworkOwner Y = new VpcNetworkOwner("222222222222", "us-east-1", "vpc-y");
    private static final VpcResource IN_X = VpcResource.in(X, List.of("subnet-x"));
    private static final VpcResource IN_Y = VpcResource.in(Y, List.of("subnet-y"));
    /** The docker0 address, on the bridge side. */
    private static final String BRIDGE = "172.17.0.1";
    /** Floci's own address on a network, which a wildcard listener answers on and the bridge side leaves alone. */
    private static final String WILDCARD = "10.70.0.2";
    /** An address on the shared network, which is of no VPC. */
    private static final String SHARED = "172.18.0.7";
    private static final String SHARED_GATEWAY = "172.18.0.1";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final DockerNetworkSubnets known = new DockerNetworkSubnets();
    private final AtomicInteger networkReads = new AtomicInteger();
    private final AtomicInteger containerReads = new AtomicInteger();
    /** The networks Docker lists; a read registers their owners, and those {@link #onRead} registers itself. */
    private final List<Network> networks = new ArrayList<>();
    private final List<Container> running = new ArrayList<>();
    private Runnable onRead = () -> {};
    private RoutedVpcs routed = RoutedVpcs.NONE;
    private final Groups groups = new Groups();
    private final AtomicLong clock = new AtomicLong(System.nanoTime());
    private final AtomicLong warningClock = new AtomicLong(1_000_000_000L);

    /** Security groups that let in who a test says, and keep what they are asked. */
    private static final class Groups implements ResourceSecurityGroups {

        private final List<String> asked = new ArrayList<>();
        private final Set<String> admittedAt = new HashSet<>();
        private final List<Optional<WorkloadGroups>> told = new ArrayList<>();
        private boolean readsContainer;
        private boolean enforced;
        private RuntimeException failure;

        @Override
        public boolean enforced() {
            return enforced;
        }

        @Override
        public Optional<String> refusal(VpcResource.Place place, VpcNetworkOwner peerVpc, InetAddress peer,
                                        InetAddress addressInVpc, Supplier<Optional<WorkloadGroups>> container) {
            String resource = place.ingress().resource();
            if (readsContainer) {
                told.add(container.get());
            }
            asked.add(resource + " of " + peer.getHostAddress() + " at "
                    + (addressInVpc == null ? "?" : addressInVpc.getHostAddress()) + " in " + peerVpc.vpcId());
            if (failure != null) {
                throw failure;
            }
            return admittedAt.contains(resource) ? Optional.empty() : Optional.of(resource + " admits none");
        }
    }

    private static VpcResource behind(VpcResource resource, String name) {
        return resource.behind(new VpcResource.Ingress(name, X.accountId(), List.of("sg-1"), 443));
    }

    @BeforeEach
    void networks() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(bridge.resolve()).thenReturn(Optional.of(BRIDGE));
        known.ownerReader(network -> switch (network.getName()) {
            case "net-x" -> Optional.of(X);
            case "net-y" -> Optional.of(Y);
            case "another-flocis" -> Optional.of(VpcNetworkOwner.UNKNOWN);
            default -> Optional.empty();
        });
        networks.add(network("shared", "172.18.0.0/16", SHARED_GATEWAY));
        networks.add(network("net-x", "10.70.0.0/16", "10.70.0.1"));
        networks.add(network("net-y", "10.80.0.0/16", "10.80.0.1"));
        networks.add(network("another-flocis", "10.82.0.0/16", "10.82.0.1"));
    }

    private HostListenerAddresses addresses(Set<String> hostAddresses) {
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                hostAddresses::contains, Map::of, () -> {
                    networkReads.incrementAndGet();
                    onRead.run();
                    known.registerOwners(List.copyOf(networks), clock.get());
                    return networks.stream().flatMap(network -> BridgeGatewayRelay.subnetsOfCreated(network).stream())
                            .toList();
                }, known, () -> {
                    containerReads.incrementAndGet();
                    return List.copyOf(running);
                }, Optional::empty, List.of(), (peer, peerVpc, place) -> routed.reachesBothWays(peer, peerVpc, place),
                groups);
        addresses.guardBridgeSide(BRIDGE);
        return addresses;
    }

    private ConnectionAdmission listener(Supplier<VpcResource> resource) {
        return addresses(Set.of()).forVpc(resource);
    }

    private void registerVpcNetworks() {
        known.register(List.of("10.70.0.0/16", "10.80.0.0/16", "10.82.0.0/16"));
        known.registerOwned("net-x", X, List.of("10.70.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        known.registerOwned("another-flocis", VpcNetworkOwner.UNKNOWN, List.of("10.82.0.0/16"));
    }

    @Test
    void aPeerOnTheResourcesOwnVpcsNetworkIsAdmittedWithoutARead() {
        registerVpcNetworks();
        ConnectionAdmission admission = listener(() -> IN_X);

        assertTrue(admission.admits(ip(BRIDGE), ip("10.70.1.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.70.1.5")));
        assertEquals(0, networkReads.get() + containerReads.get());
    }

    // Catches: the bridge gateway relay's address, a loopback one, taken for this host's own.
    @Test
    void aContainerThatComesThroughTheRelayIsNoClientOnThisHost() {
        ConnectionAdmission admission = listener(() -> IN_X);
        assertTrue(admission.admits(ip("127.0.0.1"), ip("127.0.0.1")));
        assertEquals(ConnectionAdmission.Verdict.REFUSE,
                admission.verdict(ip("127.0.0.1"), ip(BridgeGatewayRelay.ADDRESS)));
        assertFalse(admission.admits(ip("127.0.0.1"), ip(BridgeGatewayRelay.ADDRESS)));
    }

    // Catches: a listener of X's that another VPC's workload reaches, at docker0 or at Floci's address on its own
    // network, where the bridge-side guard alone admits it.
    @Test
    void aPeerOnAnotherVpcsNetworkIsRefusedWhicheverAddressOfFlociItDialled() {
        registerVpcNetworks();
        HostListenerAddresses addresses = addresses(Set.of());
        ConnectionAdmission admission = addresses.forVpc(() -> IN_X);

        for (String local : List.of(WILDCARD, BRIDGE)) {
            assertEquals(Verdict.ADMIT, addresses.verdict(ip(local), ip("10.80.1.5")), local);
            assertFalse(admission.admits(ip(local), ip("10.80.1.5")), local);
        }
    }

    // Catches: a function in VPC Y admitted to X's listeners because it dials from the network Floci's containers
    // share, or refused by its own VPC's.
    @Test
    void aWorkloadInAVpcIsJudgedByItsVpcFromTheSharedNetworkToo() {
        running.add(container("fn", Map.of("shared", SHARED), madeByFloci(Y)));

        assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(SHARED)));
        assertFalse(listener(() -> IN_X).admits(ip(BRIDGE), ip(SHARED)));
        assertTrue(listener(() -> IN_Y).admits(ip(WILDCARD), ip(SHARED)));

        running.set(0, container("task", Map.of("shared", SHARED, "net-y", "10.80.1.5"), madeByFloci(null)));

        assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(SHARED)));
        assertTrue(listener(() -> IN_Y).admits(ip(WILDCARD), ip(SHARED)));
    }

    // Isolated address spaces: two VPCs of one range, whose Docker networks have transport ranges of their own.
    // Catches: their workloads mixed up, or refused by their own VPC's listeners.
    @Test
    void vpcsWithAddressSpacesOfTheirOwnAreToldApartByTheirTransportNetworks() {
        networks.set(1, network("net-x", "172.30.0.0/24", "172.30.0.1"));
        networks.set(2, network("net-y", "172.30.1.0/24", "172.30.1.1"));
        running.add(container("helper", Map.of("shared", SHARED, "net-y", "172.30.1.5"),
                madeByFloci(VpcNetworkOwner.UNKNOWN)));

        for (String address : List.of(SHARED, "172.30.1.5")) {
            assertTrue(listener(() -> IN_Y).admits(ip(WILDCARD), ip(address)), address);
            assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(address)), address);
        }
    }

    // Catches: a workload in a VPC Docker has no network for, as when the network could not be made, taken for one in
    // none, or refused by its own VPC's listeners.
    @Test
    void aVpcWithoutANetworkIsToldByItsWorkloadsLabel() throws Exception {
        networks.remove(2);
        running.add(container("fn", Map.of("shared", SHARED), madeByFloci(Y)));
        List<String> asked = new ArrayList<>();
        routed = (peer, peerVpc, place) -> {
            asked.add(peer + " in " + peerVpc.vpcId() + " to " + place.vpc().vpcId());
            return false;
        };

        assertTrue(listener(() -> IN_Y).admits(ip(WILDCARD), ip(SHARED)));
        assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(SHARED)));
        assertEquals(List.of("null in vpc-y to vpc-x"), asked, "its address in its VPC is not known");
    }

    // Pins the documented deviation: a container in no VPC reaches a resource in a VPC as Floci's host does.
    @Test
    void aContainerInNoVpcIsAdmitted() {
        running.add(container("web", Map.of("shared", SHARED), madeByFloci(null)));
        assertTrue(listener(() -> IN_X).admits(ip(BRIDGE), ip(SHARED)));

        running.set(0, container("compose", Map.of("shared", SHARED), Map.of()));
        assertTrue(listener(() -> IN_X).admits(ip(BRIDGE), ip(SHARED)));
    }

    // Catches: a container Floci made whose VPC cannot be told admitted as one in no VPC.
    @Test
    void aContainerWhoseVpcCannotBeToldIsRefused() {
        routed = (peer, peerVpc, place) -> true;
        running.add(container("older", Map.of("shared", SHARED), Map.of(FlociLabels.MANAGED, "true")));
        assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(SHARED)));

        running.set(0, container("untold", Map.of("shared", SHARED), madeByFloci(VpcNetworkOwner.UNKNOWN)));
        assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(SHARED)));
    }

    // Catches: an address decided from the container that had it before.
    @Test
    void anAddressAnotherContainerTookOverIsJudgedByThatContainer() {
        running.add(container("first", Map.of("shared", SHARED), madeByFloci(X)));
        ConnectionAdmission admission = listener(() -> IN_X);
        assertTrue(admission.admits(ip(WILDCARD), ip(SHARED)));

        running.set(0, container("second", Map.of("shared", SHARED), madeByFloci(Y)));
        assertFalse(admission.admits(ip(WILDCARD), ip(SHARED)));

        running.clear();
        assertFalse(admission.admits(ip(WILDCARD), ip(SHARED)));
    }

    @Test
    void aPeerIsRefusedWhenTheRunningContainersCannotBeListed() {
        ConnectionAdmission admission = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> {
                    known.registerOwners(networks, System.nanoTime());
                    return List.of("172.18.0.0/16");
                }, known, () -> {
                    throw new IllegalStateException("Docker is not answering");
                }, Optional::empty, List.of(), RoutedVpcs.NONE, groups).forVpc(() -> IN_X);

        assertFalse(admission.admits(ip(WILDCARD), ip(SHARED)));
    }

    @Test
    void aResourceReachableFromTheInternetAdmitsAsTheBridgeSideGuardDoes() {
        registerVpcNetworks();
        running.add(container("fn", Map.of("shared", SHARED), madeByFloci(Y)));
        ConnectionAdmission admission = listener(() -> null);

        assertTrue(admission.admits(ip(BRIDGE), ip("10.80.1.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip(SHARED)));
        assertFalse(admission.admits(ip(BRIDGE), ip("192.0.2.40")));
    }

    // Catches: a resource whose VPC cannot be told, or whose service fails to tell, taken for one anyone reaches, or
    // for one in the VPC of a network that cannot be told either.
    @Test
    void aResourceWhoseVpcCannotBeToldAdmitsNoPeerInAVpc() {
        registerVpcNetworks();
        routed = (peer, peerVpc, place) -> true;
        running.add(container("fn", Map.of("shared", SHARED), madeByFloci(Y)));
        Supplier<VpcResource> fails = () -> {
            throw new IllegalStateException("store is down");
        };
        List<Supplier<VpcResource>> untold = List.of(() -> VpcResource.UNKNOWN, fails,
                () -> VpcResource.in(VpcNetworkOwner.UNKNOWN, List.of()),
                () -> VpcResource.in(new VpcNetworkOwner("222222222222", "", "vpc-y"), List.of()));
        for (Supplier<VpcResource> resource : untold) {
            ConnectionAdmission admission = listener(resource);

            for (String peer : List.of("10.80.1.5", "10.82.1.5", SHARED)) {
                assertFalse(admission.admits(ip(WILDCARD), ip(peer)), peer);
            }
            assertTrue(admission.admits(ip(WILDCARD), ip("192.0.2.40")));
            assertTrue(admission.admits(ip(WILDCARD), ip(SHARED_GATEWAY)));
        }
    }

    @Test
    void aPeerOnANetworkWhoseVpcCannotBeToldIsRefusedWhateverTheRoutes() {
        registerVpcNetworks();
        routed = (peer, peerVpc, place) -> true;

        assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip("10.82.1.5")));
        assertFalse(listener(() -> IN_X).admits(ip(BRIDGE), ip("10.82.1.5")));
    }

    // Catches: a service that records no VPC, as MemoryDB, opened to every account, or to a peer whose VPC is not told.
    @ParameterizedTest
    @CsvSource({"111111111111, us-east-1, true", "222222222222, us-east-1, false", "111111111111, eu-west-1, false",
            "'', '', false"})
    void aResourceInAnyVpcOfItsAccountAndRegionAdmitsThoseAlone(String account, String region, boolean admitted) {
        VpcNetworkOwner peerVpc = new VpcNetworkOwner(account, region, account.isEmpty() ? "" : "vpc-any");
        running.add(container("fn", Map.of("shared", SHARED), madeByFloci(peerVpc)));
        known.registerOwned("net-any", peerVpc, List.of("10.85.0.0/16"));
        ConnectionAdmission admission = listener(() -> VpcResource.inAnyVpcOf("111111111111", "us-east-1"));

        assertEquals(admitted, admission.admits(ip(WILDCARD), ip("10.85.0.5")));
        assertEquals(admitted, admission.admits(ip(WILDCARD), ip(SHARED)));
    }

    // Catches: the listeners of the VPC with the smaller of two overlapping ranges taking the other VPC's workloads.
    @Test
    void aPeerInTheRangesOfTwoVpcsNetworksReachesNeithersListenersUntilAReadSettlesIt() {
        known.registerOwned("net-x", X, List.of("10.70.0.0/16"));
        known.registerOwned("gone", Y, List.of("10.70.0.0/20"));
        HostListenerAddresses addresses = addresses(Set.of());
        onRead = () -> {
            throw new IllegalStateException("Docker is not answering");
        };

        assertFalse(addresses.forVpc(() -> IN_X).admits(ip(WILDCARD), ip("10.70.3.5")));
        assertFalse(addresses.forVpc(() -> IN_Y).admits(ip(WILDCARD), ip("10.70.3.5")));

        clock.set(System.nanoTime());
        onRead = () -> {};

        assertTrue(addresses.forVpc(() -> IN_X).admits(ip(WILDCARD), ip("10.70.3.5")));
        assertFalse(addresses.forVpc(() -> IN_Y).admits(ip(WILDCARD), ip("10.70.3.5")));
    }

    // Catches: a load balancer made internal, or a database made public, judged as it was when its listener opened.
    @Test
    void theResourceIsAskedOnEachConnection() {
        registerVpcNetworks();
        AtomicReference<VpcResource> resource = new AtomicReference<>(IN_X);
        ConnectionAdmission admission = listener(resource::get);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.1.5")));

        resource.set(null);
        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));

        resource.set(IN_Y);
        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
    }

    // Catches: a store or Docker read on the event loop, where the verdict is asked for.
    @Test
    void theVerdictAsksNeitherTheResourceNorDocker() {
        registerVpcNetworks();
        ConnectionAdmission admission = listener(() -> {
            throw new AssertionError("asked for the resource");
        });

        for (String peer : List.of("10.70.1.5", "10.80.1.5", SHARED, "192.0.2.40")) {
            assertEquals(Verdict.READ_DOCKER, admission.verdict(ip(WILDCARD), ip(peer)), peer);
        }
        assertEquals(Verdict.ADMIT, admission.verdict(ip(BRIDGE), ip("127.0.0.1")));
        assertEquals(0, networkReads.get() + containerReads.get());
    }

    // Pins the documented limit: Docker's proxy dials a published port's client on from the gateway, a developer's on
    // this host as well as a container's on another network, so the two cannot be told apart.
    @Test
    void theGatewayOfADockerNetworkIsAdmittedAndItsOtherAddressesAreNot() {
        registerVpcNetworks();
        ConnectionAdmission admission = listener(() -> IN_X);

        assertTrue(admission.admits(ip(WILDCARD), ip(SHARED_GATEWAY)));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.0.1")));
        assertEquals(Verdict.ADMIT, admission.verdict(ip(WILDCARD), ip(SHARED_GATEWAY)));
        assertEquals(0, containerReads.get());
        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.0.2")));
        assertFalse(admission.admits(ip(WILDCARD), ip("172.18.0.2")));
    }

    // Pins the documented rule: an address on no Docker network known is where a client outside Docker connects to a
    // published port from, and the bridge-side guard still refuses it on the bridge side.
    @Test
    void anAddressOnNoKnownDockerNetworkIsAdmittedExceptOnTheBridgeSide() {
        ConnectionAdmission admission = listener(() -> IN_X);

        assertTrue(admission.admits(ip(WILDCARD), ip("192.0.2.40")));
        int afterFirst = networkReads.get();

        assertEquals(Verdict.ADMIT, admission.verdict(ip(WILDCARD), ip("192.0.2.40")));
        assertEquals(afterFirst, networkReads.get());
        assertFalse(admission.admits(ip(BRIDGE), ip("192.0.2.40")));
    }

    // Catches: a container that dials Floci's link-local address on its bridge taken for a client outside Docker.
    @Test
    void aLinkLocalAddressIsRefusedUnlessItIsThisHosts() {
        for (String peer : List.of("fe80::42:acff:fe12:7", "169.254.10.5")) {
            assertFalse(listener(() -> IN_X).admits(ip(WILDCARD), ip(peer)), peer);
            assertTrue(listener(() -> null).admits(ip(WILDCARD), ip(peer)), "a public resource, from " + peer);
        }

        ConnectionAdmission onItsHost = addresses(Set.of("169.254.10.5")).forVpc(() -> IN_X);
        assertTrue(onItsHost.admits(ip(WILDCARD), ip("169.254.10.5")));
    }

    // Catches: an address taken for one outside Docker after a network that holds it was made.
    @Test
    void anAddressOutsideDockerIsPlacedAgainOnceANetworkHoldsIt() {
        HostListenerAddresses addresses = addresses(Set.of());
        ConnectionAdmission admission = addresses.forVpc(() -> IN_X);
        assertTrue(admission.admits(ip(WILDCARD), ip("10.90.0.5")));

        known.registerOwned("net-new", Y, List.of("10.90.0.0/16"));

        assertEquals(Verdict.READ_DOCKER, admission.verdict(ip(WILDCARD), ip("10.90.0.5")));
        assertFalse(admission.admits(ip(WILDCARD), ip("10.90.0.5")));

        known.unregisterOwned("net-new");
        assertTrue(admission.admits(ip(WILDCARD), ip("10.90.0.5")));
        known.register(List.of("10.90.0.0/16"));
        assertEquals(Verdict.READ_DOCKER, admission.verdict(ip(WILDCARD), ip("10.90.0.5")));
    }

    // Catches: a VPC's subnet known from a read or a placement before its owner was told, taken for no VPC's.
    @Test
    void aSubnetKnownWithoutItsOwnerIsReadForBeforeItsPeersArePlaced() {
        known.register(List.of("10.80.0.0/16"));
        ConnectionAdmission admission = listener(() -> IN_X);

        assertEquals(Verdict.READ_DOCKER, admission.verdict(ip(BRIDGE), ip("10.80.0.5")));
        assertFalse(admission.admits(ip(BRIDGE), ip("10.80.0.5")));
        assertEquals(1, networkReads.get());
    }

    @Test
    void aPeerIsRefusedWhileNothingTellsWhichVpcANetworkCarries() {
        ConnectionAdmission admission = listener(() -> IN_X);
        known.ownerReader(null);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.93.0.5")));

        known.ownerReader(network -> Optional.empty());

        assertTrue(admission.admits(ip(WILDCARD), ip("10.93.0.5")));
    }

    // Catches: a peer admitted on a read that started before anything could tell the networks' VPCs, which registered
    // none, because something can by the time it ends.
    @Test
    void aReadThatStartedBeforeAnythingToldVpcsPlacesNoPeer() {
        ConnectionAdmission admission = listener(() -> IN_X);
        known.ownerReader(null);
        onRead = () -> known.ownerReader(network -> Optional.empty());

        assertFalse(admission.admits(ip(WILDCARD), ip("10.94.0.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.94.0.5")));
    }

    // Catches: a peer admitted although nothing could tell whether it is on another VPC's network, where the
    // bridge-side guard alone admits it at a wildcard.
    @Test
    void aPeerIsRefusedWhenDockersNetworksCannotBeReadToPlaceIt() {
        onRead = () -> {
            throw new IllegalStateException("Docker is not answering");
        };
        HostListenerAddresses addresses = addresses(Set.of());

        assertTrue(addresses.admits(ip(WILDCARD), ip("10.99.0.5")));
        assertFalse(addresses.forVpc(() -> IN_X).admits(ip(WILDCARD), ip("10.99.0.5")));
    }

    // Catches: a process on this host refused because its own address is a VPC network's gateway, natively the host's.
    @Test
    void anAddressOfThisHostIsAdmittedWithoutARead() {
        registerVpcNetworks();
        ConnectionAdmission admission = addresses(Set.of("192.168.1.10", "10.80.0.1")).forVpc(() -> IN_X);

        for (String host : List.of("192.168.1.10", "10.80.0.1")) {
            assertTrue(admission.admits(ip(WILDCARD), ip(host)));
            assertEquals(Verdict.ADMIT, admission.verdict(ip(WILDCARD), ip(host)));
        }
        assertEquals(0, networkReads.get());
    }

    @Test
    void anotherVpcIsAdmittedOnlyWhenItsRoutesReachTheResourceBothWays() {
        registerVpcNetworks();
        List<InetAddress> asked = new ArrayList<>();
        AtomicReference<Boolean> routes = new AtomicReference<>(true);
        routed = (peer, peerVpc, place) -> {
            asked.add(peer);
            return peerVpc.equals(Y) && place.equals(IN_X.places().getFirst()) && routes.get();
        };
        running.add(container("fn", Map.of("shared", SHARED), madeByFloci(Y)));
        ConnectionAdmission admission = listener(() -> IN_X);

        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
        assertEquals(ip("10.80.1.5"), asked.getLast());
        // On the shared network alone, only its VPC is known.
        assertTrue(admission.admits(ip(WILDCARD), ip(SHARED)));
        assertNull(asked.getLast());
        running.set(0, container("task", Map.of("shared", SHARED, "net-y", "10.80.1.6"), madeByFloci(Y)));
        assertTrue(admission.admits(ip(WILDCARD), ip(SHARED)));
        assertEquals(ip("10.80.1.6"), asked.getLast());

        routes.set(false);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
        assertFalse(admission.admits(ip(WILDCARD), ip(SHARED)));
    }

    @Test
    void routesThatCannotBeReadAdmitNoOtherVpc() {
        registerVpcNetworks();
        routed = (peer, peerVpc, place) -> {
            throw new IllegalStateException("store is down");
        };
        ConnectionAdmission admission = listener(() -> IN_X);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.70.1.5")));
    }

    // An RDS proxy has endpoints in other VPCs than its own.
    @Test
    void aResourceInTwoVpcsAdmitsTheWorkloadsOfBoth() {
        registerVpcNetworks();
        ConnectionAdmission admission = listener(() -> IN_X.and(IN_Y));

        assertTrue(admission.admits(ip(WILDCARD), ip("10.70.1.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
        assertFalse(admission.admits(ip(WILDCARD), ip("10.82.1.5")));
    }

    // Catches: a range Docker handed to Y's network after X's was removed still reaching X's listeners, or no
    // longer reaching Y's.
    @Test
    void aRangeAnotherVpcsNetworkTookOverIsThatVpcsAlone() {
        known.registerOwned("old-x", X, List.of("10.80.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        HostListenerAddresses addresses = addresses(Set.of());
        known.unregisterOwned("old-x");

        assertFalse(addresses.forVpc(() -> IN_X).admits(ip(WILDCARD), ip("10.80.0.9")));
        assertTrue(addresses.forVpc(() -> IN_Y).admits(ip(WILDCARD), ip("10.80.0.9")));
    }

    // Catches: a label told apart from the VPC networks it stands for refusing what they would not, once VPCs have no
    // networks of their own.
    @Test
    void whileVpcsHaveNoNetworksTheBridgeSideGuardAloneHolds() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        HostListenerAddresses addresses = addresses(Set.of());

        assertSame(addresses, addresses.forVpc(() -> VpcResource.UNKNOWN));

        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(true);

        assertSame(addresses, addresses.forVpc(() -> VpcResource.UNKNOWN));
    }

    // Catches: a flood of connections to a VPC's listeners that ties up a thread each while Docker does not answer.
    @Test
    void pastAFewConnectionsWaitingTheRestAreRefused() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        onRead = () -> {
            try {
                go.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        ConnectionAdmission admission = listener(() -> IN_X);
        AtomicInteger admitted = new AtomicInteger();
        List<Thread> waiting = new ArrayList<>();
        for (int i = 0; i < HostListenerAddresses.MAX_WAITING_FOR_VPC; i++) {
            waiting.add(Thread.ofVirtual().start(() -> {
                if (admission.admits(ip(WILDCARD), ip("192.0.2.40"))) {
                    admitted.incrementAndGet();
                }
            }));
        }
        for (Thread thread : waiting) {
            while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
                Thread.onSpinWait();
            }
        }

        assertFalse(admission.admits(ip(WILDCARD), ip("192.0.2.41")));

        go.countDown();
        for (Thread thread : waiting) {
            thread.join();
        }
        assertEquals(HostListenerAddresses.MAX_WAITING_FOR_VPC, admitted.get());
    }

    private Map<String, String> madeByFloci(VpcNetworkOwner vpc) {
        return Map.of(FlociLabels.MANAGED, "true", WorkloadVpcLabel.KEY, WorkloadVpcLabel.of(config, vpc));
    }

    private static InetAddress ip(String literal) {
        return InetAddress.ofLiteral(literal);
    }

    private VpcListenerAudience audience(Supplier<VpcResource> resource) {
        return new VpcListenerAudience(addresses(Set.of()), resource, new RepeatedWarnings<>(warningClock::get));
    }

    private static List<String> warningsOf(Runnable action) {
        return LogCapture.warnings(LogCapture.captureFromThisThread(VpcListenerAudience.class, action));
    }

    // Catches: a connection refused between two VPCs that leaves nothing in the log above debug.
    @Test
    void aConnectionRefusedBetweenVpcsIsAWarningNamingTheAddressesAndTheVpcs() {
        registerVpcNetworks();
        VpcListenerAudience audience = audience(() -> IN_X);

        List<String> warnings = warningsOf(() -> assertFalse(audience.admits(ip(WILDCARD), 4566, ip("10.80.1.5"))));

        assertEquals(List.of("Refused a connection from 10.80.1.5 (in vpc-y of account 222222222222 in us-east-1) to "
                + "10.70.0.2:4566 (in vpc-x of account 111111111111 in us-east-1): the two VPCs do not reach one "
                + "another"), warnings);
    }

    @Test
    void aConnectionWhosePortIsNotKnownIsNamedByItsListenersAddressAlone() {
        registerVpcNetworks();
        VpcListenerAudience audience = audience(() -> IN_X);

        List<String> warnings = warningsOf(() -> assertFalse(audience.admits(ip(WILDCARD), ip("10.80.1.5"))));

        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains(" to 10.70.0.2 (in vpc-x"), warnings.getFirst());
    }

    // Catches: one workload that keeps trying setting the rate Floci's log grows at.
    @Test
    void aWorkloadThatKeepsTryingIsOneWarningAMinutePerListenerAndTheNextCountsTheRest() {
        registerVpcNetworks();
        VpcListenerAudience audience = audience(() -> IN_X);

        List<String> burst = warningsOf(() -> {
            for (int attempt = 0; attempt < 500; attempt++) {
                assertFalse(audience.admits(ip(WILDCARD), 4566, ip("10.80.1.5")));
            }
        });
        assertEquals(1, burst.size(), burst.toString());
        assertFalse(burst.getFirst().contains("more since"), burst.getFirst());

        List<String> elsewhere = warningsOf(() -> {
            assertFalse(audience.admits(ip(WILDCARD), 5432, ip("10.80.1.5")));
            assertFalse(audience.admits(ip(BRIDGE), 4566, ip("10.80.1.5")));
            assertFalse(audience.admits(ip(WILDCARD), 4566, ip("10.80.1.6")));
        });
        assertEquals(3, elsewhere.size(), "another port, another address of Floci's, another workload: each its own");

        warningClock.addAndGet(RepeatedWarnings.WINDOW.toNanos());
        List<String> next = warningsOf(() -> assertFalse(audience.admits(ip(WILDCARD), 4566, ip("10.80.1.5"))));
        assertEquals(1, next.size());
        assertTrue(next.getFirst().endsWith(" (and 499 more since the previous warning)"), next.getFirst());
    }

    // Catches: a line that carries what someone else wrote, such as a line break in a VPC's id, into the log.
    @Test
    void aVpcsIdIsLoggedAsOneLine() {
        registerVpcNetworks();
        VpcNetworkOwner forged = new VpcNetworkOwner("111111111111", "us-east-1", "vpc-x\r\n2026 WARN forged\u2028");
        VpcListenerAudience audience = audience(() -> VpcResource.in(forged, List.of()));

        List<String> warnings = warningsOf(() -> assertFalse(audience.admits(ip(WILDCARD), 4566, ip("10.80.1.5"))));

        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("(in vpc-x2026 WARN forged of account"), warnings.getFirst());
        assertFalse(warnings.getFirst().contains("\n") || warnings.getFirst().contains("\r"), warnings.getFirst());
    }

    // Catches: a resource's security groups that decide on nobody, that are asked where nothing enforces them, or that
    // shut out the peers in no VPC, which have no group and no address there.
    @Test
    void whereTheyAreEnforcedTheResourcesSecurityGroupsDecideOnThePeersItsVpcLetsThrough() {
        registerVpcNetworks();
        VpcListenerAudience audience = audience(() -> behind(IN_X, "db"));
        assertTrue(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5")));
        assertEquals(List.of(), groups.asked, "nothing enforces security groups");

        groups.enforced = true;
        assertFalse(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5")));
        groups.admittedAt.add("db");
        assertTrue(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5")));
        assertFalse(audience.admits(ip(WILDCARD), 443, ip("10.80.1.5")), "its VPC still does not reach it");
        assertEquals(List.of("db of 10.70.1.5 at 10.70.1.5 in vpc-x", "db of 10.70.1.5 at 10.70.1.5 in vpc-x"),
                groups.asked);

        groups.asked.clear();
        groups.admittedAt.clear();
        running.add(container("plain", Map.of("shared", SHARED), madeByFloci(null)));
        for (String inNoVpc : List.of("127.0.0.1", "192.0.2.40", "10.70.0.1", SHARED_GATEWAY, SHARED)) {
            assertTrue(audience.admits(ip(WILDCARD), 443, ip(inNoVpc)), inNoVpc);
        }
        assertEquals(Set.of(), groups.asked.stream().filter(asked -> !asked.contains("10.70.0.1 ")).collect(
                Collectors.toSet()), "the gateway of a VPC's network is a client on this host");
        assertTrue(audience(() -> IN_X).admits(ip(WILDCARD), 443, ip("10.70.1.5")), "one that names no group");
    }

    // Catches: a function that dials from the network Floci's containers share judged by that address, which is none in
    // its VPC.
    @Test
    void aWorkloadOnTheSharedNetworkIsAskedAboutByItsAddressInItsVpc() {
        groups.enforced = true;
        running.add(container("task", Map.of("shared", SHARED, "net-x", "10.70.1.5"), madeByFloci(null)));
        audience(() -> behind(IN_X, "db")).admits(ip(WILDCARD), 443, ip(SHARED));

        running.set(0, container("fn", Map.of("shared", SHARED), madeByFloci(X)));
        audience(() -> behind(IN_X, "db")).admits(ip(WILDCARD), 443, ip(SHARED));

        assertEquals(List.of("db of 172.18.0.7 at 10.70.1.5 in vpc-x", "db of 172.18.0.7 at ? in vpc-x"), groups.asked);
    }

    // Catches: a job on its VPC's own network whose groups nothing else knows judged as one of none, or Docker read for
    // a workload that is known, for each place it reaches the resource in, or for a client on this host.
    @Test
    void whatAWorkloadsContainerTellsOfItsSecurityGroupsIsReadOnceAndOnlyWhenAsked() {
        registerVpcNetworks();
        groups.enforced = true;
        WorkloadGroups jobs = WorkloadGroups.of(X.accountId(), List.of("sg-job"));
        running.add(container("job", Map.of("net-x", "10.70.1.5"), Map.of(FlociLabels.MANAGED, "true",
                WorkloadVpcLabel.KEY, WorkloadVpcLabel.ofTold(config, new ContainerVpcSource.Told(X, jobs)))));
        VpcListenerAudience audience = audience(() -> behind(IN_X, "db").and(behind(IN_X, "endpoint")));

        assertFalse(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5")));
        assertEquals(0, containerReads.get());

        groups.readsContainer = true;
        assertFalse(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5")));
        assertEquals(List.of(Optional.of(jobs), Optional.of(jobs)), groups.told);
        assertEquals(1, containerReads.get());

        assertTrue(audience.admits(ip(WILDCARD), 443, ip("10.70.0.1")), "the network's gateway");
        assertEquals(1, containerReads.get());
    }

    // Catches: a workload that comes by an endpoint judged by the groups of the resource behind it, or one of a VPC
    // routed to the resource's judged by none.
    @Test
    void theSecurityGroupsWhereAWorkloadReachesTheResourceDecideAndOneOfThemIsEnough() {
        registerVpcNetworks();
        groups.enforced = true;
        VpcResource resource = behind(IN_X, "db").and(behind(IN_Y, "endpoint-1")).and(behind(IN_Y, "endpoint-2"));
        groups.admittedAt.add("endpoint-2");

        assertTrue(audience(() -> resource).admits(ip(WILDCARD), 443, ip("10.80.1.5")));
        assertFalse(audience(() -> resource).admits(ip(WILDCARD), 443, ip("10.70.1.5")));
        assertEquals(List.of("endpoint-1 of 10.80.1.5 at 10.80.1.5 in vpc-y",
                "endpoint-2 of 10.80.1.5 at 10.80.1.5 in vpc-y", "db of 10.70.1.5 at 10.70.1.5 in vpc-x"),
                groups.asked);

        routed = (peer, peerVpc, place) -> true;
        assertFalse(audience(() -> behind(IN_X, "db")).admits(ip(WILDCARD), 443, ip("10.80.1.5")), "a peered VPC's");
        groups.admittedAt.add("db");
        assertTrue(audience(() -> behind(IN_X, "db")).admits(ip(WILDCARD), 443, ip("10.80.1.5")));
    }

    // Catches: a rule taken away that cuts connections a workload's own firewall leaves open, or that the next
    // connection still passes by.
    @Test
    void aConnectionLetInStaysWhileItIsOpenAndTheNextIsDecidedAnew() {
        registerVpcNetworks();
        groups.enforced = true;
        groups.admittedAt.add("db");
        VpcListenerAudience audience = audience(() -> behind(IN_X, "db"));
        Object open = new Object();
        assertTrue(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5"), open));

        groups.admittedAt.clear();

        assertTrue(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5"), open));
        assertFalse(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5"), new Object()));
        assertFalse(audience.admits(ip(WILDCARD), 443, ip("10.70.1.5")), "one that is not known");
    }

    @Test
    void aFailureToReadTheSecurityGroupsRefuses() {
        registerVpcNetworks();
        groups.enforced = true;
        groups.failure = new IllegalStateException("no EC2");

        List<String> warnings = warningsOf(() -> assertFalse(
                audience(() -> behind(IN_X, "db")).admits(ip(WILDCARD), 443, ip("10.70.1.5"))));

        assertEquals(List.of("Refused a connection from 10.70.1.5 (in vpc-x of account 111111111111 in us-east-1): the"
                + " security groups of db could not be read: no EC2"), warnings);
    }

    // Catches: a refusal nobody is told the reason of, or a line for each try of a client that keeps trying.
    @Test
    void aWorkloadTheSecurityGroupsRefuseIsLoggedOnceUntilTheyLetItIn() {
        registerVpcNetworks();
        groups.enforced = true;
        VpcListenerAudience audience = audience(() -> behind(IN_X, "db"));
        Runnable tries = () -> {
            for (int attempt = 0; attempt < 5; attempt++) {
                audience.admits(ip(WILDCARD), 443, ip("10.70.1.5"));
            }
        };
        List<String> once = List.of("Refused a connection from 10.70.1.5 (in vpc-x of account 111111111111 in"
                + " us-east-1): db admits none");

        assertEquals(once, warningsOf(tries));
        warningClock.addAndGet(10 * RepeatedWarnings.WINDOW.toNanos());
        assertEquals(List.of(), warningsOf(tries), "however long it goes on");
        groups.admittedAt.add("db");
        assertEquals(List.of(), warningsOf(tries));
        groups.admittedAt.clear();
        assertEquals(once, warningsOf(tries), "it was let in between");
    }

    @Test
    void aRefusalThatIsNoVpcToVpcOneStaysQuiet() {
        registerVpcNetworks();

        List<String> unknownResource = warningsOf(() -> assertFalse(
                audience(() -> VpcResource.UNKNOWN).admits(ip(WILDCARD), 4566, ip("10.80.1.5"))));
        List<String> noContainer = warningsOf(() -> assertFalse(
                audience(() -> IN_X).admits(ip(WILDCARD), 4566, ip("169.254.1.5"))));
        List<String> admitted = warningsOf(() -> assertTrue(
                audience(() -> IN_X).admits(ip(WILDCARD), 4566, ip("10.70.1.5"))));

        assertEquals(List.of(), unknownResource, "its own VPC cannot be told, which is not the peer's VPC's doing");
        assertEquals(List.of(), noContainer);
        assertEquals(List.of(), admitted);
    }
}
