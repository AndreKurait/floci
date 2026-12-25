package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.fieldOfEach;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.isSet;

/**
 * What a launch gives the primary interface it creates besides its primary private address: secondary private
 * addresses, IPv6 addresses, and prefixes of both families, each named or a number of any.
 */
public record LaunchAddresses(List<String> ipv4, Integer ipv4Count, PrefixRequest ipv4Prefixes,
                              List<String> ipv6, Integer ipv6Count, PrefixRequest ipv6Prefixes) {

    /** The specification of the interface a launch makes its instances' primary one. */
    private static final String INTERFACE = "NetworkInterface.1";

    public static final LaunchAddresses NONE = new LaunchAddresses(List.of(), null, PrefixRequest.NONE, List.of(),
            null, PrefixRequest.NONE);

    public LaunchAddresses {
        ipv4 = ipv4 == null ? List.of() : List.copyOf(ipv4);
        ipv6 = ipv6 == null ? List.of() : List.copyOf(ipv6);
    }

    /**
     * What a RunInstances request gives its primary interface: in its interface specification where it has one, else in
     * the request's own IPv6 members.
     */
    public static LaunchAddresses of(MultivaluedMap<String, String> request) {
        if (!Ec2LaunchTemplateInputs.suppliesInterfaces(request)) {
            return new LaunchAddresses(List.of(), null, PrefixRequest.NONE,
                    fieldOfEach(request, "Ipv6Address", "Ipv6Address"), intParam(request, "Ipv6AddressCount"),
                    PrefixRequest.NONE);
        }
        if (!Ec2LaunchTemplateInputs.primary(request.getFirst(INTERFACE + ".DeviceIndex"))) {
            return NONE;
        }
        return new LaunchAddresses(listed(request, false).toList(),
                intParam(request, INTERFACE + ".SecondaryPrivateIpAddressCount"),
                new PrefixRequest(fieldOfEach(request, INTERFACE + ".Ipv4Prefix", "Ipv4Prefix"),
                        intParam(request, INTERFACE + ".Ipv4PrefixCount")),
                fieldOfEach(request, INTERFACE + ".Ipv6Addresses", "Ipv6Address"),
                intParam(request, INTERFACE + ".Ipv6AddressCount"),
                new PrefixRequest(fieldOfEach(request, INTERFACE + ".Ipv6Prefix", "Ipv6Prefix"),
                        intParam(request, INTERFACE + ".Ipv6PrefixCount")));
    }

    /** The primary private address the interface specification gives, by itself or in its list, or null. */
    public static String primary(MultivaluedMap<String, String> request) {
        String address = request.getFirst(INTERFACE + ".PrivateIpAddress");
        return isSet(address) ? address : listed(request, true).findFirst().orElse(null);
    }

    private static Stream<String> listed(MultivaluedMap<String, String> request, boolean primary) {
        return AwsQueryLists.members(request, INTERFACE + ".PrivateIpAddresses", null).stream()
                .filter(entry -> primary == Boolean.parseBoolean(request.getFirst(entry.prefix() + ".Primary")))
                .map(entry -> request.getFirst(entry.prefix() + ".PrivateIpAddress"))
                .filter(Ec2QueryProtocol::isSet);
    }

    /** What {@code template} gives the primary interface of an instance launched from it. */
    public static LaunchAddresses of(LaunchTemplateData template) {
        LaunchTemplateData.NetworkInterface primary = template.primaryNetworkInterface();
        return primary == null ? NONE : of(primary);
    }

    /** What a launch template's primary interface gives. */
    public static LaunchAddresses of(LaunchTemplateData.NetworkInterface template) {
        return new LaunchAddresses(listed(template, false).toList(), template.getSecondaryPrivateIpAddressCount(),
                new PrefixRequest(set(template.getIpv4Prefixes().stream()
                        .map(LaunchTemplateData.Ipv4Prefix::ipv4Prefix)), template.getIpv4PrefixCount()),
                set(template.getIpv6Addresses().stream().map(LaunchTemplateData.Ipv6Address::ipv6Address)),
                template.getIpv6AddressCount(),
                new PrefixRequest(set(template.getIpv6Prefixes().stream()
                        .map(LaunchTemplateData.Ipv6Prefix::ipv6Prefix)), template.getIpv6PrefixCount()));
    }

    /** The primary private address a launch template's interface gives, by itself or in its list, or null. */
    public static String primary(LaunchTemplateData.NetworkInterface template) {
        return isSet(template.getPrivateIpAddress()) ? template.getPrivateIpAddress()
                : listed(template, true).findFirst().orElse(null);
    }

    private static Stream<String> listed(LaunchTemplateData.NetworkInterface template, boolean primary) {
        return template.getPrivateIpAddresses().stream()
                .filter(entry -> primary == Boolean.TRUE.equals(entry.primary()))
                .map(LaunchTemplateData.PrivateIpAddress::privateIpAddress).filter(Ec2QueryProtocol::isSet);
    }

    private static List<String> set(Stream<String> values) {
        return values.filter(Ec2QueryProtocol::isSet).toList();
    }

    boolean isEmpty() {
        return equals(NONE);
    }

    /** Whether the launch says which IPv6 addresses the interface gets, rather than the subnet. */
    boolean choosesIpv6() {
        return !ipv6.isEmpty() || ipv6Count != null;
    }

    /**
     * Refuses combinations AWS refuses: names next to a number, addresses next to prefixes of their family, and names
     * for more than one instance, which would share them.
     */
    void requireValid(boolean existingInterface, int maxCount) {
        if (isEmpty()) {
            return;
        }
        if (existingInterface) {
            throw new AwsException("InvalidParameterCombination",
                    "Addresses may not be specified with an existing network interface.", 400);
        }
        Ec2Service.requireSecondarySource(!ipv4.isEmpty(), ipv4Count);
        Ec2Service.requireIpv6Source(ipv6.isEmpty() ? null : "Ipv6Addresses", ipv6Count);
        Ec2Service.requirePrefixesAlone(!ipv4.isEmpty() || ipv4Count != null, ipv4Prefixes, choosesIpv6(),
                ipv6Prefixes);
        boolean named = !ipv4.isEmpty() || !ipv6.isEmpty() || !ipv4Prefixes.named().isEmpty()
                || !ipv6Prefixes.named().isEmpty();
        if (named && maxCount > 1) {
            throw new AwsException("InvalidParameterCombination",
                    "Addresses and prefixes may only be named for a single instance.", 400);
        }
    }
}
