package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAssociation;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VolumeAttachment;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The values a DescribeInstances filter reads from an instance, by filter name.
 *
 * <p>Each name maps to a getter that returns every value the instance has under it: an instance has one image id
 * but many security groups, block devices and interfaces, and the instance is kept when any of its values matches.
 * A filter value matches with the {@code *} and {@code ?} wildcards. The getters read what the response reports,
 * so a script that filters and then acts on what it found acts on the instances it listed.
 *
 * <p>A name in the API reference that Floci does not report has no getter and matches nothing, and
 * {@link #NAMES_WITHOUT_VALUES} lists them, so a filter can narrow the result and never widens it. The tag
 * filters ({@code tag:<key>}, {@code tag-key}, {@code tag-value}) are answered by the shared tag matcher and are
 * in neither.
 */
final class Ec2InstanceFilters {

    /** What a getter reads besides the instance record, resolved by the service for one request. */
    interface Lookups {
        /** The account the response names as the owner of every reservation. */
        String accountId();

        /** {@code Windows} or {@code Linux/UNIX}, as the response reports. */
        String platformDetails(Instance instance);

        /** The capacity reservation the instance holds a slot in, or null. */
        String capacityReservationId(Instance instance);

        /** The EBS volumes attached to the instance, as its block device mappings report them. */
        List<VolumeAttachment> volumeAttachments(Instance instance);

        /** The public address shown on the interface, or null for an interface that has none. */
        NetworkInterfaceAssociation association(Instance instance, InstanceNetworkInterface eni);

        /** The standalone record of an attached interface, or null for one that has none. */
        NetworkInterface interfaceRecord(Instance instance, InstanceNetworkInterface eni);

        /** The spot request that launched the instance, or null for an instance no spot request launched. */
        String spotInstanceRequestId(Instance instance);

        /** {@code attaching} or {@code attached}. */
        String attachmentStatus(InstanceNetworkInterface eni);
    }

    /**
     * The names DescribeInstances accepts that the instance response reports no value for, so no instance has one
     * and a filter on them matches nothing. Floci stores nothing under them.
     */
    static final Set<String> NAMES_WITHOUT_VALUES = Set.of(
            "boot-mode",
            "current-instance-boot-mode",
            "group-id",
            "metadata-options.http-protocol-ipv4",
            "network-interface.addresses.association.carrier-ip",
            "network-interface.addresses.association.customer-owned-ip",
            "network-interface.association.carrier-ip",
            "network-interface.association.customer-owned-ip",
            "network-interface.attachment.network-card-index",
            "network-interface.operator.principal",
            "network-interface.outpost-arn",
            "network-performance-options.bandwidth-weighting",
            "outpost-arn",
            "product-code",
            "product-code.type",
            "requester-id",
            "tpm-support",
            "usage-operation",
            "usage-operation-update-time");

    private static final Map<String, Function<Subject, Stream<String>>> VALUES = values();

    private Ec2InstanceFilters() {
    }

    /** The filter names that have a getter. */
    static Set<String> namesWithValues() {
        return VALUES.keySet();
    }

    /** Whether the instance has a value under the filter name that one of the patterns matches. */
    static boolean matches(Instance instance, Lookups lookups, String name, List<String> patterns) {
        Function<Subject, Stream<String>> getter = VALUES.get(name);
        if (getter == null || patterns == null) {
            return false;
        }
        return getter.apply(new Subject(instance, lookups))
                .filter(Objects::nonNull)
                .anyMatch(value -> patterns.stream().anyMatch(pattern -> Ec2Service.wildcardMatches(pattern, value)));
    }

    /** Lookups served by the service, each read from its store once and only if a filter asks. */
    static Lookups lookups(Ec2Service service, String region, Collection<Instance> candidates, String accountId) {
        Supplier<Map<String, String>> capacity = once(() -> service.capacityReservationAssociations(region));
        Supplier<Map<String, List<VolumeAttachment>>> volumes = once(() ->
                service.instanceVolumeAttachments(candidates));
        Supplier<Ec2Service.ElasticAddresses> elastic = once(() -> service.elasticAddresses(region));
        Supplier<Map<String, String>> spotRequests = once(() -> service.spotInstanceRequestIds(region));
        return new Lookups() {
            @Override
            public String accountId() {
                return accountId;
            }

            @Override
            public String platformDetails(Instance instance) {
                return service.platformDetailsForInstance(instance);
            }

            @Override
            public String capacityReservationId(Instance instance) {
                return capacity.get().get(instance.getInstanceId());
            }

            @Override
            public List<VolumeAttachment> volumeAttachments(Instance instance) {
                return volumes.get().getOrDefault(instance.getInstanceId(), List.of());
            }

            @Override
            public NetworkInterfaceAssociation association(Instance instance, InstanceNetworkInterface eni) {
                return service.instanceInterfaceAssociation(instance, eni, elastic.get());
            }

            @Override
            public NetworkInterface interfaceRecord(Instance instance, InstanceNetworkInterface eni) {
                return service.getNetworkInterface(instance.getRegion(), eni.getNetworkInterfaceId());
            }

            @Override
            public String spotInstanceRequestId(Instance instance) {
                return spotRequests.get().get(instance.getInstanceId());
            }

            @Override
            public String attachmentStatus(InstanceNetworkInterface eni) {
                return service.attachmentStatus(eni.getAttachmentId());
            }
        };
    }

    /** One instance as a getter sees it, with the stream helpers the getters share. */
    private record Subject(Instance instance, Lookups lookups) {

        static Stream<String> one(String value) {
            return Stream.ofNullable(value);
        }

        static Stream<String> flag(boolean value) {
            return Stream.of(String.valueOf(value));
        }

        static Stream<String> time(Instant value) {
            return value == null ? Stream.empty() : Stream.of(Ec2Service.ISO_FMT.format(value));
        }

        Stream<String> placement(Function<Placement, String> getter) {
            return instance.getPlacement() == null ? Stream.empty() : one(getter.apply(instance.getPlacement()));
        }

        Stream<String> groups(Function<GroupIdentifier, String> getter) {
            return instance.getSecurityGroups().stream().map(getter);
        }

        Stream<String> metadata(Function<LaunchTemplateData.MetadataOptions, ?> getter) {
            return Stream.ofNullable(getter.apply(instance.effectiveMetadataOptions())).map(String::valueOf);
        }

        Stream<String> blockDevices(Function<VolumeAttachment, String> getter) {
            return lookups.volumeAttachments(instance).stream().map(getter);
        }

        Stream<InstanceNetworkInterface> interfaces() {
            return Ec2Service.listedInterfaces(instance).stream();
        }

        Stream<String> eni(Function<InstanceNetworkInterface, String> getter) {
            return interfaces().map(getter);
        }

        Stream<String> eniList(Function<InstanceNetworkInterface, List<String>> getter) {
            return interfaces().flatMap(eni -> getter.apply(eni).stream());
        }

        Stream<String> eniGroups(Function<GroupIdentifier, String> getter) {
            return interfaces().flatMap(eni -> eni.getGroups().stream()).map(getter);
        }

        Stream<String> associations(Function<NetworkInterfaceAssociation, String> getter) {
            return interfaces().map(eni -> lookups.association(instance, eni)).filter(a -> a != null).map(getter);
        }

        Stream<String> publicDnsNames() {
            return interfaces().flatMap(eni -> Stream.ofNullable(lookups.association(instance, eni))
                    .map(association -> Ec2Service.publicDnsName(instance, eni, association)));
        }

        Stream<String> standaloneRecords(Function<NetworkInterface, String> getter) {
            return interfaces().map(eni -> lookups.interfaceRecord(instance, eni)).filter(r -> r != null).map(getter);
        }

        /** The attachment's flag: the standalone record is the one ModifyNetworkInterfaceAttribute changes. */
        Stream<String> deleteOnTermination() {
            return interfaces().map(eni -> {
                NetworkInterface standalone = lookups.interfaceRecord(instance, eni);
                boolean onTermination = standalone != null && standalone.getAttachment() != null
                        ? standalone.getAttachment().isDeleteOnTermination() : eni.isDeleteOnTermination();
                return String.valueOf(onTermination);
            });
        }

        /** The interface zone: its standalone record's, otherwise the instance's, which it must share. */
        Stream<String> interfaceZones() {
            return interfaces().map(eni -> {
                NetworkInterface standalone = lookups.interfaceRecord(instance, eni);
                if (standalone != null && standalone.getAvailabilityZone() != null) {
                    return standalone.getAvailabilityZone();
                }
                return instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone();
            }).filter(zone -> zone != null);
        }

        Stream<String> interfaceTags(Function<Tag, String> getter) {
            return interfaces().map(eni -> lookups.interfaceRecord(instance, eni))
                    .filter(r -> r != null && r.getTagSet() != null)
                    .flatMap(r -> r.getTagSet().stream()).map(getter);
        }

        /** The first IPv6 address of the primary interface, the one the response reports as the instance's. */
        Stream<String> ipv6Address() {
            return interfaces().filter(eni -> eni.getDeviceIndex() == 0 && !eni.getIpv6Addresses().isEmpty())
                    .limit(1).map(eni -> eni.getIpv6Addresses().get(0));
        }

        Stream<String> capacityReservationPreference() {
            boolean targeted = instance.getCapacityReservationTarget() != null
                    || instance.getCapacityReservationGroupArn() != null;
            return targeted ? Stream.empty() : one(instance.getCapacityReservationPreference());
        }

        /** Windows when the image is, nothing for the rest: the platform filter has one documented value. */
        Stream<String> platform() {
            return "Windows".equals(lookups.platformDetails(instance)) ? Stream.of("windows") : Stream.empty();
        }

        Stream<String> reservationId() {
            return one(Ec2Service.reservationIdOf(instance));
        }

        /** Spot for an instance launched as one or by a spot request, nothing for the rest. */
        Stream<String> lifecycle() {
            boolean spot = instance.isSpot() || lookups.spotInstanceRequestId(instance) != null;
            return spot ? Stream.of("spot") : Stream.empty();
        }
    }

    private static Map<String, Function<Subject, Stream<String>>> values() {
        Map<String, Function<Subject, Stream<String>>> v = new HashMap<>();

        // The instance
        v.put("architecture", s -> Subject.one(s.instance().getArchitecture()));
        v.put("client-token", s -> Subject.one(s.instance().getClientToken()));
        v.put("dns-name", s -> Subject.one(s.instance().getPublicDnsName()));
        v.put("ebs-optimized", s -> Subject.flag(s.instance().isEbsOptimized()));
        v.put("ena-support", s -> Subject.flag(s.instance().isEnaSupport()));
        v.put("hypervisor", s -> Subject.one(s.instance().getHypervisor()));
        v.put("image-id", s -> Subject.one(s.instance().getImageId()));
        v.put("instance-id", s -> Subject.one(s.instance().getInstanceId()));
        v.put("instance-lifecycle", Subject::lifecycle);
        v.put("instance-state-code", s -> s.instance().getState() == null
                ? Stream.empty() : Stream.of(String.valueOf(s.instance().getState().getCode())));
        v.put("instance-state-name", s -> s.instance().getState() == null
                ? Stream.empty() : Subject.one(s.instance().getState().getName()));
        v.put("instance-type", s -> Subject.one(s.instance().getInstanceType()));
        v.put("ip-address", s -> Subject.one(s.instance().getPublicIpAddress()));
        v.put("ipv6-address", Subject::ipv6Address);
        v.put("key-name", s -> Subject.one(s.instance().getKeyName()));
        v.put("launch-index", s -> Stream.of(String.valueOf(s.instance().getAmiLaunchIndex())));
        v.put("launch-time", s -> Subject.time(s.instance().getLaunchTime()));
        v.put("monitoring-state", s -> Subject.one(s.instance().getMonitoring()));
        v.put("owner-id", s -> Subject.one(s.lookups().accountId()));
        v.put("platform", Subject::platform);
        v.put("platform-details", s -> Subject.one(s.lookups().platformDetails(s.instance())));
        v.put("private-dns-name", s -> Subject.one(s.instance().getPrivateDnsName()));
        v.put("private-ip-address", s -> Subject.one(s.instance().getPrivateIpAddress()));
        v.put("reason", s -> Subject.one(s.instance().getStateTransitionReason()));
        v.put("reservation-id", Subject::reservationId);
        v.put("kernel-id", s -> Subject.one(s.instance().getKernelId()));
        v.put("ramdisk-id", s -> Subject.one(s.instance().getRamdiskId()));
        v.put("root-device-name", s -> Subject.one(s.instance().getRootDeviceName()));
        v.put("root-device-type", s -> Subject.one(s.instance().getRootDeviceType()));
        v.put("source-dest-check", s -> Subject.flag(s.instance().isSourceDestCheck()));
        v.put("spot-instance-request-id", s -> Subject.one(s.lookups().spotInstanceRequestId(s.instance())));
        v.put("state-reason-code", s -> Subject.one(s.instance().getStateReasonCode()));
        v.put("state-reason-message", s -> Subject.one(s.instance().getStateReasonMessage()));
        v.put("subnet-id", s -> Subject.one(s.instance().getSubnetId()));
        v.put("virtualization-type", s -> Subject.one(s.instance().getVirtualizationType()));
        v.put("vpc-id", s -> Subject.one(s.instance().getVpcId()));
        v.put("instance.group-id", s -> s.groups(GroupIdentifier::getGroupId));
        v.put("instance.group-name", s -> s.groups(GroupIdentifier::getGroupName));
        v.put("iam-instance-profile.arn", s -> Subject.one(s.instance().getIamInstanceProfileArn()));
        v.put("iam-instance-profile.id", s -> Subject.one(s.instance().getIamInstanceProfileId()));
        v.put("operator.managed", s -> Stream.of(String.valueOf(
                s.instance().getOperator() != null && s.instance().getOperator().isManaged())));
        v.put("operator.principal", s -> s.instance().getOperator() == null
                ? Stream.empty() : Subject.one(s.instance().getOperator().getPrincipal()));

        // Placement
        v.put("availability-zone", s -> s.placement(Placement::getAvailabilityZone));
        v.put("availability-zone-id", s -> s.placement(Placement::getAvailabilityZoneId));
        v.put("host-id", s -> s.placement(Placement::getHostId));
        v.put("affinity", s -> s.placement(Placement::getAffinity));
        v.put("placement-group-name", s -> s.placement(Placement::getGroupName));
        v.put("placement-partition-number", s -> s.placement(placement -> placement.getPartitionNumber() == null
                ? null : String.valueOf(placement.getPartitionNumber())));
        v.put("tenancy", s -> s.placement(Placement::getTenancy));

        // Enclave and hibernation settings, as the launch recorded them.
        v.put("enclave-options.enabled", s -> Subject.flag(s.instance().isEnclaveEnabled()));
        v.put("hibernation-options.configured", s -> Stream.of(String.valueOf(
                s.instance().getHibernationOptions() != null
                        && Boolean.TRUE.equals(s.instance().getHibernationOptions().getConfigured()))));

        v.put("maintenance-options.auto-recovery", s -> Stream.of(s.instance().autoRecovery()));
        v.put("private-dns-name-options.hostname-type",
                s -> Subject.one(Ec2HostNames.of(s.instance()).getHostnameType()));
        v.put("private-dns-name-options.enable-resource-name-dns-a-record",
                s -> Subject.flag(Ec2HostNames.of(s.instance()).getEnableResourceNameDnsARecord()));
        v.put("private-dns-name-options.enable-resource-name-dns-aaaa-record",
                s -> Subject.flag(Ec2HostNames.of(s.instance()).getEnableResourceNameDnsAAAARecord()));

        // Capacity reservation
        v.put("capacity-reservation-id", s -> Subject.one(s.lookups().capacityReservationId(s.instance())));
        v.put("capacity-reservation-specification.capacity-reservation-preference",
                Subject::capacityReservationPreference);
        v.put("capacity-reservation-specification.capacity-reservation-target.capacity-reservation-id",
                s -> Subject.one(s.instance().getCapacityReservationTarget()));
        v.put("capacity-reservation-specification.capacity-reservation-target.capacity-reservation-resource-group-arn",
                s -> Subject.one(s.instance().getCapacityReservationGroupArn()));

        // Instance metadata options
        v.put("metadata-options.http-endpoint", s -> s.metadata(LaunchTemplateData.MetadataOptions::getHttpEndpoint));
        v.put("metadata-options.http-protocol-ipv6",
                s -> s.metadata(LaunchTemplateData.MetadataOptions::getHttpProtocolIpv6));
        v.put("metadata-options.http-put-response-hop-limit",
                s -> s.metadata(LaunchTemplateData.MetadataOptions::getHttpPutResponseHopLimit));
        v.put("metadata-options.http-tokens", s -> s.metadata(LaunchTemplateData.MetadataOptions::getHttpTokens));
        v.put("metadata-options.instance-metadata-tags",
                s -> s.metadata(LaunchTemplateData.MetadataOptions::getInstanceMetadataTags));
        v.put("metadata-options.state",
                s -> s.metadata(options -> options.getState() != null ? options.getState() : "applied"));

        // Block devices
        v.put("block-device-mapping.attach-time", s -> s.blockDevices(a -> a.getAttachTime() == null
                ? null : Ec2Service.ISO_FMT.format(a.getAttachTime())));
        v.put("block-device-mapping.delete-on-termination",
                s -> s.blockDevices(a -> String.valueOf(a.isDeleteOnTermination())));
        v.put("block-device-mapping.device-name", s -> s.blockDevices(VolumeAttachment::getDevice));
        v.put("block-device-mapping.status", s -> s.blockDevices(VolumeAttachment::getState));
        v.put("block-device-mapping.volume-id", s -> s.blockDevices(VolumeAttachment::getVolumeId));

        // Network interfaces
        v.put("network-interface.addresses.primary", s -> s.eni(eni -> "true"));
        v.put("network-interface.addresses.private-dns-name", s -> s.eni(InstanceNetworkInterface::getPrivateDnsName));
        v.put("network-interface.addresses.private-ip-address",
                s -> s.eni(InstanceNetworkInterface::getPrivateIpAddress));
        v.put("network-interface.attachment.attach-time", s -> s.eni(InstanceNetworkInterface::getAttachTime));
        v.put("network-interface.attachment.attachment-id", s -> s.eni(InstanceNetworkInterface::getAttachmentId));
        v.put("network-interface.attachment.delete-on-termination", Subject::deleteOnTermination);
        v.put("network-interface.attachment.device-index", s -> s.eni(eni -> String.valueOf(eni.getDeviceIndex())));
        v.put("network-interface.attachment.instance-id", s -> s.interfaces().map(eni -> s.instance().getInstanceId()));
        v.put("network-interface.attachment.instance-owner-id",
                s -> s.interfaces().map(eni -> s.instance().getOwnerId()));
        v.put("network-interface.attachment.status", s -> s.eni(s.lookups()::attachmentStatus));
        v.put("network-interface.availability-zone", Subject::interfaceZones);
        v.put("network-interface.deny-all-igw-traffic", s -> s.eni(eni -> "false"));
        v.put("network-interface.description", s -> s.eni(InstanceNetworkInterface::getDescription));
        v.put("network-interface.group-id", s -> s.eniGroups(GroupIdentifier::getGroupId));
        v.put("network-interface.group-name", s -> s.eniGroups(GroupIdentifier::getGroupName));
        v.put("network-interface.ipv4-prefixes.ipv4-prefix", s -> s.eniList(InstanceNetworkInterface::getIpv4Prefixes));
        v.put("network-interface.ipv6-address", s -> s.eniList(InstanceNetworkInterface::getIpv6Addresses));
        v.put("network-interface.ipv6-addresses.ipv6-address",
                s -> s.eniList(InstanceNetworkInterface::getIpv6Addresses));
        v.put("network-interface.ipv6-addresses.is-primary-ipv6",
                s -> s.eniList(eni -> eni.getIpv6Addresses().stream().map(address -> String.valueOf(
                        eni.isPrimaryIpv6() && address.equals(eni.getIpv6Addresses().getFirst()))).toList()));
        v.put("network-interface.ipv6-native", s -> s.eni(eni -> "false"));
        v.put("network-interface.ipv6-prefixes.ipv6-prefix", s -> s.eniList(InstanceNetworkInterface::getIpv6Prefixes));
        v.put("network-interface.mac-address", s -> s.eni(InstanceNetworkInterface::getMacAddress));
        v.put("network-interface.network-interface-id", s -> s.eni(InstanceNetworkInterface::getNetworkInterfaceId));
        v.put("network-interface.operator.managed", s -> s.eni(eni -> "false"));
        v.put("network-interface.owner-id", s -> s.eni(InstanceNetworkInterface::getOwnerId));
        v.put("network-interface.private-dns-name", s -> s.eni(InstanceNetworkInterface::getPrivateDnsName));
        v.put("network-interface.private-ip-address", s -> s.eni(InstanceNetworkInterface::getPrivateIpAddress));
        v.put("network-interface.public-dns-name", Subject::publicDnsNames);
        v.put("network-interface.requester-id", s -> s.standaloneRecords(NetworkInterface::getRequesterId));
        v.put("network-interface.requester-managed", s -> s.interfaces().map(eni -> {
            NetworkInterface standalone = s.lookups().interfaceRecord(s.instance(), eni);
            return String.valueOf(standalone != null && standalone.isRequesterManaged());
        }));
        v.put("network-interface.source-dest-check", s -> s.eni(eni -> String.valueOf(eni.isSourceDestCheck())));
        v.put("network-interface.status", s -> s.eni(InstanceNetworkInterface::getStatus));
        v.put("network-interface.subnet-id", s -> s.eni(InstanceNetworkInterface::getSubnetId));
        v.put("network-interface.tag-key", s -> s.interfaceTags(Tag::getKey));
        v.put("network-interface.tag-value", s -> s.interfaceTags(Tag::getValue));
        v.put("network-interface.vpc-id", s -> s.eni(InstanceNetworkInterface::getVpcId));

        // The public address of an interface, shown on the interface and again on its primary private address
        for (String prefix : List.of("network-interface.association.", "network-interface.addresses.association.")) {
            v.put(prefix + "allocation-id", s -> s.associations(NetworkInterfaceAssociation::getAllocationId));
            v.put(prefix + "association-id", s -> s.associations(NetworkInterfaceAssociation::getAssociationId));
            v.put(prefix + "ip-owner-id", s -> s.associations(NetworkInterfaceAssociation::getIpOwnerId));
            v.put(prefix + "public-dns-name", Subject::publicDnsNames);
            v.put(prefix + "public-ip", s -> s.associations(NetworkInterfaceAssociation::getPublicIp));
        }
        return Map.copyOf(v);
    }

    private static <T> Supplier<T> once(Supplier<T> source) {
        return new Supplier<T>() {
            private T value;
            private boolean read;

            @Override
            public T get() {
                if (!read) {
                    value = source.get();
                    read = true;
                }
                return value;
            }
        };
    }
}
