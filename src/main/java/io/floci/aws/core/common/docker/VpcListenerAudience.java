package io.floci.aws.core.common.docker;

import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Who a listener of a resource in a VPC admits, as AWS routes a VPC: the peers on its VPC's own network, and on a VPC
 * network {@link RoutedVpcs} says reaches it. A peer on any other VPC's network is refused, whichever of Floci's
 * addresses it dialled, the bridge side or a wildcard. So is one on a VPC's network whose VPC cannot be told, such as
 * another Floci's on the same Docker daemon.
 *
 * <p>A peer on no VPC's network is admitted, as Floci's host reaches every VPC: a container on Floci's shared network
 * or any other of no VPC, this host, and an address on no Docker network known, because that is where a client outside
 * Docker connects to a published port from. The bridge-side guard, which {@link HostListenerAddresses#forVpc} asks
 * first, still refuses such an address on the bridge side.
 *
 * <p>The peer's network tells its VPC, so a workload in a VPC that is on a network of no VPC as well counts as on
 * none when it connects from its address there.
 *
 * <p>The network is told from {@link DockerNetworkSubnets}' owners. A peer it does not place waits for a read of
 * Docker's networks, which registers their owners too. When that read fails, or nothing tells the owners yet, the peer
 * is refused, because only the read can tell whether it is on another VPC's network; so is a peer whose address
 * networks of two VPCs hold.
 */
final class VpcListenerAudience implements ConnectionAdmission {

    private static final Logger LOG = Logger.getLogger(VpcListenerAudience.class);
    /** How long a peer found on no VPC's network is admitted before it is placed again. */
    private static final long NON_VPC_PEER_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** The peers on no VPC's network remembered at most; past it, only the expired are dropped. */
    private static final int MAX_NON_VPC_PEERS = 4096;

    private final HostListenerAddresses addresses;
    private final Supplier<VpcNetworkOwner> owner;
    private final RoutedVpcs routed;
    private final Map<InetAddress, Long> nonVpcPeers = new ConcurrentHashMap<>();

    VpcListenerAudience(HostListenerAddresses addresses, Supplier<VpcNetworkOwner> owner, RoutedVpcs routed) {
        this.addresses = addresses;
        this.owner = owner;
        this.routed = routed == null ? RoutedVpcs.NONE : routed;
    }

    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        VpcNetworkOwner resource = owner.get();
        if (resource == null || peer.isLoopbackAddress()) {
            return Verdict.ADMIT;
        }
        String literal = peer.getHostAddress();
        Set<VpcNetworkOwner> holders = addresses.subnets().ownersOf(literal);
        if (holders.isEmpty()) {
            return addresses.subnets().onNetworkOfNoVpc(literal) || unexpired(nonVpcPeers.get(peer))
                    || addresses.knownHost(literal) ? Verdict.ADMIT : Verdict.READ_DOCKER;
        }
        if (holders.size() > 1) {
            // A read drops the networks Docker no longer lists, which may leave one VPC holding the address.
            return Verdict.READ_DOCKER;
        }
        VpcNetworkOwner peerVpc = holders.iterator().next();
        if (peerVpc.sameVpcAs(resource)) {
            return Verdict.ADMIT;
        }
        if (routed == RoutedVpcs.NONE || !peerVpc.told() || !resource.told()) {
            refused(peer, peerVpc, resource);
            return Verdict.REFUSE;
        }
        return Verdict.READ_DOCKER;
    }

    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        Verdict verdict = verdict(local, peer);
        if (verdict != Verdict.READ_DOCKER) {
            return verdict == Verdict.ADMIT;
        }
        VpcNetworkOwner resource = owner.get();
        if (resource == null) {
            return true;
        }
        String literal = peer.getHostAddress();
        Set<VpcNetworkOwner> holders = addresses.subnets().ownersOf(literal);
        if (holders.isEmpty() && addresses.admittedAsHost(literal)) {
            return true;
        }
        if (holders.size() != 1) {
            if (!addresses.readNetworkOwners()) {
                LOG.debugv("Refused {0}: Docker''s networks could not be read to tell whether it is on a VPC''s",
                        literal);
                return false;
            }
            holders = addresses.subnets().ownersOf(literal);
        }
        if (holders.isEmpty()) {
            rememberNonVpc(peer);
            return true;
        }
        if (holders.size() > 1) {
            LOG.debugv("Refused {0}: networks of more than one VPC hold its address", literal);
            return false;
        }
        VpcNetworkOwner peerVpc = holders.iterator().next();
        if (peerVpc.sameVpcAs(resource)
                || peerVpc.told() && resource.told() && routed.reachesBothWays(peer, peerVpc, resource)) {
            return true;
        }
        refused(peer, peerVpc, resource);
        return false;
    }

    private void refused(InetAddress peer, VpcNetworkOwner peerVpc, VpcNetworkOwner resource) {
        LOG.debugv("Refused {0}: on the network of VPC {1} in {2}, which does not reach VPC {3} in {4}",
                peer.getHostAddress(), peerVpc.vpcId(), peerVpc.region(), resource.vpcId(), resource.region());
    }

    private void rememberNonVpc(InetAddress peer) {
        long now = addresses.now();
        if (nonVpcPeers.size() >= MAX_NON_VPC_PEERS) {
            nonVpcPeers.values().removeIf(until -> until - now <= 0);
            if (nonVpcPeers.size() >= MAX_NON_VPC_PEERS) {
                return;
            }
        }
        nonVpcPeers.put(peer, now + NON_VPC_PEER_NANOS);
    }

    private boolean unexpired(Long until) {
        return until != null && until - addresses.now() > 0;
    }
}
