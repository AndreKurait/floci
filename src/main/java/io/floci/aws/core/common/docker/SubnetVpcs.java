package io.floci.aws.core.common.docker;

import java.util.Collection;

/** Tells the VPC of a workload from what its request named. */
@FunctionalInterface
public interface SubnetVpcs {

    /**
     * The VPC of what {@code accountId} has in {@code region} in the VPC {@code vpcId}, or without one in
     * {@code subnetIds}, or with neither in the default VPC, where a service puts what is given no subnets.
     * {@link VpcNetworkOwner#UNKNOWN} when that cannot be told, as of subnets that are not there or are in two VPCs, or
     * of what only another account holds: a request can name any id, and that does not put its workload in there.
     */
    VpcNetworkOwner vpcOf(String accountId, String region, String vpcId, Collection<String> subnetIds);
}
