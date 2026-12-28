package io.floci.aws.services.ec2;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The ids EC2 resources have and the type each prefix stands for, as the Service Reference names the types. */
final class Ec2IdTypes {

    // An EC2 id is a known resource prefix, a hyphen and either 8 or more hex digits (8, 17, or 33
    // for an IPAM pool allocation) or a UUID (EC2 Fleet and Spot Fleet requests). Longer prefixes
    // come first so that eni-attach- is read as one type, not as eni-.
    private static final String PREFIXES = "(cvpn-endpoint|subnet-cidr-assoc|vpc-cidr-assoc"
            + "|ipam-pool-alloc|ipam-scope|ipam-pool|ipam"
            + "|traf-mir-fil|traf-mir-tar|iip-assoc|eni-attach|tgw-attach|tgw-rtb|vpce-svc|vpcec|aclassoc|eipassoc"
            + "|eipalloc|rtbassoc|subnet|fleet|cagw|dopt|eice|eigw|snap|vpce|acl|ami|cgw|eni|igw|key|nat|pcx|rtb|scr"
            + "|sfr|sgr|sir|tgw|tms|vgw|vol|vpc|vpn|cr|fl|lt|pg|pl|sg|h|i|r)-";
    private static final String DIGITS = "[0-9a-f]{8,}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    static final Pattern ID = Pattern.compile(PREFIXES + "(?:" + DIGITS + ")");
    static final Pattern PREFIX = Pattern.compile(PREFIXES);
    /** As {@link #ID}, or the name a default VPC or security group kept from before their ids were the account's. */
    private static final Pattern HELD_ID = Pattern.compile(PREFIXES + "(?:" + DIGITS + "|default(?:-[a-z0-9-]+)?)");

    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("acl", "network-acl"),
            Map.entry("ami", Ec2ResourceType.IMAGE.typeName()),
            Map.entry("cagw", "carrier-gateway"),
            Map.entry("cgw", "customer-gateway"),
            Map.entry("cr", Ec2ResourceType.CAPACITY_RESERVATION.typeName()),
            Map.entry("cvpn-endpoint", "client-vpn-endpoint"),
            Map.entry("dopt", "dhcp-options"),
            Map.entry("eice", Ec2ResourceType.INSTANCE_CONNECT_ENDPOINT.typeName()),
            Map.entry("eigw", "egress-only-internet-gateway"),
            Map.entry("eipalloc", Ec2ResourceType.ELASTIC_IP.typeName()),
            Map.entry("eni", Ec2ResourceType.NETWORK_INTERFACE.typeName()),
            Map.entry("fl", "vpc-flow-log"),
            Map.entry("fleet", "fleet"),
            Map.entry("h", "dedicated-host"),
            Map.entry("i", Ec2ResourceType.INSTANCE.typeName()),
            Map.entry("igw", Ec2ResourceType.INTERNET_GATEWAY.typeName()),
            Map.entry("ipam", Ec2ResourceType.IPAM.typeName()),
            Map.entry("ipam-pool", Ec2ResourceType.IPAM_POOL.typeName()),
            Map.entry("ipam-pool-alloc", "ipam-pool-allocation"),
            Map.entry("ipam-scope", Ec2ResourceType.IPAM_SCOPE.typeName()),
            Map.entry("key", Ec2ResourceType.KEY_PAIR.typeName()),
            Map.entry("lt", Ec2ResourceType.LAUNCH_TEMPLATE.typeName()),
            Map.entry("nat", Ec2ResourceType.NAT_GATEWAY.typeName()),
            Map.entry("pcx", Ec2ResourceType.VPC_PEERING_CONNECTION.typeName()),
            Map.entry("pg", Ec2ResourceType.PLACEMENT_GROUP.typeName()),
            Map.entry("pl", Ec2ResourceType.PREFIX_LIST.typeName()),
            Map.entry("rtb", Ec2ResourceType.ROUTE_TABLE.typeName()),
            Map.entry("scr", Ec2ResourceType.SUBNET_CIDR_RESERVATION.typeName()),
            Map.entry("sfr", "spot-fleet-request"),
            Map.entry("sg", Ec2ResourceType.SECURITY_GROUP.typeName()),
            Map.entry("sgr", Ec2ResourceType.SECURITY_GROUP_RULE.typeName()),
            Map.entry("sir", Ec2ResourceType.SPOT_INSTANCES_REQUEST.typeName()),
            Map.entry("snap", Ec2ResourceType.SNAPSHOT.typeName()),
            Map.entry("subnet", Ec2ResourceType.SUBNET.typeName()),
            Map.entry("tgw", Ec2ResourceType.TRANSIT_GATEWAY.typeName()),
            Map.entry("tgw-attach", "transit-gateway-attachment"),
            Map.entry("tgw-rtb", "transit-gateway-route-table"),
            Map.entry("tms", "traffic-mirror-session"),
            Map.entry("traf-mir-fil", "traffic-mirror-filter"),
            Map.entry("traf-mir-tar", "traffic-mirror-target"),
            Map.entry("vgw", Ec2ResourceType.VPN_GATEWAY.typeName()),
            Map.entry("vol", Ec2ResourceType.VOLUME.typeName()),
            Map.entry("vpc", Ec2ResourceType.VPC.typeName()),
            Map.entry("vpce", Ec2ResourceType.VPC_ENDPOINT.typeName()),
            Map.entry("vpce-svc", "vpc-endpoint-service"),
            Map.entry("vpcec", Ec2ResourceType.VPC_ENCRYPTION_CONTROL.typeName()),
            Map.entry("vpn", "vpn-connection"));

    private Ec2IdTypes() {
    }

    /** The type of the resource {@code id} names, empty for an id in no form EC2's have or of no type known here. */
    static Optional<String> of(String id) {
        return type(HELD_ID.matcher(id), true);
    }

    /** The type the prefix of a held resource's id stands for, whatever follows it. */
    static Optional<String> ofHeld(String id) {
        return type(PREFIX.matcher(id), false);
    }

    private static Optional<String> type(Matcher matcher, boolean whole) {
        return (whole ? matcher.matches() : matcher.lookingAt())
                ? Optional.ofNullable(TYPES.get(matcher.group(1))) : Optional.empty();
    }
}
