package io.floci.aws.services.ec2;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Implemented by services whose resources reference EC2 subnets, VPCs or Elastic IPs, so DeleteSubnet,
 * DeleteVpc and ReleaseAddress refuse to remove one that is still in use. Answers come from the owning service's
 * current, account-scoped state, as plain reads that take no lock of that service.
 *
 * <p>A service records a reference inside {@link Ec2Service#supplyWithSubnetReferencesHeld}, which
 * holds the lock EC2 holds while it asks these questions and deletes, so a delete cannot pass its
 * check while a reference is being published.
 */
public interface VpcDependencyProvider {
    boolean hasSubnetDependency(String region, String subnetId);

    boolean hasVpcDependency(String region, String vpcId);

    /**
     * Whether a resource of an account other than the caller's names the subnet, which that account made in a subnet
     * shared with it through AWS RAM. It pins the subnet of its owner as the owner's own do, and goes on doing so after
     * the share has ended. Not asked about a VPC: a VPC a resource is in has the subnet it is in. The service records
     * such a resource inside {@link Ec2Service#supplyWithSubnetReferencesHeld}, as it does any other.
     */
    default boolean hasSubnetDependencyOfOtherAccounts(String region, String subnetId) {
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
}
