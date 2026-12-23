package io.floci.aws.core.common.docker;

import io.floci.aws.core.common.RepeatedWarnings;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Who a listener of a resource in a VPC admits, as AWS routes a VPC: the workloads in its VPC, and in a VPC
 * {@link RoutedVpcs} says reaches it. One in any other VPC is refused, whichever of Floci's addresses it dialled, the
 * bridge side or a wildcard. So is one whose VPC cannot be told, such as a workload on the network of another Floci's
 * VPC on the same Docker daemon.
 *
 * <p>A peer in no VPC is admitted, as Floci's host reaches every VPC: a container in none, this host, and an address on
 * no Docker network known, because that is where a client outside Docker connects to a published port from. So is the
 * gateway of a Docker network, which no container has: Docker's own proxy dials Floci from it for a client of a
 * published port, one on this host among them. The bridge-side guard, which {@link HostListenerAddresses#forVpc} asks
 * first, still refuses an address on no Docker network on the bridge side.
 *
 * <p>A peer on a VPC's network is in that VPC ({@link DockerNetworkSubnets}' owners). One on a network of no VPC may be
 * a workload in a VPC all the same, which {@link WorkloadVpcs} tells from the container that holds its address. A peer
 * that takes a read of Docker to place is refused when the read fails, or cannot tell; so is one whose address networks
 * of two VPCs hold.
 *
 * <p>A peer refused because its VPC does not reach the resource's is logged at warning, once per peer, listener
 * address and port in each {@link RepeatedWarnings#WINDOW}: a workload that keeps trying cannot fill the log, and the
 * next warning counts the attempts between. The line names the addresses and VPCs, and nothing the peer sent.
 */
final class VpcListenerAudience implements ConnectionAdmission {

    private static final Logger LOG = Logger.getLogger(VpcListenerAudience.class);

    /** The port of a connection whose listener is not known, as {@link #admits(InetAddress, InetAddress)} asks. */
    private static final int NO_PORT = -1;

    /** What tells one refused workload from another: who it is, and which listener of Floci's it dialled. */
    record Refusal(InetAddress peer, InetAddress local, int localPort) {
    }

    private final HostListenerAddresses addresses;
    private final Supplier<VpcResource> resource;
    private final RepeatedWarnings<Refusal> refusals;

    VpcListenerAudience(HostListenerAddresses addresses, Supplier<VpcResource> resource) {
        this(addresses, resource, new RepeatedWarnings<>());
    }

    VpcListenerAudience(HostListenerAddresses addresses, Supplier<VpcResource> resource,
                        RepeatedWarnings<Refusal> refusals) {
        this.addresses = addresses;
        this.resource = resource;
        this.refusals = refusals;
    }

    /**
     * Admits a peer known to be no container; every other waits for {@link #admits}, which asks for the resource. The
     * bridge gateway relay's address, a loopback one, is a container's whose client was not looked up: it is refused.
     */
    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        if (BridgeGatewayRelay.isRelay(peer)) {
            return Verdict.REFUSE;
        }
        String literal = peer.getHostAddress();
        boolean noContainer = peer.isLoopbackAddress() || addresses.knownHost(literal)
                || addresses.subnets().gateway(literal)
                || addresses.outsideDocker(peer) && addresses.subnets().ownersOf(literal).isEmpty();
        return noContainer ? Verdict.ADMIT : Verdict.READ_DOCKER;
    }

    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        return admits(local, NO_PORT, peer);
    }

    @Override
    public boolean admits(InetAddress local, int localPort, InetAddress peer) {
        Verdict known = verdict(local, peer);
        if (known != Verdict.READ_DOCKER) {
            return known == Verdict.ADMIT;
        }
        VpcResource current = resource();
        String literal = peer.getHostAddress();
        if (current == null || addresses.admittedAsHost(literal)) {
            return true;
        }
        // Docker lists no container's link-local address, so one there would pass for a client outside Docker.
        if (peer.isLinkLocalAddress()) {
            return refused(peer, "a link-local address does not tell which container it is");
        }
        DockerNetworkSubnets subnets = addresses.subnets();
        Set<VpcNetworkOwner> holders = subnets.ownersOf(literal);
        if (holders.size() > 1 || holders.isEmpty() && !subnets.onNetworkOfNoVpc(literal)) {
            // A read drops the networks Docker no longer lists, which may leave one VPC holding the address.
            if (!addresses.readNetworkOwners()) {
                return refused(peer, "Docker's networks could not be read to tell whether it is on a VPC's");
            }
            holders = subnets.ownersOf(literal);
        }
        if (holders.size() > 1) {
            return refused(peer, "networks of more than one VPC hold its address");
        }
        if (!holders.isEmpty()) {
            VpcNetworkOwner peerVpc = holders.iterator().next();
            return reaches(peer, peerVpc, current) || gateway(literal)
                    || refused(new Refusal(peer, local, localPort), peerVpc, current);
        }
        if (gateway(literal)) {
            return true;
        }
        if (!subnets.onNetworkOfNoVpc(literal) && !subnets.contains(literal)) {
            addresses.rememberOutsideDocker(peer);
            return true;
        }
        return admitsWorkload(new Refusal(peer, local, localPort), current);
    }

    /** Whether {@code literal} is a Docker network's gateway, by a read of the last few seconds or another one. */
    private boolean gateway(String literal) {
        return (addresses.subnets().readRecently() || addresses.readNetworkOwners())
                && addresses.subnets().gateway(literal);
    }

    /** Whether the workload at {@code peer}, an address on a network of no VPC, is in no VPC or in one that reaches. */
    private boolean admitsWorkload(Refusal connection, VpcResource current) {
        InetAddress peer = connection.peer();
        WorkloadVpcs.Workload workload = addresses.readWorkload(peer).orElse(null);
        if (workload == null) {
            return refused(peer, "no running container could be found at its address");
        }
        // One on the resource's own VPC's network reaches it from its address there, whatever else it is on.
        if (workload.inNoVpc() || workload.networks().keySet().stream().anyMatch(current::in)) {
            return true;
        }
        VpcNetworkOwner peerVpc = workload.vpc().orElse(null);
        if (peerVpc == null) {
            return refused(peer, "the VPC of the container at its address cannot be told: " + workload.vpcs());
        }
        return reaches(workload.networks().get(peerVpc), peerVpc, current) || refused(connection, peerVpc, current);
    }

    /** Whether a peer at {@code address} in {@code peerVpc}, null when not known, reaches the resource. */
    private boolean reaches(InetAddress address, VpcNetworkOwner peerVpc, VpcResource current) {
        if (current.in(peerVpc)) {
            return true;
        }
        if (peerVpc.told()) {
            for (VpcResource.Place place : current.places()) {
                try {
                    if (place.vpc().told() && addresses.routedVpcs().reachesBothWays(address, peerVpc, place)) {
                        return true;
                    }
                } catch (RuntimeException e) {
                    LOG.debugv("Could not tell whether {0} reaches {1}: {2}", peerVpc, place.vpc(), e.getMessage());
                }
            }
        }
        return false;
    }

    /** The resource's VPC; {@link VpcResource#UNKNOWN} when its service fails to tell. */
    private VpcResource resource() {
        try {
            return resource.get();
        } catch (RuntimeException e) {
            LOG.debugv("Could not tell the VPC of a listener''s resource: {0}", e.getMessage());
            return VpcResource.UNKNOWN;
        }
    }

    /** A peer in a VPC that does not reach the resource: the one refusal that is logged at warning, with a limit. */
    private boolean refused(Refusal connection, VpcNetworkOwner peerVpc, VpcResource current) {
        InetAddress peer = connection.peer();
        // A resource whose VPC could not be told is refused for that, which is no business of the peer's VPC.
        RepeatedWarnings.Decision decision = current.places().isEmpty() ? null : refusals.record(connection);
        if (decision != null && decision.warn()) {
            LOG.warnv("Refused a connection from {0} (in {1}) to {2} (in {3}): the two VPCs do not reach one "
                            + "another{4}", peer.getHostAddress(), describe(peerVpc),
                    endpoint(connection.local(), connection.localPort()), describe(current.places()), decision.more());
            return false;
        }
        return refused(peer, "it is in " + peerVpc + ", which does not reach " + current.places());
    }

    private static String endpoint(InetAddress address, int port) {
        String host = address.getHostAddress();
        String literal = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        return port < 0 ? literal : literal + ":" + port;
    }

    private static String describe(List<VpcResource.Place> places) {
        return places.stream().map(place -> describe(place.vpc())).collect(Collectors.joining(", "));
    }

    private static String describe(VpcNetworkOwner vpc) {
        String vpcId = vpc.vpcId() == null ? "a VPC" : vpc.vpcId();
        return SigV4RequestValidator.sanitizeForLog(vpcId + " of account " + vpc.accountId() + " in " + vpc.region());
    }

    private static boolean refused(InetAddress peer, String why) {
        LOG.debugv("Refused {0}: {1}", peer.getHostAddress(), why);
        return false;
    }
}
