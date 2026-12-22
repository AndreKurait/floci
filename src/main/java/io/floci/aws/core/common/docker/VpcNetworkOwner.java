package io.floci.aws.core.common.docker;

/**
 * The VPC a Docker network carries: the account, Region and id of the VPC whose subnets it routes. A listener of a
 * resource in a VPC admits, through {@link HostListenerAddresses#forVpc}, the peers its VPC's networks hold.
 */
public record VpcNetworkOwner(String accountId, String region, String vpcId) {

    /**
     * A VPC that cannot be told: that of a network known only to be a VPC's, or of a resource known only to be in one.
     * It is no other VPC's, nor its own: a listener of a resource in a VPC refuses a peer on such a network, and one of
     * such a resource refuses every peer on a VPC's network.
     */
    public static final VpcNetworkOwner UNKNOWN = new VpcNetworkOwner("", "", "");

    /** Whether this names a VPC: its account, its Region and its id. */
    boolean told() {
        return named(accountId) && named(region) && named(vpcId);
    }

    /** Whether this and {@code other} are one VPC; never when either cannot be told. */
    boolean sameVpcAs(VpcNetworkOwner other) {
        return told() && equals(other);
    }

    private static boolean named(String part) {
        return part != null && !part.isBlank();
    }
}
