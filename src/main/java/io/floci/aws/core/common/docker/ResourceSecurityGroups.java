package io.floci.aws.core.common.docker;

import java.net.InetAddress;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Whether the security groups of a resource in a VPC let a workload in, where Floci serves the resource itself and no
 * firewall of the workload's own can tell. Asked off the event loop, and only for a workload in a VPC that reaches the
 * resource's.
 */
public interface ResourceSecurityGroups {

    /** Where security groups are not enforced: they let every workload in. */
    ResourceSecurityGroups NONE = new ResourceSecurityGroups() {
        @Override
        public boolean enforced() {
            return false;
        }

        @Override
        public Optional<String> refusal(VpcResource.Place place, VpcNetworkOwner peerVpc, InetAddress peer,
                                        InetAddress addressInVpc, Supplier<Optional<WorkloadGroups>> container) {
            return Optional.empty();
        }
    };

    /** Whether Floci enforces security groups; while it doesn't, nothing is asked. */
    boolean enforced();

    /**
     * Why the {@link VpcResource.Ingress} of {@code place} does not let the workload at {@code peer} in, in words for
     * the log; empty when it does.
     *
     * @param peerVpc      the VPC the workload is in
     * @param addressInVpc its address there, which may be another than {@code peer}; null when that is not known
     * @param container    reads what the workload's container tells of its groups, for one nothing else knows; may
     *                     wait for Docker
     */
    Optional<String> refusal(VpcResource.Place place, VpcNetworkOwner peerVpc, InetAddress peer,
                             InetAddress addressInVpc, Supplier<Optional<WorkloadGroups>> container);
}
