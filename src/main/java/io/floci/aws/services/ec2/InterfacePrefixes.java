package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.ec2.model.Subnet;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The prefixes that interfaces hold, each a whole block of a subnet's addresses: "The IPv4 prefix that you can specify
 * is /28. The IPv6 prefix that you can specify is /80. The prefix is in the subnet CIDR of the network interface, and
 * does not overlap with other prefixes or IP addresses assigned to existing resources in the subnet"
 * (https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-prefix-eni.html).
 */
enum InterfacePrefixes {
    IPV4("IPv4", "Ipv4Prefix", 28),
    IPV6("IPv6", "Ipv6Prefix", 80);

    private final String family;
    private final String member;
    private final int length;

    InterfacePrefixes(String family, String member, int length) {
        this.family = family;
        this.member = member;
        this.length = length;
    }

    /** Refuses a negative number of prefixes, and a number next to named ones. */
    void requireSource(PrefixRequest request) {
        if (request.count() != null && request.count() < 0) {
            throw new AwsException("InvalidParameterValue", member + "Count must not be negative", 400);
        }
        if (request.count() != null && !request.named().isEmpty()) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify either " + member + " or " + member + "Count, not both", 400);
        }
    }

    /** The named prefixes in canonical form, each once. */
    List<String> canonical(List<String> named) {
        return named.stream().map(prefix -> Optional.of(prefix.trim()).filter(text -> text.endsWith("/" + length))
                .flatMap(CidrCanonicalizer::canonicalize).filter(cidr -> cidr.contains(":") == (this == IPV6))
                .orElseThrow(() -> new AwsException("InvalidParameterValue",
                        "Invalid " + family + " prefix: " + prefix + ". It must be a /" + length + " block.", 400)))
                .distinct().toList();
    }

    /** How many prefixes the request adds to those the interface has. */
    int added(PrefixRequest request, Collection<String> own) {
        return request.count() != null ? request.count()
                : (int) canonical(request.named()).stream().filter(prefix -> !own.contains(prefix)).count();
    }

    /**
     * The blocks of a prefix's size that something in the subnet has an address of: {@code addresses}, and the first
     * four and the last of each of the subnet's {@code blocks}, which AWS reserves.
     */
    Set<String> occupied(List<String> blocks, Collection<String> addresses) {
        Set<String> occupied = new HashSet<>();
        addresses.forEach(address -> CidrCanonicalizer.canonicalize(address + "/" + length).ifPresent(occupied::add));
        for (String block : blocks) {
            occupied.add(IpamCidrs.firstBlock(block, length));
            occupied.add(IpamCidrs.lastBlock(block, length));
        }
        return occupied;
    }

    /**
     * The prefixes the request gives an interface that has {@code own}, all or none. AWS selects them "from the subnet
     * CIDR reservation" of type prefix where the subnet has one, "otherwise ... from the subnet CIDR range".
     */
    List<String> claim(Subnet subnet, List<String> blocks, Set<String> occupied, PrefixRequest request,
                       Collection<String> own) {
        if (!request.named().isEmpty()) {
            List<String> wanted = canonical(request.named()).stream().filter(prefix -> !own.contains(prefix)).toList();
            for (String prefix : wanted) {
                if (blocks.stream().noneMatch(block -> CidrCanonicalizer.containsBlock(block, prefix))) {
                    throw new AwsException("InvalidParameterValue", "Prefix " + prefix
                            + " does not fall within the subnet's address range", 400);
                }
                if (occupied.contains(prefix)) {
                    throw new AwsException("InvalidIPAddress.InUse", "Prefix " + prefix + " is in use.", 400);
                }
            }
            return wanted;
        }
        List<String> reserved = reserved(subnet, ReservedSubnetAddresses.PREFIX);
        List<String> closed = new ArrayList<>(occupied);
        closed.addAll(reserved(subnet, ReservedSubnetAddresses.EXPLICIT));
        List<String> claimed = new ArrayList<>();
        for (int i = 0; i < (request.count() == null ? 0 : request.count()); i++) {
            String free = IpamCidrs.firstFreeBlock(reserved.isEmpty() ? blocks : reserved, closed, length);
            if (free == null) {
                throw new AwsException("InsufficientCidrBlocks", "There are not enough free cidr blocks in the"
                        + " specified subnet to satisfy the request.", 400);
            }
            claimed.add(free);
            closed.add(free);
        }
        return claimed;
    }

    private List<String> reserved(Subnet subnet, String type) {
        return subnet.getCidrReservations().stream()
                .filter(reservation -> type.equals(reservation.reservationType()))
                .map(reservation -> reservation.cidr()).filter(cidr -> cidr.contains(":") == (this == IPV6)).toList();
    }
}
