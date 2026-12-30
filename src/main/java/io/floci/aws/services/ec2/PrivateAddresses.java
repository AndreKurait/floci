package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;

import java.util.ArrayList;
import java.util.List;

/** The private IPv4 addresses a new network interface is asked for: its primary one, null for any, and the others. */
public record PrivateAddresses(String primary, List<String> secondaries) {

    /**
     * {@code PrivateIpAddress} and {@code PrivateIpAddresses} of a request. "If you specify an IP address, you cannot
     * indicate any IP addresses specified in privateIpAddresses as primary (only one IP address can be designated as
     * primary)."
     */
    public static PrivateAddresses of(String privateIpAddress, List<NetworkInterfacePrivateIpAddress> listed) {
        String primary = null;
        List<String> secondaries = new ArrayList<>();
        for (NetworkInterfacePrivateIpAddress address : listed) {
            if (!address.isPrimary()) {
                secondaries.add(address.getPrivateIpAddress());
            } else if (primary == null) {
                primary = address.getPrivateIpAddress();
            } else {
                throw new AwsException("InvalidParameterValue",
                        "Only one private IP address can be designated as primary", 400);
            }
        }
        boolean named = privateIpAddress != null && !privateIpAddress.isBlank();
        if (primary != null && named) {
            throw new AwsException("InvalidParameterCombination",
                    "PrivateIpAddress cannot be combined with a PrivateIpAddresses entry marked Primary", 400);
        }
        return new PrivateAddresses(primary != null ? primary : privateIpAddress, secondaries);
    }
}
