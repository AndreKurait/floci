package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link HostListenerAddresses#forVpc}: a listener of a resource in a VPC refuses another VPC's peers, at Floci's
 * bridge-side addresses and at any other address it listens on, a wildcard's included.
 */
class VpcListenerAudienceTest {

    private static final VpcNetworkOwner X = new VpcNetworkOwner("111111111111", "us-east-1", "vpc-x");
    private static final VpcNetworkOwner Y = new VpcNetworkOwner("222222222222", "us-east-1", "vpc-y");
    /** The docker0 address, on the bridge side. */
    private static final String BRIDGE = "172.17.0.1";
    /** Floci's own address on a VPC's network, which a wildcard listener answers on and the bridge side leaves alone. */
    private static final String WILDCARD = "10.70.0.2";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final DockerNetworkSubnets known = new DockerNetworkSubnets();
    private final AtomicInteger reads = new AtomicInteger();
    /** What a read of Docker's networks does: registers owners, returns subnets, or throws to fail. */
    private final AtomicReference<Supplier<List<String>>> read = new AtomicReference<>(List::of);

    private HostListenerAddresses addresses(Set<String> hostAddresses) {
        when(bridge.resolve()).thenReturn(Optional.of(BRIDGE));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                hostAddresses::contains, Map::of, () -> {
                    reads.incrementAndGet();
                    return read.get().get();
                }, known);
        addresses.guardBridgeSide(BRIDGE);
        known.ownerReader(network -> Optional.empty());
        return addresses;
    }

    private HostListenerAddresses addresses() {
        return addresses(Set.of());
    }

    @Test
    void aPeerOnTheResourcesOwnVpcIsAdmittedWithoutARead() throws Exception {
        known.register(List.of("10.70.0.0/16"));
        known.registerOwned("net-x", X, List.of("10.70.0.0/16"));
        ConnectionAdmission admission = addresses().forVpc(() -> X);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(BRIDGE), ip("10.70.1.5")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(WILDCARD), ip("10.70.1.5")));
        assertEquals(0, reads.get());
    }

    // Catches: a listener of X's that another VPC's workload reaches, at docker0 or at Floci's address on its own
    // network, where the bridge-side guard alone admits it.
    @Test
    void aPeerOnAnotherVpcsNetworkIsRefusedWhicheverAddressOfFlociItDialled() throws Exception {
        known.register(List.of("10.80.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        HostListenerAddresses addresses = addresses();
        ConnectionAdmission admission = addresses.forVpc(() -> X);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip(WILDCARD), ip("10.80.1.5")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip(BRIDGE), ip("10.80.1.5")));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, admission.verdict(ip(WILDCARD), ip("10.80.1.5")));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, admission.verdict(ip(BRIDGE), ip("10.80.1.5")));
        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
        assertEquals(0, reads.get());
    }

    @Test
    void aResourceInNoVpcOrReachableFromTheInternetAdmitsAsTheBridgeSideGuardDoes() throws Exception {
        known.register(List.of("10.80.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        ConnectionAdmission admission = addresses().forVpc(() -> null);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(BRIDGE), ip("10.80.1.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
    }

    // Catches: a resource in a VPC that cannot be told taken for one in no VPC, or for one in the VPC of a network
    // that cannot be told either, which every workload on a VPC's network would then reach.
    @Test
    void aResourceWhoseVpcCannotBeToldAdmitsNoPeerOnAVpcsNetwork() throws Exception {
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        known.registerOwned("net-untold", VpcNetworkOwner.UNKNOWN, List.of("10.81.0.0/16"));
        AtomicReference<VpcNetworkOwner> owner = new AtomicReference<>(VpcNetworkOwner.UNKNOWN);
        ConnectionAdmission admission = addresses().forVpc(owner::get, (peer, peerVpc, resource) -> true);

        for (VpcNetworkOwner untold : List.of(VpcNetworkOwner.UNKNOWN, new VpcNetworkOwner("222222222222", "", "vpc-y"),
                new VpcNetworkOwner("222222222222", "us-east-1", null))) {
            owner.set(untold);
            for (String peer : List.of("10.80.1.5", "10.81.1.5")) {
                assertEquals(ConnectionAdmission.Verdict.REFUSE, admission.verdict(ip(WILDCARD), ip(peer)));
                assertFalse(admission.admits(ip(WILDCARD), ip(peer)));
            }
            assertTrue(admission.admits(ip(WILDCARD), ip("192.0.2.40")));
        }
    }

    @Test
    void aPeerOnANetworkWhoseVpcCannotBeToldIsRefusedWhateverTheRoutes() throws Exception {
        known.registerOwned("another-flocis", VpcNetworkOwner.UNKNOWN, List.of("10.82.0.0/16"));
        ConnectionAdmission admission = addresses().forVpc(() -> X, (peer, peerVpc, resource) -> true);

        assertEquals(ConnectionAdmission.Verdict.REFUSE, admission.verdict(ip(WILDCARD), ip("10.82.1.5")));
        assertFalse(admission.admits(ip(BRIDGE), ip("10.82.1.5")));
    }

    // Catches: the listeners of the VPC with the smaller of two overlapping ranges taking the other VPC's workloads.
    @Test
    void aPeerInTheRangesOfTwoVpcsNetworksReachesNeithersListenersUntilAReadSettlesIt() throws Exception {
        known.registerOwned("net-x", X, List.of("10.83.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.83.0.0/20"));
        HostListenerAddresses addresses = addresses();
        ConnectionAdmission xListener = addresses.forVpc(() -> X);
        ConnectionAdmission yListener = addresses.forVpc(() -> Y);

        assertFalse(xListener.admits(ip(WILDCARD), ip("10.83.3.5")));
        assertFalse(yListener.admits(ip(WILDCARD), ip("10.83.3.5")));

        read.set(() -> {
            known.unregisterOwned("net-y");
            return List.of();
        });

        assertTrue(xListener.admits(ip(WILDCARD), ip("10.83.3.5")));
        assertFalse(yListener.admits(ip(WILDCARD), ip("10.83.3.5")));
    }

    @Test
    void theOwnerIsAskedOnEachConnection() throws Exception {
        known.register(List.of("10.80.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        AtomicReference<VpcNetworkOwner> owner = new AtomicReference<>(X);
        ConnectionAdmission admission = addresses().forVpc(owner::get);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.1.5")));

        owner.set(null);

        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
    }

    @Test
    void loopbackIsAdmitted() throws Exception {
        ConnectionAdmission admission = addresses().forVpc(() -> X);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(BRIDGE), ip("127.0.0.1")));
    }

    // Pins the documented deviation: a container on no VPC's network, such as one on Floci's shared network,
    // reaches a resource in a VPC as Floci's host does.
    @Test
    void aPeerOnADockerNetworkOfNoVpcIsAdmitted() throws Exception {
        known.register(List.of("172.18.0.0/16"));
        ConnectionAdmission admission = addresses().forVpc(() -> X);
        known.registerOwners(List.of(network("shared", "172.18.0.0/16")), System.nanoTime());

        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(BRIDGE), ip("172.18.0.7")));
        assertEquals(0, reads.get());
    }

    // Catches: a VPC's subnet known from a read or a placement before its owner was told, taken for no VPC's.
    @Test
    void aSubnetKnownWithoutItsOwnerIsReadForBeforeItsPeersAreAdmitted() throws Exception {
        known.register(List.of("10.92.0.0/16"));
        read.set(() -> {
            known.registerOwned("net-y", Y, List.of("10.92.0.0/16"));
            return List.of("10.92.0.0/16");
        });
        HostListenerAddresses addresses = addresses();
        ConnectionAdmission admission = addresses.forVpc(() -> X);

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(ip(BRIDGE), ip("10.92.0.5")));
        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, admission.verdict(ip(BRIDGE), ip("10.92.0.5")));
        assertFalse(admission.admits(ip(BRIDGE), ip("10.92.0.5")));
    }

    @Test
    void aPeerIsRefusedWhileNothingTellsWhichVpcANetworkCarries() throws Exception {
        ConnectionAdmission admission = addresses().forVpc(() -> X);
        known.ownerReader(null);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.93.0.5")));

        known.ownerReader(network -> Optional.empty());

        assertTrue(admission.admits(ip(WILDCARD), ip("10.93.0.5")));
    }

    // Catches: a peer admitted on a read that started before anything could tell the networks' VPCs, which registered
    // none, because something can by the time it ends.
    @Test
    void aReadThatStartedBeforeAnythingToldVpcsPlacesNoPeer() throws Exception {
        ConnectionAdmission admission = addresses().forVpc(() -> X);
        known.ownerReader(null);
        read.set(() -> {
            known.ownerReader(network -> Optional.empty());
            return List.of();
        });

        assertFalse(admission.admits(ip(WILDCARD), ip("10.94.0.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.94.0.5")));
    }

    @Test
    void aPeerTheReadPlacesOnAnotherVpcsNetworkIsRefusedAndOnItsOwnAdmitted() throws Exception {
        read.set(() -> {
            known.registerOwned("net-y", Y, List.of("10.90.0.0/16"));
            known.registerOwned("net-x", X, List.of("10.91.0.0/16"));
            return List.of("10.90.0.0/16", "10.91.0.0/16");
        });
        ConnectionAdmission admission = addresses().forVpc(() -> X);

        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, admission.verdict(ip(WILDCARD), ip("10.90.0.5")));
        assertFalse(admission.admits(ip(WILDCARD), ip("10.90.0.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.91.0.5")));
    }

    // Pins the documented rule: an address on no Docker network known is where a client outside Docker connects to a
    // published port from, and the bridge-side guard still refuses it on the bridge side.
    @Test
    void anAddressOnNoKnownDockerNetworkIsAdmittedExceptOnTheBridgeSide() throws Exception {
        ConnectionAdmission admission = addresses().forVpc(() -> X);

        assertTrue(admission.admits(ip(WILDCARD), ip("192.0.2.40")));
        int afterFirst = reads.get();

        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(WILDCARD), ip("192.0.2.40")));
        assertEquals(afterFirst, reads.get());
        assertFalse(admission.admits(ip(BRIDGE), ip("192.0.2.40")));
    }

    // Catches: a peer admitted although nothing could tell whether it is on another VPC's network, where the
    // bridge-side guard alone admits it at a wildcard.
    @Test
    void aPeerIsRefusedWhenDockersNetworksCannotBeReadToPlaceIt() throws Exception {
        read.set(() -> {
            throw new IllegalStateException("Docker is not answering");
        });
        HostListenerAddresses addresses = addresses();
        ConnectionAdmission admission = addresses.forVpc(() -> X);

        assertTrue(addresses.admits(ip(WILDCARD), ip("10.99.0.5")));
        assertFalse(admission.admits(ip(WILDCARD), ip("10.99.0.5")));
    }

    @Test
    void anAddressOfThisHostIsAdmittedWithoutARead() throws Exception {
        ConnectionAdmission admission = addresses(Set.of("192.168.1.10")).forVpc(() -> X);

        assertTrue(admission.admits(ip(WILDCARD), ip("192.168.1.10")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, admission.verdict(ip(WILDCARD), ip("192.168.1.10")));
        assertEquals(0, reads.get());
    }

    @Test
    void anotherVpcIsAdmittedOnlyWhenItsRoutesReachTheOwnersBothWays() throws Exception {
        known.register(List.of("10.80.0.0/16"));
        known.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        AtomicReference<Boolean> routes = new AtomicReference<>(true);
        ConnectionAdmission admission = addresses().forVpc(() -> X,
                (peer, peerVpc, owner) -> peerVpc.equals(Y) && owner.equals(X) && routes.get());

        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, admission.verdict(ip(WILDCARD), ip("10.80.1.5")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.80.1.5")));

        routes.set(false);

        assertFalse(admission.admits(ip(WILDCARD), ip("10.80.1.5")));
    }

    // Catches: a range Docker handed to Y's network after X's was removed still reaching X's listeners, or no
    // longer reaching Y's, whichever order the removal and the new network's registration ran in.
    @Test
    void aRangeAnotherVpcsNetworkTookOverIsThatVpcsAlone() throws Exception {
        known.register(List.of("10.100.0.0/16"));
        known.registerOwned("net-x", X, List.of("10.100.0.0/16"));
        HostListenerAddresses addresses = addresses();
        ConnectionAdmission xListener = addresses.forVpc(() -> X);
        ConnectionAdmission yListener = addresses.forVpc(() -> Y);

        known.registerOwned("net-y", Y, List.of("10.100.0.0/16"));

        assertFalse(xListener.admits(ip(WILDCARD), ip("10.100.0.9")));
        assertFalse(yListener.admits(ip(WILDCARD), ip("10.100.0.9")));

        known.unregisterOwned("net-x");

        assertFalse(xListener.admits(ip(WILDCARD), ip("10.100.0.9")));
        assertTrue(yListener.admits(ip(WILDCARD), ip("10.100.0.9")));
    }

    // Catches: a range a removed network left claimed for good, which a read of Docker's networks would show is gone.
    @Test
    void aReadThatDropsAGoneNetworkSettlesAnAddressTwoVpcsHeld() throws Exception {
        known.register(List.of("10.110.0.0/16"));
        known.registerOwned("gone", Y, List.of("10.110.0.0/16"));
        known.registerOwned("net-x", X, List.of("10.110.0.0/16"));
        read.set(() -> {
            known.unregisterOwned("gone");
            return List.of("10.110.0.0/16");
        });
        ConnectionAdmission admission = addresses().forVpc(() -> X);

        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, admission.verdict(ip(WILDCARD), ip("10.110.0.9")));
        assertTrue(admission.admits(ip(WILDCARD), ip("10.110.0.9")));
        assertEquals(1, reads.get());
    }

    private static Network network(String name, String subnet) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(new Network.Ipam.Config().withSubnet(subnet)));
        return network;
    }

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }
}
