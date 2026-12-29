package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Evaluates the live permissions on security groups, rather than the separately stored rule records. */
public final class SecurityGroupPolicy {

    private static final Pattern IPV4_FORM = Pattern.compile("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
    private static final Pattern IPV6_FORM = Pattern.compile("[0-9a-fA-F:.]+");

    private SecurityGroupPolicy() {}

    public record Peer(String logicalAddress, String accountId, String vpcId, Set<String> groupIds) {}

    public static boolean allows(List<SecurityGroup> groups, boolean egress, String protocol,
                                 int port, int icmpCode, Peer peer,
                                 Map<String, List<String>> prefixLists) {
        if (groups == null || peer == null || protocol == null) {
            return false;
        }
        for (SecurityGroup group : groups) {
            List<IpPermission> permissions = egress
                    ? group.getIpPermissionsEgress() : group.getIpPermissions();
            if (permissions == null) {
                continue;
            }
            for (IpPermission permission : permissions) {
                if (matchesProtocol(permission, protocol, port, icmpCode)
                        && matchesPeer(group, permission, peer, prefixLists)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesProtocol(IpPermission permission, String protocol, int port, int icmpCode) {
        String ruleProtocol = permission.getIpProtocol();
        if ("-1".equals(ruleProtocol)) {
            return true;
        }
        if (!Objects.equals(normalizeProtocol(ruleProtocol), normalizeProtocol(protocol))) {
            return false;
        }
        if ("tcp".equals(normalizeProtocol(protocol)) || "udp".equals(normalizeProtocol(protocol))) {
            Integer from = permission.getFromPort();
            Integer to = permission.getToPort();
            return from != null && to != null && port >= from && port <= to;
        }
        if ("icmp".equals(normalizeProtocol(protocol)) || "icmpv6".equals(normalizeProtocol(protocol))) {
            Integer type = permission.getFromPort();
            Integer code = permission.getToPort();
            return (type == null || type == -1 || type == port)
                    && (code == null || code == -1 || code == icmpCode);
        }
        return true;
    }

    /**
     * Protocol and ports as AWS compares rules: protocol spellings collapse to one, and a protocol without ports
     * ({@link #hasPorts}) has none, whatever a request names.
     */
    public static String ruleShape(IpPermission permission) {
        return ruleShape(permission.getIpProtocol(), permission.getFromPort(), permission.getToPort());
    }

    static String ruleShape(String ipProtocol, Integer fromPort, Integer toPort) {
        String protocol = normalizeProtocol(ipProtocol);
        return hasPorts(protocol)
                ? protocol + "|" + keptPort(protocol, fromPort) + "|" + keptPort(protocol, toPort) : protocol;
    }

    /** A port as AWS keeps it: none for a protocol without ports, and every ICMP type or code where none is named. */
    static Integer keptPort(String ipProtocol, Integer port) {
        String protocol = normalizeProtocol(ipProtocol);
        if (!hasPorts(protocol)) {
            return null;
        }
        return port == null && protocol.startsWith("icmp") ? Integer.valueOf(-1) : port;
    }

    /**
     * Whether rules of the protocol have ports, or an ICMP type and code in their place. AWS keeps none for all
     * traffic and for any other protocol, which a rule names by its number.
     */
    public static boolean hasPorts(String protocol) {
        return protocol != null && switch (normalizeProtocol(protocol)) {
            case "tcp", "udp", "icmp", "icmpv6" -> true;
            default -> false;
        };
    }

    static String normalizeProtocol(String protocol) {
        if (protocol == null) {
            return null;
        }
        return switch (protocol.toLowerCase(Locale.ROOT)) {
            case "6" -> "tcp";
            case "17" -> "udp";
            case "1" -> "icmp";
            case "58" -> "icmpv6";
            case "all" -> "-1";
            default -> protocol.toLowerCase(Locale.ROOT);
        };
    }

    static boolean matchesPeer(SecurityGroup group, IpPermission permission, Peer peer,
                               Map<String, List<String>> prefixLists) {
        if (matchesPeerAddress(permission, peer, prefixLists)) {
            return true;
        }
        if (permission.getUserIdGroupPairs() != null && peer.groupIds() != null
                && group.usableIn(peer.vpcId())) {
            return permission.getUserIdGroupPairs().stream().anyMatch(reference ->
                    peer.groupIds().contains(reference.getGroupId())
                            && Objects.equals(reference.getUserId() == null
                                    ? group.getOwnerId() : reference.getUserId(), peer.accountId()));
        }
        return false;
    }

    /** Whether an address rule of {@code permission} (CIDR or prefix list) covers the peer's logical address. */
    static boolean matchesPeerAddress(IpPermission permission, Peer peer, Map<String, List<String>> prefixLists) {
        if (permission.getIpRanges() != null && permission.getIpRanges().stream()
                .anyMatch(range -> inCidr(peer.logicalAddress(), range.getCidrIp()))) {
            return true;
        }
        if (permission.getIpv6Ranges() != null && permission.getIpv6Ranges().stream()
                .anyMatch(range -> inCidr(peer.logicalAddress(), range.getCidrIpv6()))) {
            return true;
        }
        if (permission.getPrefixListIds() != null && prefixLists != null) {
            for (PrefixListId reference : permission.getPrefixListIds()) {
                if (prefixLists.getOrDefault(reference.getPrefixListId(), List.of()).stream()
                        .anyMatch(cidr -> inCidr(peer.logicalAddress(), cidr))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean inCidr(String address, String cidr) {
        if (address == null || cidr == null) {
            return false;
        }
        int slash = cidr.indexOf('/');
        long own = ipv4(address, address.length());
        long range = own < 0 ? -1 : ipv4(cidr, slash);
        if (range >= 0) {
            try {
                int bits = Integer.parseInt(cidr, slash + 1, cidr.length(), 10);
                return bits >= 0 && bits <= 32 && (own ^ range) >>> (32 - bits) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (address.contains("%") || cidr.contains("%")) {
            return false;
        }
        String[] parts = cidr.split("/", -1);
        if (parts.length != 2 || !literalAddress(address) || !literalAddress(parts[0])) {
            return false;
        }
        try {
            byte[] value = InetAddress.getByName(address).getAddress();
            byte[] network = InetAddress.getByName(parts[0]).getAddress();
            int bits = Integer.parseInt(parts[1]);
            if (value.length != network.length || bits < 0 || bits > value.length * 8) {
                return false;
            }
            int whole = bits / 8;
            for (int i = 0; i < whole; i++) {
                if (value[i] != network[i]) {
                    return false;
                }
            }
            int remainder = bits % 8;
            int mask = (0xff << (8 - remainder)) & 0xff;
            return remainder == 0 || ((value[whole] & mask) == (network[whole] & mask));
        } catch (UnknownHostException | NumberFormatException e) {
            return false;
        }
    }

    public static boolean validCidr(String cidr) {
        if (cidr == null) {
            return false;
        }
        int slash = cidr.indexOf('/');
        return slash > 0 && inCidr(cidr.substring(0, slash), cidr);
    }

    /**
     * The value of the dotted IPv4 address that ends before {@code end}, or -1 for any other text, one with a leading
     * zero included. A policy pass asks for every peer's address, for every rule of every protected interface, so this
     * neither matches a pattern nor makes an {@link InetAddress}.
     */
    static long ipv4(String text, int end) {
        long value = 0;
        int octets = 0;
        int octet = -1;
        for (int i = 0; i <= end; i++) {
            char c = i < end ? text.charAt(i) : '.';
            if (c >= '0' && c <= '9' && octet != 0) {
                octet = Math.max(octet, 0) * 10 + c - '0';
                if (octet > 255) {
                    return -1;
                }
            } else if (c == '.' && octet >= 0 && octets < 4) {
                value = value << 8 | octet;
                octets++;
                octet = -1;
            } else {
                return -1;
            }
        }
        return octets == 4 ? value : -1;
    }

    /** Whether {@code address} has the form of an IP address, so parsing it never looks a name up. */
    static boolean literalAddress(String address) {
        return (address.indexOf(':') >= 0 ? IPV6_FORM : IPV4_FORM).matcher(address).matches();
    }
}
