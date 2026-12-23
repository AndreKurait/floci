package io.floci.aws.testing;

import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.VpcResources;

import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Names the VPC of a resource by what its service asked for, without EC2: the VPC it named, or {@code default}
 * without one or any subnet, or {@code of its subnets}.
 */
public final class NamedVpcs extends VpcResources {

    public static final String DEFAULT = "default";
    public static final String OF_ITS_SUBNETS = "of its subnets";

    public NamedVpcs() {
        super(null);
    }

    @Override
    public VpcResource in(String accountId, String region, String vpcId, Collection<String> subnetIds) {
        String[] subnets = subnetIds == null ? new String[0] : subnetIds.toArray(String[]::new);
        return named(accountId, region, vpcId != null ? vpcId : subnets.length == 0 ? DEFAULT : OF_ITS_SUBNETS,
                subnets);
    }

    /** The same, in one name that tells the subnets too: {@code of subnet-1+subnet-2}. */
    @Override
    public VpcNetworkOwner vpcOf(String accountId, String region, String vpcId, Collection<String> subnetIds) {
        String subnets = subnetIds == null || subnetIds.isEmpty() ? DEFAULT
                : "of " + String.join("+", new TreeSet<>(subnetIds));
        return new VpcNetworkOwner(accountId, region, vpcId != null ? vpcId : subnets);
    }

    /** What {@link #in} answers for a resource of these. */
    public static VpcResource named(String accountId, String region, String vpcId, String... subnetIds) {
        List<String> subnets = Stream.of(subnetIds).sorted().toList();
        return VpcResource.in(new VpcNetworkOwner(accountId, region, vpcId), subnets);
    }
}
