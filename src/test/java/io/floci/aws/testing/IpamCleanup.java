package io.floci.aws.testing;

import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ec2.model.IpamScopeType;

import java.util.Comparator;

/** Takes IPAMs away again. A pool in a public scope has to be emptied first: {@code Cascade} doesn't do that. */
public final class IpamCleanup {

    private IpamCleanup() {
    }

    /** Deletes an IPAM with all its pools, once no address or subnet has a block of a public one. */
    public static void delete(Ec2Client ec2, Ipam ipam) {
        ec2.describeIpamPools(request -> {}).ipamPools().stream()
                .filter(pool -> pool.ipamArn().equals(ipam.ipamArn()) && pool.ipamScopeType() == IpamScopeType.PUBLIC)
                .sorted(Comparator.comparing(IpamPool::poolDepth).reversed())
                .forEach(pool -> emptyAndDelete(ec2, pool.ipamPoolId()));
        ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()).cascade(true));
    }

    /** Releases what a pool has allocated, takes its CIDRs back and deletes it. */
    public static void emptyAndDelete(Ec2Client ec2, String poolId) {
        ec2.getIpamPoolAllocations(request -> request.ipamPoolId(poolId)).ipamPoolAllocations()
                .forEach(allocation -> ec2.releaseIpamPoolAllocation(request -> request.ipamPoolId(poolId)
                        .ipamPoolAllocationId(allocation.ipamPoolAllocationId()).cidr(allocation.cidr())));
        ec2.getIpamPoolCidrs(request -> request.ipamPoolId(poolId)).ipamPoolCidrs()
                .forEach(block -> ec2.deprovisionIpamPoolCidr(request -> request.ipamPoolId(poolId)
                        .cidr(block.cidr())));
        ec2.deleteIpamPool(request -> request.ipamPoolId(poolId));
    }
}
