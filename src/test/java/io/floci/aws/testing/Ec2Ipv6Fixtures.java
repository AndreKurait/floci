package io.floci.aws.testing;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;

/** IPv6 CIDR arithmetic for EC2 tests that need a subnet range inside a VPC's allocated block. */
public final class Ec2Ipv6Fixtures {

    private Ec2Ipv6Fixtures() {
    }

    /**
     * The first four groups of subnet 1 within the VPC's allocated /56 ({@code vpcCidr} is the
     * {@code ipv6CidrBlock} CreateVpc returned), with a nonzero fourth group. Append {@code ::/64}
     * for the canonical subnet CIDR.
     */
    public static String subnetPrefix(String vpcCidr) throws UnknownHostException {
        byte[] address = InetAddress.ofLiteral(vpcCidr.split("/")[0]).getAddress();
        address[7] = 1;
        return String.join(":", Arrays.copyOf(InetAddress.getByAddress(address).getHostAddress().split(":"), 4));
    }

    /**
     * The /64 with this {@code number}, 1 to 255, within the VPC's allocated /56 {@code vpcCidr}. One VPC in 256 has a
     * block whose fourth group is zero and missing in its text, so the text can't be cut or replaced.
     */
    public static String subnetBlock(String vpcCidr, int number) {
        ShortBuffer groups = ByteBuffer.wrap(InetAddress.ofLiteral(vpcCidr.split("/")[0]).getAddress())
                .asShortBuffer();
        return "%x:%x:%x:%x::/64".formatted(groups.get(0), groups.get(1), groups.get(2),
                (short) (groups.get(3) + number));
    }
}
