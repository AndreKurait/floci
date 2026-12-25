package io.floci.aws.services.elbv2.model;

import io.floci.aws.core.common.CidrCanonicalizer;

/** The addresses a {@code SubnetMappings} entry gives a Network Load Balancer in its subnet, null for each it omits. */
public record SubnetAddresses(String allocationId, String privateIpv4Address, String ipv6Address) {

    public static final SubnetAddresses NONE = new SubnetAddresses(null, null, null);

    /** Reads an empty value as one that was not given, and an IPv6 address in the form EC2 writes it. */
    public SubnetAddresses {
        allocationId = given(allocationId);
        privateIpv4Address = given(privateIpv4Address);
        ipv6Address = CidrCanonicalizer.canonicalIpv6Address(ipv6Address).orElse(given(ipv6Address));
    }

    private static String given(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public boolean isEmpty() {
        return equals(NONE);
    }
}
