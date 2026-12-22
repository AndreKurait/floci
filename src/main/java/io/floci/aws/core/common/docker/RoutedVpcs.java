package io.floci.aws.core.common.docker;

import java.net.InetAddress;

/**
 * Whether a peer in another VPC reaches a resource in a VPC as AWS routes it, through a peering connection or a transit
 * gateway, both ways. Asked off the event loop, and only for a peer in another VPC than the resource's.
 */
@FunctionalInterface
public interface RoutedVpcs {

    /** No VPC reaches another: only the resource's own VPC's peers are admitted. */
    RoutedVpcs NONE = (peer, peerVpc, place) -> false;

    /**
     * Whether {@code peer}, its address in {@code peerVpc}, reaches the resource's subnets at {@code place} and is
     * reached back; {@code peer} is null when only its VPC is known.
     */
    boolean reachesBothWays(InetAddress peer, VpcNetworkOwner peerVpc, VpcResource.Place place);
}
