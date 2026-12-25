package io.floci.aws.core.common.docker;

import jakarta.enterprise.inject.Instance;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tells a container builder the VPC of a request without EC2: the one the request names, or {@code vpc-of-} its
 * subnets.
 */
public final class NamedSubnetVpcs {

    private NamedSubnetVpcs() {}

    /** {@code builder}, told the VPCs of the requests it makes containers for. */
    @SuppressWarnings("unchecked")
    public static ContainerBuilder tell(ContainerBuilder builder) {
        Instance<SubnetVpcs> vpcs = mock(Instance.class);
        when(vpcs.isResolvable()).thenReturn(true);
        when(vpcs.get()).thenReturn((accountId, region, vpcId, subnetIds) -> new VpcNetworkOwner(accountId, region,
                vpcId != null ? vpcId : "vpc-of-" + String.join("+", subnetIds)));
        builder.subnetVpcs = vpcs;
        return builder;
    }

    /**
     * What {@code spec}'s label tells: {@code account/region/vpc}, with {@code /account/groups} where those are known,
     * {@code none} or {@code untold}.
     */
    public static String of(ContainerSpec spec) {
        String label = spec.labels().get(WorkloadVpcLabel.KEY);
        return label == null || !label.contains("@") ? label : label.substring(0, label.indexOf('@'));
    }
}
