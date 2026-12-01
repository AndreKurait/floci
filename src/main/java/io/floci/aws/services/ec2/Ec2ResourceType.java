package io.floci.aws.services.ec2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum Ec2ResourceType implements ArnResourcePrefix {
    SECURITY_GROUP("security-group/"),
    INSTANCE_CONNECT_ENDPOINT("instance-connect-endpoint/"),
    INSTANCE("instance/"),
    TRANSIT_GATEWAY("transit-gateway/"),
    SUBNET("subnet/"),
    CAPACITY_RESERVATION("capacity-reservation/"),
    LAUNCH_TEMPLATE("launch-template/"),
    PLACEMENT_GROUP("placement-group/"),
    PREFIX_LIST("prefix-list/"),
    NETWORK_INTERFACE("network-interface/"),
    IPAM("ipam/"),
    IPAM_SCOPE("ipam-scope/"),
    IPAM_POOL("ipam-pool/");

    private final String prefix;

    Ec2ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
