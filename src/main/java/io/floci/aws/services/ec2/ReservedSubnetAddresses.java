package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.SubnetCidrReservation;
import io.floci.aws.services.ec2.net.Cidr4;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * What a subnet's CIDR reservations keep from being assigned automatically: "a range of IPv4 or IPv6 addresses that
 * you set aside so that AWS won't assign them to your network interfaces"
 * (https://docs.aws.amazon.com/vpc/latest/userguide/subnet-cidr-reservation.html).
 */
final class ReservedSubnetAddresses {

    /** Reserved for prefixes that are assigned to interfaces. */
    static final String PREFIX = "prefix";
    /** Reserved for addresses that a request names. */
    static final String EXPLICIT = "explicit";

    private ReservedSubnetAddresses() {
    }

    /**
     * Whether an IPv4 address is a reserved one. {@code range} is where the subnet's addresses come from: the VPC's
     * Docker network has another one than the subnet's where it can't have that, and the reserved ranges move along.
     */
    static Predicate<String> reservedIpv4(Subnet subnet, Optional<String> range) {
        List<Cidr4> reserved = ipv4Ranges(subnet, null);
        if (reserved.isEmpty()) {
            return address -> false;
        }
        long moved = moved(subnet, range);
        return address -> {
            long declared = Ipv4Cidrs.addressValue(address) - moved;
            return reserved.stream().anyMatch(cidr -> cidr.containsAddress(declared));
        };
    }

    /** The addresses of {@code range} that no prefix may have, as they are kept for requests that name them. */
    static List<String> explicitIpv4(Subnet subnet, Optional<String> range) {
        long moved = moved(subnet, range);
        return addresses(ipv4Ranges(subnet, EXPLICIT)).mapToObj(address -> Cidr4.format(address + moved)).toList();
    }

    /** Every reserved IPv4 address, as its value. */
    static Set<Long> reservedIpv4(Subnet subnet) {
        return addresses(ipv4Ranges(subnet, null)).boxed().collect(Collectors.toSet());
    }

    private static LongStream addresses(List<Cidr4> ranges) {
        return ranges.stream().flatMapToLong(cidr -> LongStream.rangeClosed(cidr.network(), cidr.broadcast()));
    }

    /**
     * How many of the addresses {@code first} to {@code last} are in use or reserved for prefixes: "If you create a
     * prefix reservation, the count decreases immediately. If you create an explicit prefix reservation, the count
     * decreases when the IP addresses are assigned" (same page).
     */
    static long unavailableIpv4(Subnet subnet, long first, long last, Set<Long> inUse) {
        List<Cidr4> prefixes = ipv4Ranges(subnet, PREFIX);
        long reserved = prefixes.stream()
                .mapToLong(cidr -> Math.max(0, Math.min(last, cidr.broadcast()) - Math.max(first, cidr.network()) + 1))
                .sum();
        return reserved + inUse.stream().filter(address -> address >= first && address <= last
                && prefixes.stream().noneMatch(cidr -> cidr.containsAddress(address))).count();
    }

    private static List<Cidr4> ipv4Ranges(Subnet subnet, String type) {
        return subnet.getCidrReservations().stream()
                .filter(reservation -> type == null || type.equals(reservation.reservationType()))
                .map(SubnetCidrReservation::cidr).map(Cidr4::parse).flatMap(Optional::stream).toList();
    }

    private static long moved(Subnet subnet, Optional<String> range) {
        Optional<Cidr4> declared = Cidr4.parse(subnet.getCidrBlock());
        Optional<Cidr4> used = range.flatMap(Cidr4::parse);
        return declared.isEmpty() || used.isEmpty() ? 0 : used.get().network() - declared.get().network();
    }

    /** Hosts of an IPv6 block, {@code first} and {@code last} included. */
    record Hosts(BigInteger first, BigInteger last) {

        BigInteger count() {
            return last.subtract(first).add(BigInteger.ONE);
        }

        boolean contains(BigInteger host) {
            return first.compareTo(host) <= 0 && host.compareTo(last) <= 0;
        }
    }

    /**
     * What is left of {@code assignable} in the block at {@code network} without the reserved ranges and those of
     * {@code prefixes}, which interfaces hold, in order.
     */
    static List<Hosts> openIpv6(Subnet subnet, BigInteger network, Hosts assignable, Collection<String> prefixes) {
        List<Hosts> reserved = Stream.concat(
                        subnet.getCidrReservations().stream().map(SubnetCidrReservation::cidr), prefixes.stream())
                .filter(cidr -> cidr.contains(":")).map(cidr -> hosts(network, cidr))
                .sorted(Comparator.comparing(Hosts::first)).toList();
        List<Hosts> open = new ArrayList<>();
        BigInteger next = assignable.first();
        for (Hosts range : reserved) {
            BigInteger end = range.first().subtract(BigInteger.ONE).min(assignable.last());
            if (next.compareTo(end) <= 0) {
                open.add(new Hosts(next, end));
            }
            next = next.max(range.last().add(BigInteger.ONE));
        }
        if (next.compareTo(assignable.last()) <= 0) {
            open.add(new Hosts(next, assignable.last()));
        }
        return open;
    }

    private static Hosts hosts(BigInteger network, String cidr) {
        String[] parts = cidr.split("/", 2);
        BigInteger first = new BigInteger(1, Ec2Service.ipv6Bytes(parts[0])).subtract(network);
        return new Hosts(first, first.add(BigInteger.ONE.shiftLeft(128 - Integer.parseInt(parts[1])))
                .subtract(BigInteger.ONE));
    }

    /** The {@code index}th host of {@code open}, counted from zero. */
    static BigInteger hostAt(List<Hosts> open, BigInteger index) {
        BigInteger left = index;
        for (Hosts range : open) {
            if (left.compareTo(range.count()) < 0) {
                return range.first().add(left);
            }
            left = left.subtract(range.count());
        }
        throw new IllegalArgumentException("No host " + index);
    }
}
