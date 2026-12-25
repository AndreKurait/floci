package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;

import java.math.BigInteger;
import java.net.InetAddress;
import java.util.List;

/** The CIDR arithmetic of IPAM pools, for both address families; blocks of different families have nothing in common. */
final class IpamCidrs {

    static final String IPV4 = "ipv4";
    static final String IPV6 = "ipv6";

    private IpamCidrs() {}

    /** Refuses what isn't a CIDR block of {@code addressFamily}. */
    static void require(String cidr, String addressFamily) {
        if (cidr == null || !familyOf(cidr).equals(addressFamily)) {
            throw invalid(cidr, addressFamily);
        }
        parse(cidr);
    }

    static void requireNetmaskLength(int netmaskLength, String addressFamily) {
        if (netmaskLength < 0 || netmaskLength > bits(addressFamily)) {
            throw invalid("/" + netmaskLength, addressFamily);
        }
    }

    static int netmaskLength(String cidr) {
        return parse(cidr).netmaskLength();
    }

    /** True when {@code inner} lies entirely within {@code outer}. */
    static boolean contains(String outer, String inner) {
        Block o = parse(outer);
        Block i = parse(inner);
        return o.bits() == i.bits() && o.first().compareTo(i.first()) <= 0 && i.last().compareTo(o.last()) <= 0;
    }

    /** True when the two blocks share any address. */
    static boolean overlaps(String a, String b) {
        return parse(a).overlaps(parse(b));
    }

    /** The block of {@code netmaskLength} that the first address of {@code cidr} is in. */
    static String firstBlock(String cidr, int netmaskLength) {
        Block block = parse(cidr);
        return Block.at(block.first(), netmaskLength, block.bits()).toString();
    }

    /** The block of {@code netmaskLength} that the last address of {@code cidr} is in. */
    static String lastBlock(String cidr, int netmaskLength) {
        Block block = parse(cidr);
        return Block.at(block.last(), netmaskLength, block.bits()).toString();
    }

    /**
     * The first block of {@code netmaskLength} inside any of the {@code provisioned} CIDRs, in order, that overlaps none
     * of the {@code occupied} ones; null when there is none.
     */
    static String firstFreeBlock(List<String> provisioned, List<String> occupied, int netmaskLength) {
        List<Block> taken = occupied.stream().map(IpamCidrs::parse).toList();
        for (String cidr : provisioned) {
            Block space = parse(cidr);
            Block candidate = Block.at(space.first(), netmaskLength, space.bits());
            while (candidate.first().compareTo(space.first()) >= 0 && candidate.last().compareTo(space.last()) <= 0) {
                Block tried = candidate;
                BigInteger blockedUntil = taken.stream().filter(tried::overlaps).map(Block::last)
                        .max(BigInteger::compareTo).orElse(null);
                if (blockedUntil == null) {
                    return candidate.toString();
                }
                // Where the taken block ends inside a candidate, the next one starts after that candidate.
                candidate = Block.at(blockedUntil.max(candidate.last()).add(BigInteger.ONE), netmaskLength, space.bits());
            }
        }
        return null;
    }

    private static String familyOf(String cidr) {
        return cidr.contains(":") ? IPV6 : IPV4;
    }

    private static int bits(String addressFamily) {
        return IPV6.equals(addressFamily) ? 128 : 32;
    }

    private static Block parse(String cidr) {
        String family = cidr == null ? IPV4 : familyOf(cidr);
        int bits = bits(family);
        if (bits == 32) {
            Ipv4Cidrs.contains(cidr, cidr); // refuses the short forms of an address, such as 10.1/16
        }
        String canonical = CidrCanonicalizer.canonicalize(cidr).orElseThrow(() -> invalid(cidr, family));
        int slash = canonical.indexOf('/');
        byte[] address = InetAddress.ofLiteral(canonical.substring(0, slash)).getAddress();
        if (address.length * 8 != bits) {
            throw invalid(cidr, family);
        }
        return Block.at(new BigInteger(1, address), Integer.parseInt(canonical.substring(slash + 1)), bits);
    }

    private static AwsException invalid(String cidr, String addressFamily) {
        return new AwsException("InvalidParameterValue",
                "Invalid " + (IPV6.equals(addressFamily) ? "IPv6" : "IPv4") + " CIDR: " + cidr, 400);
    }

    private record Block(BigInteger first, BigInteger last, int netmaskLength, int bits) {

        /** The block of {@code netmaskLength} that {@code address} is in. */
        static Block at(BigInteger address, int netmaskLength, int bits) {
            int hostBits = bits - netmaskLength;
            BigInteger first = address.shiftRight(hostBits).shiftLeft(hostBits);
            return new Block(first, first.add(BigInteger.ONE.shiftLeft(hostBits)).subtract(BigInteger.ONE),
                    netmaskLength, bits);
        }

        boolean overlaps(Block other) {
            return bits == other.bits && first.compareTo(other.last) <= 0 && other.first.compareTo(last) <= 0;
        }

        @Override
        public String toString() {
            if (bits == 32) {
                return Ipv4Cidrs.toIp(first.longValueExact()) + "/" + netmaskLength;
            }
            String digits = "%032x".formatted(first);
            StringBuilder address = new StringBuilder(digits);
            for (int i = 28; i > 0; i -= 4) {
                address.insert(i, ':');
            }
            return CidrCanonicalizer.canonicalize(address + "/" + netmaskLength).orElseThrow();
        }
    }
}
