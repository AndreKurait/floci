package io.floci.aws.core.common.docker;

import java.net.InetAddress;

/**
 * Whether a peer on another VPC's network reaches a listener of a resource in a VPC as AWS routes it, through a
 * peering connection or a transit gateway, both ways. Asked off the event loop, and only for a peer in another VPC.
 */
@FunctionalInterface
public interface RoutedVpcs {

    /** No VPC reaches another: only the resource's own VPC's peers are admitted. */
    RoutedVpcs NONE = (peer, peerVpc, owner) -> false;

    /** Whether {@code peer}, on {@code peerVpc}'s network, reaches {@code owner}'s VPC and is reached back. */
    boolean reachesBothWays(InetAddress peer, VpcNetworkOwner peerVpc, VpcNetworkOwner owner);
}
