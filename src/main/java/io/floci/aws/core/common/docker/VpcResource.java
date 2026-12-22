package io.floci.aws.core.common.docker;

import java.util.List;
import java.util.stream.Stream;

/**
 * A resource in a VPC, as the admission of its listener asks about it ({@link HostListenerAddresses#forVpc}): each
 * place it has addresses in. Most have one; an RDS proxy has its own and one for each of its endpoints.
 */
public record VpcResource(List<Place> places) {

    /** A resource whose VPC could not be told: no peer in a VPC is admitted to it. */
    public static final VpcResource UNKNOWN = new VpcResource(List.of());

    /**
     * A VPC, and the subnets there the resource has addresses in, whose route tables send its answers back to a peer in
     * another VPC; empty when they are not known.
     */
    public record Place(VpcNetworkOwner vpc, List<String> subnetIds) {

        public Place {
            subnetIds = subnetIds == null ? List.of() : List.copyOf(subnetIds);
        }

        private boolean holds(VpcNetworkOwner peerVpc) {
            return vpc.vpcId() == null ? vpc.accountId().equals(peerVpc.accountId())
                    && vpc.region().equals(peerVpc.region()) : vpc.equals(peerVpc);
        }
    }

    public VpcResource {
        places = List.copyOf(places);
    }

    /** A resource with addresses in {@code subnetIds} of {@code vpc}. */
    public static VpcResource in(VpcNetworkOwner vpc, List<String> subnetIds) {
        return new VpcResource(List.of(new Place(vpc, subnetIds)));
    }

    /** A resource in a VPC of {@code accountId} in {@code region} its service does not record: any of them may be. */
    public static VpcResource inAnyVpcOf(String accountId, String region) {
        return in(new VpcNetworkOwner(accountId, region, null), List.of());
    }

    /** This resource, with {@code other}'s places too. */
    public VpcResource and(VpcResource other) {
        return new VpcResource(Stream.concat(places.stream(), other.places().stream()).toList());
    }

    /** Whether {@code peerVpc} is a VPC this resource is in; one that could not be told is not. */
    boolean in(VpcNetworkOwner peerVpc) {
        return peerVpc.told() && places.stream().anyMatch(place -> place.holds(peerVpc));
    }
}
