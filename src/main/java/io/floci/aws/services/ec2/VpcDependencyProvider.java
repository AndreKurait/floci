package io.floci.aws.services.ec2;

import java.util.Optional;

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
     * The id of the association by which a resource of the service has an Elastic IP. The service records one inside
     * {@link Ec2Service#runWithAddressesHeld}.
     */
    default Optional<String> elasticIpAssociation(String region, String allocationId) {
        return Optional.empty();
    }
}
