package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Subnet;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * An interface each instance of a launch gets beside its primary one: made in {@code subnet} with {@code addresses}, or
 * the existing one {@code asked} names, whose subnet is null.
 */
record FurtherInterface(LaunchTemplateData.NetworkInterface asked, LaunchAddresses addresses, Subnet subnet) {

    int networkCardIndex() {
        return card(asked);
    }

    /** An interface goes with the instance it was made for, and stays where it was there before. */
    boolean deleteOnTermination() {
        return asked.getDeleteOnTermination() == null ? !asked.existing() : asked.getDeleteOnTermination();
    }

    /**
     * Refuses interfaces the {@code type}, empty where the catalog has none of that name, cannot have together with a
     * primary one at {@code primaryIndex}: "If you specify a network interface when launching an instance, you must
     * specify the device index", and the "instance type determines how many network interfaces you can attach".
     */
    static void requireDevices(List<LaunchTemplateData.NetworkInterface> further, int primaryIndex,
                               Optional<CatalogInstanceType> type) {
        Set<List<Integer>> devices = new HashSet<>(Set.of(List.of(0, primaryIndex)));
        for (LaunchTemplateData.NetworkInterface each : further) {
            if (each.getDeviceIndex() == null) {
                throw new AwsException("MissingParameter", "Each network interface requires a device index.", 400);
            }
            if (each.getDeviceIndex() < 0 || !devices.add(List.of(card(each), each.getDeviceIndex()))) {
                throw new AwsException("InvalidParameterValue", "Invalid value '" + each.getDeviceIndex()
                        + "' for device index. Each network interface needs a device index of its own.", 400);
            }
        }
        type.ifPresent(held -> {
            further.forEach(each -> requireCard(held, card(each)));
            requireNumber(held, further.size() + 1);
        });
    }

    static void requireCard(CatalogInstanceType type, int networkCardIndex) {
        if (networkCardIndex < 0 || networkCardIndex >= type.maximumNetworkCards()) {
            throw new AwsException("InvalidParameterValue", "Instance type " + type.instanceType + " has "
                    + type.maximumNetworkCards() + " network card(s), numbered from 0.", 400);
        }
    }

    static void requireNumber(CatalogInstanceType type, int interfaces) {
        if (interfaces > type.maximumNetworkInterfaces()) {
            throw new AwsException("AttachmentLimitExceeded", "Interface count " + interfaces
                    + " exceeds the limit for " + type.instanceType, 400);
        }
    }

    /**
     * "You can't auto-assign a public IP address if you specify more than one network interface." Saying that none
     * should be assigned is no such request.
     */
    static void requireNoPublicAddress(List<LaunchTemplateData.NetworkInterface> further, Boolean ofPrimary) {
        if (!further.isEmpty() && (Boolean.TRUE.equals(ofPrimary) || further.stream()
                .anyMatch(each -> Boolean.TRUE.equals(each.getAssociatePublicIpAddress())))) {
            throw new AwsException("InvalidParameterCombination", "The associatePublicIPAddress parameter cannot be"
                    + " specified when launching with multiple network interfaces.", 400);
        }
    }

    /** "You can attach a network interface only to an instance in the same Availability Zone as the network interface." */
    static void requireZone(String interfaceZone, String instanceZone) {
        if (interfaceZone != null && instanceZone != null && !interfaceZone.equals(instanceZone)) {
            throw new AwsException("InvalidParameterCombination", "You may not attach a network interface to an"
                    + " instance if they are not in the same availability zone", 400);
        }
    }

    private static int card(LaunchTemplateData.NetworkInterface each) {
        return each.getNetworkCardIndex() == null ? 0 : each.getNetworkCardIndex();
    }
}
