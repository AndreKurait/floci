package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.DomainNames;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The reverse lookups a VPC's resolver answers itself. Route 53 Resolver has an autodefined rule for each private
 * range and for the loopback and metadata addresses, as "DNS best practices recommend that queries are answered
 * locally instead of being forwarded to public name servers" there, and gives every such address its private DNS name,
 * whether or not a network interface holds it. The other ranges that are nobody's (RFC 6303 and RFC 7793, and
 * 198.18.0.0/15, which Floci's own transport network uses) have no names.
 *
 * <p>Passed on, each of these lookups would also reach the resolver of the Docker daemon where Floci runs in a
 * container, and up to Docker 27 a reverse lookup there can stop the whole daemon while a container leaves the network.
 */
final class ReverseLookups {

    private static final int PTR = 12;
    /** How long a VPC's resolver lets the name of a private address be kept. */
    private static final int TTL_SECONDS = 300;
    private static final String IPV6_LOOPBACK = "1." + "0.".repeat(31) + "ip6.arpa";
    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern ADDRESS = Pattern.compile(
            OCTET + "\\." + OCTET + "\\." + OCTET + "\\." + OCTET + "\\.in-addr\\.arpa");
    private static final Pattern PART_OF_AN_ADDRESS = Pattern.compile("(?:" + OCTET + "\\.){1,3}in-addr\\.arpa");

    /** The zones of the resolver's autodefined rules, in which every address has a name. */
    private static final Set<String> NAMED = Stream.concat(Stream.of(IPV6_LOOPBACK), inAddr(Stream.concat(
            Stream.of("10", "168.192", "127", "254.169.254.169"), below(16, 31, "172"))))
            .collect(Collectors.toUnmodifiableSet());

    private static final Set<String> NAMELESS = Stream.concat(inAddr(Stream.concat(
            Stream.of("0", "254.169", "2.0.192", "100.51.198", "113.0.203", "255.255.255.255", "18.198", "19.198"),
            below(64, 127, "100"))),
            Stream.of("0.".repeat(32), "d.f.", "8.e.f.", "9.e.f.", "a.e.f.", "b.e.f.", "8.b.d.0.1.0.0.2.")
                    .map(nibbles -> nibbles + "ip6.arpa"))
            .collect(Collectors.toUnmodifiableSet());

    private ReverseLookups() {
    }

    private static Stream<String> below(int first, int last, String octet) {
        return IntStream.rangeClosed(first, last).mapToObj(number -> number + "." + octet);
    }

    private static Stream<String> inAddr(Stream<String> octets) {
        return octets.map(reversed -> reversed + ".in-addr.arpa");
    }

    /**
     * What the resolver of a VPC in {@code region} says for {@code queryName}, or empty where it passes the query on:
     * any other name, and the reverse lookup of a public address.
     */
    static Optional<DnsAnswer> answer(String queryName, int type, String region) {
        String name = normalized(queryName);
        String named = zoneOf(name, NAMED);
        if (named == null) {
            String zone = zoneOf(name, NAMELESS);
            return zone == null ? Optional.empty()
                    : Optional.of(name.equals(zone) ? DnsAnswer.noData() : DnsAnswer.nxDomain());
        }
        String host = hostName(name, region);
        if (host == null) {
            // The names of addresses lie beneath a part of one, so it exists; nothing else does.
            return Optional.of(PART_OF_AN_ADDRESS.matcher(name).matches() ? DnsAnswer.noData() : DnsAnswer.nxDomain());
        }
        return Optional.of(type == PTR
                ? DnsAnswer.typedRecords(List.of(new DnsRecord.Ptr(host)), TTL_SECONDS) : DnsAnswer.noData());
    }

    /**
     * Whether the resolver's autodefined rule for {@code queryName} goes before {@code rule}. As among all rules the
     * more specific one applies, and a rule for the same domain name overrides the autodefined one.
     */
    static boolean precede(DnsForwardingRule rule, String queryName) {
        String zone = zoneOf(normalized(queryName), NAMED);
        return zone != null && rule.specificity() < DnsForwardingRule.system(zone).specificity();
    }

    private static String hostName(String name, String region) {
        if (name.equals(IPV6_LOOPBACK)) {
            return "localhost";
        }
        Matcher octets = ADDRESS.matcher(name);
        if (!octets.matches()) {
            return null;
        }
        String address = octets.group(4) + "." + octets.group(3) + "." + octets.group(2) + "." + octets.group(1);
        return switch (address) {
            case EmbeddedDnsServer.LOOPBACK -> "localhost";
            case EmbeddedDnsServer.INSTANCE_METADATA_ADDRESS ->
                    EmbeddedDnsServer.INSTANCE_METADATA_NAME + "." + AwsRegions.ec2PrivateDnsDomain(region);
            default -> AwsRegions.ec2PrivateIpDnsName(address, region);
        };
    }

    /** The one of {@code zones} that {@code name} is or lies in, or null. */
    private static String zoneOf(String name, Set<String> zones) {
        if (!name.endsWith(".arpa")) {
            return null;
        }
        for (String zone = name; !zone.equals("arpa"); zone = zone.substring(zone.indexOf('.') + 1)) {
            if (zones.contains(zone)) {
                return zone;
            }
        }
        return null;
    }

    private static String normalized(String queryName) {
        String name = queryName == null ? "" : DomainNames.asciiLowerCase(queryName);
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }
}
