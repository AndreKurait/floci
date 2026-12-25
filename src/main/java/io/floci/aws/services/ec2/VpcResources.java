package io.floci.aws.services.ec2;

import io.floci.aws.core.common.docker.ContainerVpcSource;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.SubnetVpcs;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Subnet;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * The VPC a service's resource is in, as {@link HostListenerAddresses#forVpc} asks for it on each connection to the
 * resource's listener. A VPC that cannot be told is {@link VpcResource#UNKNOWN}, which admits no peer in a VPC.
 */
@ApplicationScoped
public class VpcResources implements SubnetVpcs, ContainerVpcSource {

    private static final Logger LOG = Logger.getLogger(VpcResources.class);
    /** The resources warned about at most, so that a churn of them does not grow the memory of it for good. */
    private static final int MAX_WARNED = 1024;

    private final Ec2Service ec2;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Inject
    public VpcResources(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    /**
     * A resource of {@code accountId} in {@code region}, in the VPC {@code vpcId}, or without one in that of
     * {@code subnetIds}, or with neither in the default VPC, where it has addresses in {@code subnetIds}. The VPC may
     * be another account's: naming it there lets that account's workloads in, and none of the namer's.
     */
    public VpcResource in(String accountId, String region, String vpcId, Collection<String> subnetIds) {
        List<String> subnets = named(subnetIds);
        VpcNetworkOwner owner = find(accountId, region, vpcId, subnets, true);
        return VpcNetworkOwner.UNKNOWN.equals(owner) ? VpcResource.UNKNOWN : VpcResource.in(owner, subnets);
    }

    @Override
    public VpcNetworkOwner vpcOf(String accountId, String region, String vpcId, Collection<String> subnetIds) {
        return find(accountId, region, vpcId, named(subnetIds), false);
    }

    private VpcNetworkOwner find(String accountId, String region, String vpcId, List<String> subnets,
                                 boolean inAnyAccount) {
        if (!isSet(accountId) || !isSet(region)) {
            return VpcNetworkOwner.UNKNOWN;
        }
        if (!isSet(vpcId) && subnets.isEmpty()) {
            // The account's own by its id, which stands before the first EC2 call there creates the VPC.
            return new VpcNetworkOwner(accountId, region, ec2.defaultVpcIdOf(accountId, region));
        }
        String vpc = vpcId;
        if (!isSet(vpc)) {
            Set<String> vpcs = (inAnyAccount ? ec2.subnetsNamedInAnyAccount(accountId, region, subnets)
                    : ec2.subnetsNamed(accountId, region, subnets)).stream().map(Subnet::getVpcId)
                    .filter(VpcResources::isSet).collect(Collectors.toSet());
            if (vpcs.size() != 1) {
                return VpcNetworkOwner.UNKNOWN;
            }
            vpc = vpcs.iterator().next();
        }
        if (!inAnyAccount) {
            return ec2.holdsVpc(accountId, region, vpc) && holdsEach(accountId, region, vpc, subnets)
                    ? new VpcNetworkOwner(accountId, region, vpc) : VpcNetworkOwner.UNKNOWN;
        }
        return new VpcNetworkOwner(ec2.accountHoldingVpc(accountId, region, vpc).orElse(accountId), region, vpc);
    }

    /**
     * Whether each of {@code subnets} is one of {@code accountId}'s in {@code vpcId}. A service may take a request that
     * names a VPC with a subnet of another, and a workload is in neither then.
     */
    private boolean holdsEach(String accountId, String region, String vpcId, List<String> subnets) {
        List<Subnet> found = ec2.subnetsNamed(accountId, region, subnets);
        return found.size() == Set.copyOf(subnets).size()
                && found.stream().allMatch(subnet -> vpcId.equals(subnet.getVpcId()));
    }

    /** A resource of {@code accountId} in {@code region} whose service does not record which of its VPCs it is in. */
    public VpcResource inAnyVpcOf(String accountId, String region) {
        return isSet(accountId) && isSet(region) ? VpcResource.inAnyVpcOf(accountId, region) : VpcResource.UNKNOWN;
    }

    /**
     * {@link VpcResource#UNKNOWN}, for {@code resource}, whose subnet group {@code subnetGroup} is not there, as one
     * stored by an older Floci can be; logged once for each.
     */
    public VpcResource withoutItsSubnetGroup(String resource, String subnetGroup) {
        if (warned.size() < MAX_WARNED && warned.add(resource + " " + subnetGroup)) {
            LOG.warnv("{0} names the subnet group {1}, which does not exist, so its VPC cannot be told and no workload"
                    + " in a VPC can connect to it. Create the subnet group to let its VPC in", resource, subnetGroup);
        }
        return VpcResource.UNKNOWN;
    }

    /** An instance's own VPC, whichever others its further interfaces are in. */
    @Override
    public Optional<Told> vpcOfContainer(String containerId, Map<String, String> labels) {
        return ContainerVpcSource.labelled(labels, "ec2").map(named -> ec2.findInstanceForAccount(
                        named.accountId(), named.region(), named.resourceId())
                .map(instance -> Told.of(this, named.accountId(), named.region(), instance.getVpcId(),
                        named(Collections.singleton(instance.getSubnetId())), instance.getSecurityGroups().stream()
                                .map(GroupIdentifier::getGroupId).toList())).orElse(Told.UNKNOWN));
    }

    private static List<String> named(Collection<String> subnetIds) {
        return subnetIds == null ? List.of() : subnetIds.stream().filter(VpcResources::isSet).toList();
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
