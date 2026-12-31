package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The IPv6 blocks of the VPCs of every account and Region, in canonical text: {@code all}, those that overlap another
 * VPC's ({@code shared}), of which one router can serve only one, and those that an internet gateway carries to and
 * from other VPCs ({@code crossing}), which are public and one VPC's alone.
 */
public record VpcIpv6Blocks(Set<String> all, Set<String> shared, Set<String> crossing) {
    /** Global unicast, the only IPv6 that a gateway carries. A unique local address (fc00::/7) stays in its VPC. */
    static final String GLOBAL_UNICAST = "2000::/3";

    public VpcIpv6Blocks {
        all = Set.copyOf(all);
        shared = Set.copyOf(shared);
        crossing = Set.copyOf(crossing);
    }

    /** {@code associations} has a block once for each VPC that holds it. */
    public static VpcIpv6Blocks of(Collection<VpcIpv6CidrBlockAssociation> associations) {
        List<String> all = associations.stream().map(VpcIpv6Blocks::block).toList();
        Set<String> shared = shared(all);
        return new VpcIpv6Blocks(new TreeSet<>(all), shared, associations.stream().filter(VpcIpv6Blocks::onTheInternet)
                .map(VpcIpv6Blocks::block).filter(block -> !shared.contains(block)).collect(Collectors.toSet()));
    }

    static String block(VpcIpv6CidrBlockAssociation association) {
        return CidrCanonicalizer.canonicalize(association.getIpv6CidrBlock()).orElseThrow();
    }

    /** A private block, unique local or out of an IPAM pool in the private scope, has no way to the internet. */
    static boolean onTheInternet(VpcIpv6CidrBlockAssociation association) {
        return "associated".equals(association.getIpv6CidrBlockState())
                && !"private".equals(association.getIpv6AddressAttribute())
                && globalUnicast(association.getIpv6CidrBlock().replaceFirst("/.*", ""));
    }

    static boolean globalUnicast(String address) {
        return SecurityGroupPolicy.inCidr(address, GLOBAL_UNICAST);
    }

    /** Those of {@code blocks}, one entry for each VPC that has it, that overlap another VPC's. */
    static Set<String> shared(List<String> blocks) {
        record Block(String cidr, byte[] address, int prefix) {
            boolean holds(Block other) {
                int whole = prefix / 8;
                int mask = 0xff00 >>> (prefix % 8) & 0xff;
                return Arrays.equals(address, 0, whole, other.address, 0, whole)
                        && (mask == 0 || ((address[whole] ^ other.address[whole]) & mask) == 0);
            }
        }
        Set<String> shared = new TreeSet<>();
        Block widest = null;
        // Two blocks overlap only if one holds the other, and the wider one comes first in this order.
        for (Block block : blocks.stream()
                .map(cidr -> new Block(cidr, InetAddress.ofLiteral(cidr.substring(0, cidr.indexOf('/'))).getAddress(),
                        VpcFrontendIngress.prefixLength(cidr)))
                .sorted(Comparator.comparing(Block::address, Arrays::compareUnsigned).thenComparingInt(Block::prefix)).toList()) {
            if (widest != null && widest.holds(block)) {
                shared.add(widest.cidr());
                shared.add(block.cidr());
            } else {
                widest = block;
            }
        }
        return shared;
    }
}
