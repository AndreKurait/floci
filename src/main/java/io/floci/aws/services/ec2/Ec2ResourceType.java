package io.floci.aws.services.ec2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum Ec2ResourceType implements ArnResourcePrefix {
    SECURITY_GROUP("security-group/"),
    SECURITY_GROUP_RULE("security-group-rule/"),
    SPOT_INSTANCES_REQUEST("spot-instances-request/"),
    INSTANCE_CONNECT_ENDPOINT("instance-connect-endpoint/"),
    INSTANCE("instance/"),
    TRANSIT_GATEWAY("transit-gateway/"),
    SUBNET("subnet/"),
    SUBNET_CIDR_RESERVATION("subnet-cidr-reservation/"),
    CAPACITY_RESERVATION("capacity-reservation/"),
    LAUNCH_TEMPLATE("launch-template/"),
    PLACEMENT_GROUP("placement-group/"),
    PREFIX_LIST("prefix-list/"),
    NETWORK_INTERFACE("network-interface/"),
    IPAM("ipam/"),
    IPAM_SCOPE("ipam-scope/"),
    IPAM_POOL("ipam-pool/"),
    IMAGE("image/"),
    SNAPSHOT("snapshot/"),
    VOLUME("volume/"),
    KEY_PAIR("key-pair/"),
    ELASTIC_IP("elastic-ip/"),
    VPC_ENDPOINT("vpc-endpoint/"),
    VPC_ENCRYPTION_CONTROL("vpc-encryption-control/"),
    VPC("vpc/"),
    ROUTE_TABLE("route-table/"),
    INTERNET_GATEWAY("internet-gateway/"),
    VPN_GATEWAY("vpn-gateway/"),
    NAT_GATEWAY("natgateway/"),
    VPC_PEERING_CONNECTION("vpc-peering-connection/");

    private final String prefix;

    Ec2ResourceType(String prefix) {
        this.prefix = prefix;
    }

    public String typeName() {
        return prefix.substring(0, prefix.length() - 1);
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
