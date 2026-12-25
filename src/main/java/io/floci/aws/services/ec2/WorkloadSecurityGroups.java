package io.floci.aws.services.ec2;

import io.floci.aws.core.common.docker.VpcNetworkOwner;

import java.util.Optional;

/** Knows the security groups of workloads Floci runs in a VPC, by the address their connections to Floci come from. */
public interface WorkloadSecurityGroups {

    /**
     * The workload whose connections come from {@code address}, an IP literal, when it is one of these and is in
     * {@code vpc}: its address in the VPC, null when it has none known, its account and its security groups.
     */
    Optional<SecurityGroupPolicy.Peer> peerAt(String address, VpcNetworkOwner vpc);
}
