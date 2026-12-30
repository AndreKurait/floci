package io.floci.aws.services.ec2;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Implemented by services whose resources reference EC2 subnets, VPCs, security groups or Elastic IPs, so
 * DeleteSubnet, DeleteVpc, DeleteSecurityGroup and ReleaseAddress refuse to remove one that is still in use. Answers
 * come from the owning service's current, account-scoped state, as plain reads that take no lock of that service.
 *
 * <p>A service records a reference inside {@link Ec2Service#supplyWithSubnetReferencesHeld}, which
 * holds the lock EC2 holds while it asks these questions and deletes, so a delete cannot pass its
 * check while a reference is being published.
 */
public interface VpcDependencyProvider {
    boolean hasSubnetDependency(String region, String subnetId);

    boolean hasVpcDependency(String region, String vpcId);

    /** Whether a network interface of one of the service's resources has the security group. */
    default boolean hasSecurityGroupDependency(String region, String groupId) {
        return false;
    }

    /**
     * Whether a resource of an account other than the caller's names the subnet, which that account made in a subnet
     * shared with it through AWS RAM. It pins the subnet of its owner as the owner's own do, and goes on doing so after
     * the share has ended. Not asked about a VPC: a VPC a resource is in has the subnet it is in. The service records
     * such a resource inside {@link Ec2Service#supplyWithSubnetReferencesHeld}, as it does any other. A resource of an
     * account for which {@code accountHoldsSubnet} is true does not count: that account has a subnet of the same id
     * of its own, as default subnets that earlier versions stored do in every account, and the resource names that.
     */
    default boolean hasSubnetDependencyOfOtherAccounts(String region, String subnetId,
                                                       Predicate<String> accountHoldsSubnet) {
        return false;
    }

    /**
     * The id of the association by which a resource of the service has an Elastic IP. The service records one inside
     * {@link Ec2Service#runWithAddressesHeld}.
     */
    default Optional<String> elasticIpAssociation(String region, String allocationId) {
        return Optional.empty();
    }

    /**
     * The private IPv4 addresses, by subnet, that resources of the service have without a network interface that EC2
     * knows. The service records one inside {@link Ec2Service#runWithAddressesHeld}.
     */
    default Map<String, Set<String>> privateIpsBySubnet(String region) {
        return Map.of();
    }

    /** The same for IPv6 addresses, of all subnets. */
    default Set<String> ipv6Addresses(String region) {
        return Set.of();
    }

    /** What the service has in the VPC that keeps it from enforcing encryption in transit. */
    default List<VpcEncryptionBlocker> encryptionBlockers(String region, String vpcId) {
        return List.of();
    }

    /** Called with the lock held once the VPC is deleted, for a service whose resources go with their VPC. */
    default void vpcDeleted(String region, String vpcId) {
    }
}
