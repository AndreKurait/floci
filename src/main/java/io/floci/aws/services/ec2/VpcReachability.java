package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.RoutedVpcs;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRouteSelection;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Whether a workload in one VPC reaches a resource in another, for the listeners Floci serves such a resource on: the
 * workload dials Floci's address, which no router of Floci's is on the way to, so the routes are judged here as AWS
 * would follow them.
 *
 * <p>They reach when the workload's subnet routes to the resource's subnet, and the resource's subnet back to the
 * workload, over one connection: an active VPC peering connection between exactly these two VPCs, so none is crossed to
 * a third, or a transit gateway, or two peered ones, whose route tables carry both ways. One of the resource's subnets
 * is enough, by its own route table; the main table counts only for a subnet with no other. A subnet that is not known
 * must not be guessed, so every subnet of its VPC must then route. Security groups are not judged here: those of a
 * resource that names them are judged after the routes ({@link ResourceIngressRules}).
 */
@ApplicationScoped
public class VpcReachability implements RoutedVpcs {

    private final Ec2Service ec2;
    private final VpcNetworkManager networks;

    @Inject
    public VpcReachability(Ec2Service ec2, VpcNetworkManager networks) {
        this.ec2 = ec2;
        this.networks = networks;
    }

    /** Creates the VPC networks' manager, which tells the VPC of each Docker network, before a listener asks. */
    void onStart(@Observes StartupEvent event) {
        networks.enabled();
    }

    @Override
    public boolean reachesBothWays(InetAddress peer, VpcNetworkOwner peerVpc, VpcResource.Place place) {
        VpcRouters.Side from = side(peerVpc);
        VpcRouters.Side to = side(place.vpc());
        // A VPC whose network has another range than it declares has addresses its peers' routes do not name.
        if (from.equals(to) || substituted(from) || substituted(to)) {
            return false;
        }
        Optional<Cidr4> address = peer == null ? Optional.empty() : Cidr4.parse(peer.getHostAddress() + "/32");
        if (peer != null && address.isEmpty()) {
            return false;
        }
        List<Subnet> callers = ec2.subnetsOf(from);
        List<Subnet> own = callers.stream().filter(subnet -> address.isPresent()
                && cidr(subnet).filter(block -> block.contains(address.get())).isPresent()).toList();
        List<Subnet> targets = ec2.subnetsOf(to);
        List<Subnet> named = targets.stream().filter(subnet -> place.subnetIds().contains(subnet.getSubnetId()))
                .toList();
        if (callers.isEmpty() || targets.isEmpty() || (named.isEmpty() && !place.subnetIds().isEmpty())) {
            return false;
        }
        Routes out = new Routes(from, ec2.routeTablesOf(from), prefixLists(from));
        Routes back = new Routes(to, ec2.routeTablesOf(to), prefixLists(to));
        return (own.isEmpty() ? callers : own).stream().allMatch(caller -> {
            // An address in no subnet of its VPC, as an isolated address space's transport one, is not in the routes.
            Cidr4 callerRange = (own.isEmpty() ? cidr(caller) : address).orElse(null);
            return callerRange != null && (named.isEmpty()
                    ? targets.stream().allMatch(target -> joined(out, caller, callerRange, back, target))
                    : named.stream().anyMatch(target -> joined(out, caller, callerRange, back, target)));
        });
    }

    /** Whether {@code caller}'s route to {@code target} and the one back go over one connection that carries both. */
    private boolean joined(Routes out, Subnet caller, Cidr4 callerRange, Routes back, Subnet target) {
        Cidr4 targetRange = cidr(target).orElse(null);
        if (targetRange == null) {
            return false;
        }
        Route there = out.from(caller, targetRange).orElse(null);
        Route here = back.from(target, callerRange).orElse(null);
        if (there == null || here == null) {
            return false;
        }
        String peering = there.getVpcPeeringConnectionId();
        if (isSet(peering)) {
            return peering.equals(here.getVpcPeeringConnectionId())
                    && ec2.activePeeringJoins(peering, out.vpc(), back.vpc());
        }
        String gateway = there.getTransitGatewayId();
        String other = here.getTransitGatewayId();
        return isSet(gateway) && isSet(other)
                && carries(gateway, out.vpc(), callerRange.network(), other, back.vpc(), targetRange.network())
                && carries(gateway, out.vpc(), callerRange.broadcast(), other, back.vpc(), targetRange.broadcast());
    }

    /** Whether the transit gateway {@code gateway}, with {@code other} when that is another one, carries both ways. */
    private boolean carries(String gateway, VpcRouters.Side from, long address, String other, VpcRouters.Side to,
                            long otherAddress) {
        if (gateway.equals(other)) {
            return ec2.transitGatewayCarriesBothWays(gateway, from, address, to, otherAddress);
        }
        return ec2.availableTransitGatewayPeerings(from.region(), gateway, to.region(), other).stream()
                .anyMatch(attachment -> ec2.transitGatewayCarriesBothWaysOverPeering(gateway, from, address, attachment,
                        other, to, otherAddress));
    }

    /** A VPC's route tables, and what its prefix lists hold. */
    private record Routes(VpcRouters.Side vpc, List<RouteTable> tables, Function<String, List<String>> prefixLists) {

        private Optional<Route> from(Subnet subnet, Cidr4 range) {
            return VpcRouteSelection.toAll(range, vpc.vpcId(), subnet.getSubnetId(), tables, prefixLists);
        }
    }

    private Function<String, List<String>> prefixLists(VpcRouters.Side vpc) {
        return id -> RequestScopes.callAs(vpc.accountId(), vpc.region(),
                () -> ec2.getManagedPrefixListEntries(vpc.region(), id, null).stream().map(PrefixListEntry::getCidr)
                        .toList());
    }

    private boolean substituted(VpcRouters.Side vpc) {
        return networks.isSubstituted(vpc.accountId(), vpc.region(), vpc.vpcId());
    }

    private static VpcRouters.Side side(VpcNetworkOwner vpc) {
        return new VpcRouters.Side(vpc.accountId(), vpc.region(), vpc.vpcId());
    }

    private static Optional<Cidr4> cidr(Subnet subnet) {
        return Cidr4.parse(subnet.getCidrBlock());
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
