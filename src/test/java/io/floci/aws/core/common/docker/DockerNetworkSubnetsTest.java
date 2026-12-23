package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Network;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DockerNetworkSubnetsTest {

    private static final VpcNetworkOwner X = new VpcNetworkOwner("111111111111", "us-east-1", "vpc-x");
    private static final VpcNetworkOwner Y = new VpcNetworkOwner("222222222222", "us-east-1", "vpc-y");

    private final DockerNetworkSubnets subnets = new DockerNetworkSubnets();

    // Catches: an owner that also admits its range on the bridge side, which only register does.
    @Test
    void anOwnedSubnetNamesItsVpcWithoutBeingAdmittedForIt() {
        subnets.registerOwned("net-x", X, List.of("10.20.0.0/16"));

        assertEquals(Optional.of(X), subnets.ownerOf("10.20.3.4"));
        assertEquals(Optional.empty(), subnets.ownerOf("10.21.0.1"));
        assertFalse(subnets.contains("10.20.3.4"));
    }

    // Catches: the smaller of two VPCs' overlapping ranges winning, which puts one VPC's container in the other VPC
    // while the removal of the network that is gone is not recorded yet.
    @Test
    void anAddressInTheRangesOfTwoVpcsNetworksIsNeithersWhicheverRangeIsTheSmaller() {
        subnets.registerOwned("net-x", X, List.of("10.30.0.0/16"));
        subnets.registerOwned("net-y", Y, List.of("10.30.0.0/20"));

        assertEquals(Set.of(X, Y), subnets.ownersOf("10.30.3.5"));
        assertEquals(Optional.empty(), subnets.ownerOf("10.30.3.5"));
        assertEquals(Optional.of(X), subnets.ownerOf("10.30.200.9"));
    }

    @Test
    void anAddressInTheRangesOfTwoNetworksOfOneVpcIsThatVpcs() {
        subnets.registerOwned("net-x", X, List.of("10.31.0.0/16"));
        subnets.registerOwned("net-x-renamed", X, List.of("10.31.0.0/20"));

        assertEquals(Optional.of(X), subnets.ownerOf("10.31.3.5"));
    }

    // Catches: a range Docker handed to another VPC's network staying the first VPC's, or already the second's, while
    // the first network's removal is not recorded yet; and the second VPC losing it when that removal comes late.
    @Test
    void aRangeTwoVpcsNetworksHoldIsNeithersUntilTheFirstNetworksRemoval() {
        subnets.registerOwned("net-x", X, List.of("10.40.0.0/16"));
        subnets.registerOwned("net-y", Y, List.of("10.40.0.0/16"));

        assertEquals(Set.of(X, Y), subnets.ownersOf("10.40.0.5"));
        assertEquals(Optional.empty(), subnets.ownerOf("10.40.0.5"));

        subnets.unregisterOwned("net-x");

        assertEquals(Set.of(Y), subnets.ownersOf("10.40.0.5"));
        assertEquals(Optional.of(Y), subnets.ownerOf("10.40.0.5"));
    }

    @Test
    void reRegisteringANetworkReplacesTheRangesItHeld() {
        subnets.registerOwned("net-x", X, List.of("10.42.0.0/16"));
        subnets.registerOwned("net-x", X, List.of("10.43.0.0/16"));

        assertEquals(Optional.empty(), subnets.ownerOf("10.42.0.5"));
        assertEquals(Optional.of(X), subnets.ownerOf("10.43.0.5"));
    }

    // Catches: a VPC's range outliving its network when the removal was never recorded, as when someone removed the
    // network outside Floci; and a read that started before a network was made forgetting it.
    @Test
    void aReadForgetsTheOwnersOfNetworksDockerNoLongerListsOnlyIfRegisteredBeforeItStarted() {
        long[] now = {100};
        subnets.ownerReader(network -> Optional.empty());
        subnets.ownerClock(() -> now[0]);
        subnets.registerOwned("gone", X, List.of("10.44.0.0/16"));
        now[0] = 300;
        subnets.registerOwned("made-during-the-read", Y, List.of("10.45.0.0/16"));

        subnets.registerOwners(List.of(), 200);

        assertEquals(Optional.empty(), subnets.ownerOf("10.44.0.5"));
        assertEquals(Optional.of(Y), subnets.ownerOf("10.45.0.5"));
    }

    @Test
    void aRangeRemovedBeforeAnotherVpcTakesItBelongsToNoVpcUntilThen() {
        subnets.registerOwned("net-x", X, List.of("10.41.0.0/16"));
        subnets.unregisterOwned("net-x");

        assertEquals(Optional.empty(), subnets.ownerOf("10.41.0.5"));

        subnets.registerOwned("net-y", Y, List.of("10.41.0.0/16"));

        assertEquals(Optional.of(Y), subnets.ownerOf("10.41.0.5"));
    }

    @Test
    void removingANetworkForgetsOnlyItsOwnSubnets() {
        subnets.registerOwned("net-x", X, List.of("10.50.0.0/16", "fd00:50::/64"));
        subnets.registerOwned("net-y", Y, List.of("10.51.0.0/16"));

        subnets.unregisterOwned("net-x");

        assertEquals(Optional.empty(), subnets.ownerOf("10.50.0.1"));
        assertEquals(Optional.empty(), subnets.ownerOf("fd00:50::1"));
        assertEquals(Optional.of(Y), subnets.ownerOf("10.51.0.1"));
    }

    @Test
    void aListedNetworkIsOwnedAsTheReaderSaysAndOneItCannotTellIsNoKnownVpcs() {
        Network vpcNetwork = network("floci-vpc-x", "10.60.0.0/16");
        Network other = network("compose_default", "10.61.0.0/16");
        Network failing = network("floci-vpc-broken", "10.62.0.0/16");
        subnets.ownerReader(network -> {
            if (network == failing) {
                throw new IllegalStateException("unreadable labels");
            }
            return network == vpcNetwork ? Optional.of(X) : Optional.empty();
        });

        subnets.registerOwners(List.of(vpcNetwork, other, failing), System.nanoTime());

        assertEquals(Optional.of(X), subnets.ownerOf("10.60.1.1"));
        assertEquals(Optional.empty(), subnets.ownerOf("10.61.1.1"));
        assertTrue(subnets.onNetworkOfNoVpc("10.61.1.1"));
        assertEquals(Optional.of(VpcNetworkOwner.UNKNOWN), subnets.ownerOf("10.62.1.1"));
        assertFalse(subnets.onNetworkOfNoVpc("10.62.1.1"), "a network whose VPC cannot be told may be one's");

        subnets.ownerReader(network -> Optional.of(Y));
        subnets.registerOwners(List.of(failing), System.nanoTime());

        assertEquals(Optional.of(Y), subnets.ownerOf("10.62.1.1"), "the next read asks again");
    }

    // Catches: a read dropping a range Floci planned for a VPC and Docker does not report, whose addresses then belong
    // to no VPC, or giving the VPC of a network an older version labelled with no account to the default account.
    @Test
    void aReadKeepsWhatFlociRecordedForANetworkAndAddsWhatDockerReports() {
        subnets.registerOwned("net-x", X, List.of("10.63.0.0/16"));
        subnets.ownerReader(network -> Optional.of(Y));

        subnets.registerOwners(List.of(network("net-x", "10.64.0.0/16")), System.nanoTime());

        assertEquals(Optional.of(X), subnets.ownerOf("10.63.0.5"));
        assertEquals(Optional.of(X), subnets.ownerOf("10.64.0.5"));
    }

    @Test
    void nothingIsPlacedOnNoVpcsNetworkUntilAReadCanTellOwners() {
        Network shared = network("shared", "10.65.0.0/16");
        subnets.register(List.of("10.65.0.0/16"));

        subnets.registerOwners(List.of(shared), System.nanoTime());

        assertFalse(subnets.tellsOwners());
        assertFalse(subnets.onNetworkOfNoVpc("10.65.0.5"));

        subnets.ownerReader(network -> Optional.empty());
        subnets.registerOwners(List.of(shared), System.nanoTime());

        assertTrue(subnets.tellsOwners());
        assertTrue(subnets.onNetworkOfNoVpc("10.65.0.5"));
    }

    // Catches: a range found on no VPC's network staying that for good, when a network whose VPC was never recorded has
    // taken it over since.
    @Test
    void whatAReadFoundOnNoVpcsNetworkStandsForAFewSecondsOnly() {
        long[] now = {1_000};
        subnets.ownerClock(() -> now[0]);
        subnets.ownerReader(network -> Optional.empty());
        subnets.registerOwners(List.of(network("shared", "10.66.0.0/16")), 1_000);

        now[0] = 1_000 + DockerNetworkSubnets.NO_VPC_NANOS - 1;
        assertTrue(subnets.onNetworkOfNoVpc("10.66.0.5"));

        now[0] = 1_000 + DockerNetworkSubnets.NO_VPC_NANOS;
        assertFalse(subnets.onNetworkOfNoVpc("10.66.0.5"));
    }

    // Catches: two containers of different networks taken for ones of the same.
    @Test
    void twoAddressesAreOnOneNetworkOnlyWhenOneSubnetHoldsBoth() {
        subnets.register(List.of("172.18.0.0/16", "172.31.0.0/16", "fd00:18::/64"));

        assertTrue(subnets.holdsBoth("172.18.0.9", "172.18.0.3"));
        assertTrue(subnets.holdsBoth("fd00:18::9", "fd00:18::3"));
        assertFalse(subnets.holdsBoth("172.31.0.9", "172.18.0.3"));
        assertFalse(subnets.holdsBoth("fd00:18::9", "172.18.0.3"));
        assertFalse(subnets.holdsBoth("192.0.2.9", "192.0.2.3"));
    }

    private static Network network(String name, String subnet) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(new Network.Ipam.Config().withSubnet(subnet)));
        return network;
    }
}
