package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ResourceSecurityGroups;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.common.docker.WorkloadGroups;
import io.floci.aws.services.ec2.model.SecurityGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Decides by the inbound rules of a resource's security groups, as EC2 has them at the time, which workloads in a VPC
 * reach a resource Floci serves itself, such as an OpenSearch domain. A workload is known by its own groups, its
 * account and its address in its VPC ({@link WorkloadSecurityGroups}), or by the groups its container was started with
 * ({@link WorkloadGroups}). One whose groups Floci doesn't know is let in by the rules that name its address alone, and
 * one whose address in its VPC isn't known either by none.
 */
@ApplicationScoped
public class ResourceIngressRules implements ResourceSecurityGroups {

    private final Ec2Service ec2;
    private final Instance<WorkloadSecurityGroups> workloads;

    @Inject
    public ResourceIngressRules(Ec2Service ec2, Instance<WorkloadSecurityGroups> workloads) {
        this.ec2 = ec2;
        this.workloads = workloads;
    }

    @Override
    public boolean enforced() {
        return ec2.isSecurityGroupEnforcementEnabled();
    }

    @Override
    public Optional<String> refusal(VpcResource.Place place, VpcNetworkOwner peerVpc, InetAddress peer,
                                    InetAddress addressInVpc, Supplier<Optional<WorkloadGroups>> container) {
        VpcResource.Ingress ingress = place.ingress();
        List<SecurityGroupPolicy.Peer> known = known(peer, peerVpc);
        if (known.isEmpty() && addressInVpc != null && !addressInVpc.equals(peer)) {
            known = known(addressInVpc, peerVpc);
        }
        if (known.size() > 1) {
            return Optional.of("more than one workload in its VPC is known by its address, so the security groups of "
                    + ingress.resource() + " cannot decide on it");
        }
        WorkloadGroups told = known.isEmpty() ? container.get().orElse(null) : null;
        SecurityGroupPolicy.Peer caller = known.isEmpty()
                ? new SecurityGroupPolicy.Peer(addressInVpc == null ? null : addressInVpc.getHostAddress(),
                        told == null ? peerVpc.accountId() : told.accountId(), peerVpc.vpcId(),
                        told == null ? Set.of() : told.ids())
                : known.getFirst();
        if (admits(ingress, place.vpc(), caller)) {
            return Optional.empty();
        }
        String who = known.isEmpty() && told == null ? "a workload whose security groups Floci does not know"
                : caller.groupIds().isEmpty() ? "in no security group"
                : "in " + String.join(", ", caller.groupIds().stream().sorted().toList());
        return Optional.of(describe(ingress) + " no inbound rule for tcp port " + ingress.port() + " that admits it, "
                + who);
    }

    private List<SecurityGroupPolicy.Peer> known(InetAddress address, VpcNetworkOwner vpc) {
        return workloads.stream().flatMap(source -> source.peerAt(address.getHostAddress(), vpc).stream()).distinct()
                .toList();
    }

    private boolean admits(VpcResource.Ingress ingress, VpcNetworkOwner vpc, SecurityGroupPolicy.Peer caller) {
        // A VPC's default group is its owner's; the others are the resource's account's, in a shared VPC too.
        String owner = ingress.groupIds().isEmpty() ? vpc.accountId() : ingress.accountId();
        try {
            return RequestScopes.callAs(owner, vpc.region(), () -> {
                List<SecurityGroup> groups = ingress.groupIds().isEmpty()
                        ? ec2.defaultSecurityGroupOf(vpc.region(), vpc.vpcId()).stream().toList()
                        : ec2.describeSecurityGroups(vpc.region(), ingress.groupIds(), List.of(), Map.of());
                return SecurityGroupPolicy.allows(groups, false, "tcp", ingress.port(), -1, caller,
                        ec2.policyPrefixLists(owner, vpc.region(), groups));
            });
        } catch (AwsException e) {
            // EC2 has no such group or VPC, so it has no rule that admits anyone.
            return false;
        }
    }

    private static String describe(VpcResource.Ingress ingress) {
        return ingress.groupIds().isEmpty() ? "the default security group of the VPC of " + ingress.resource() + " has"
                : "the security groups of " + ingress.resource() + " (" + String.join(", ", ingress.groupIds())
                        + ") have";
    }
}
