package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Set;

/**
 * The resources a VPC in enforce mode can hold although their traffic may be unencrypted, each only once it is
 * excluded. A stored control names them by these constants.
 */
@RegisterForReflection
public enum VpcEncryptionExclusion {
    API_GATEWAY_V2("ApiGatewayV2"),
    EGRESS_ONLY_INTERNET_GATEWAY("EgressOnlyInternetGateway"),
    ELASTIC_FILE_SYSTEM("ElasticFileSystem"),
    GLOBAL_ACCELERATOR("GlobalAccelerator"),
    INTERNET_GATEWAY("InternetGateway"),
    LAMBDA("Lambda"),
    NAT_GATEWAY("NatGateway"),
    VIRTUAL_PRIVATE_GATEWAY("VirtualPrivateGateway"),
    VPC_LATTICE("VpcLattice"),
    VPC_PEERING("VpcPeering");

    private final String member;

    VpcEncryptionExclusion(String member) {
        this.member = member;
    }

    /** Its name in the account's setting and in {@code ResourceExclusions}: {@code InternetGateway}. */
    public String member() {
        return member;
    }

    /** Its name in a VPC's setting: {@code InternetGatewayExclusion}. */
    public String exclusionMember() {
        return member + "Exclusion";
    }

    /** Its name in an answer: {@code internetGateway}. */
    public String element() {
        return Character.toLowerCase(member.charAt(0)) + member.substring(1);
    }

    /** Its state in a control that excludes {@code excluded}. */
    public String stateIn(Set<VpcEncryptionExclusion> excluded) {
        return excluded.contains(this) ? "enabled" : "disabled";
    }
}
