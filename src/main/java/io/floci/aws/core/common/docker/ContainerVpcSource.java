package io.floci.aws.core.common.docker;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * A service that tells the VPC and the security groups of a container it runs from the record of what the container is
 * for: an instance's, or those a job's request named. A service that has them at hand where it makes the container says
 * them with a label instead ({@link ContainerBuilder.Builder#inVpcOf}).
 */
public interface ContainerVpcSource {

    /**
     * What a service tells of a container's workload.
     *
     * @param vpc    the VPC it is in, or null for none
     * @param groups its security groups there, or null when they are not known
     */
    record Told(VpcNetworkOwner vpc, WorkloadGroups groups) {

        public static final Told NO_VPC = new Told(null);
        /** It is in one that cannot be told. */
        public static final Told UNKNOWN = new Told(VpcNetworkOwner.UNKNOWN);

        public Told(VpcNetworkOwner vpc) {
            this(vpc, null);
        }

        /**
         * In the VPC {@code vpcId} or that of {@code subnetIds} as {@code vpcs} finds it; with neither, in none.
         * There it has {@code accountId}'s security groups {@code securityGroupIds}, null or none for unknown ones.
         */
        public static Told of(SubnetVpcs vpcs, String accountId, String region, String vpcId,
                              Collection<String> subnetIds, Collection<String> securityGroupIds) {
            boolean named = vpcId != null && !vpcId.isBlank() || subnetIds != null && !subnetIds.isEmpty();
            return named ? new Told(vpcs.vpcOf(accountId, region, vpcId, subnetIds),
                    WorkloadGroups.of(accountId, securityGroupIds)) : NO_VPC;
        }
    }

    /**
     * The VPC of the container {@code containerId} with the labels {@code labels}; empty when it is none of this
     * service's, and {@link Told#UNKNOWN} when it is one and no record of what it is for is left.
     */
    Optional<Told> vpcOfContainer(String containerId, Map<String, String> labels);

    /** What Floci's labels say a container is for. */
    record Labelled(String accountId, String region, String resourceId) {}

    /** What the labels say a container of {@code service} is for; empty for another service's, or without its id. */
    static Optional<Labelled> labelled(Map<String, String> labels, String service) {
        String resourceId = ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.RESOURCE_ID_LABEL);
        return resourceId != null
                && service.equals(ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.SERVICE_LABEL))
                ? Optional.of(new Labelled(ContainerStorageHelper.labelValue(labels,
                        ContainerStorageHelper.ACCOUNT_LABEL), ContainerStorageHelper.labelValue(labels,
                        ContainerStorageHelper.REGION_LABEL), resourceId)) : Optional.empty();
    }
}
