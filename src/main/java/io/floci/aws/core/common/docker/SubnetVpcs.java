package io.floci.aws.core.common.docker;

import java.util.Collection;

/** Tells the VPC of a resource or a workload from what its request named. */
@FunctionalInterface
public interface SubnetVpcs {

    /**
     * The VPC of what {@code accountId} has in {@code region} in the VPC {@code vpcId}, or without one in
     * {@code subnetIds}, or with neither in the default VPC, where a service puts what is given no subnets. The VPC may
     * be another account's, shared with it. {@link VpcNetworkOwner#UNKNOWN} when that cannot be told, as of subnets
     * that are not there or are in two VPCs.
     */
    VpcNetworkOwner vpcOf(String accountId, String region, String vpcId, Collection<String> subnetIds);
}
