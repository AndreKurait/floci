package io.floci.aws.services.ec2;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.fieldOfEach;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;

/**
 * What RunInstances takes from its launch template beside the request's own parameters, read by the launch and by its
 * authorization alike, so that IAM checks the resources the launch applies: the template's image, key pair, security
 * groups, network interfaces and capacity reservation, the snapshots its block device mappings make volumes
 * from, and the instance type and EBS optimization of the instances it makes, each where the request gives none of
 * its own, its placement group where the request names none, and the tags it gives what the launch makes. A
 * template's other resources (its license configurations) and the rest of its placement (its tenancy, host and
 * affinity) are not applied by the launch, and are not taken, nor are its security groups or subnet where the launch
 * uses an existing interface, which brings its own ({@code Ec2Service.runInstances}). And what each launch of a fleet
 * takes from its config's launch template beside the config's override, read by the fleet and by its authorization
 * alike ({@link #fleetConfigs}, {@link #fleetTaken}).
 */
public final class Ec2LaunchTemplateInputs {

    /** EC2's refusal of security groups by name beside a subnet, word for word. */
    public static final String GROUP_NAMES_AND_SUBNET =
            "The parameter groupName cannot be used with the parameter subnet";

    private Ec2LaunchTemplateInputs() {
    }

    /**
     * The parts of {@code template} a launch whose own parameters are {@code request} takes: the image and key pair
     * where the request gives none that is not blank; the template's security groups (its own, else its primary
     * interface's) where the request gives none ({@link #givesSecurityGroups}) and the launch uses no existing
     * interface; its interfaces where the request sends none, the primary one first, without its groups, which travel
     * as the launch's, and without its subnet where it names an existing interface; its capacity reservation where the
     * request sends none; its block device mappings, as the launch applies them, for each device the request gives no
     * snapshot of its own ({@link #takenMappings}); its placement group, with the partition of it, where the request
     * names no group; its instance type and EBS optimization where the request gives
     * none that is not blank; its license configurations where the request gives none; and its tags, which the launch gives each resource of their type it makes, the request's
     * own of that type over them: those of a network interface where the launch makes one.
     */
    public static LaunchTemplateData taken(LaunchTemplateData template, MultivaluedMap<String, String> request) {
        LaunchTemplateData taken = new LaunchTemplateData();
        if (!isSet(request.getFirst("ImageId"))) {
            taken.setImageId(template.getImageId());
        }
        if (!isSet(request.getFirst("KeyName"))) {
            taken.setKeyName(template.getKeyName());
        }
        LaunchTemplateData.NetworkInterface primary = template.primaryNetworkInterface();
        boolean templateInterface = primary != null && !suppliesInterfaces(request);
        boolean existingInterface = isSet(request.getFirst("NetworkInterface.1.NetworkInterfaceId"))
                || templateInterface && isSet(primary.getNetworkInterfaceId());
        if (!givesSecurityGroups(request) && !existingInterface) {
            taken.setSecurityGroupIds(new ArrayList<>(template.effectiveSecurityGroupIds()));
            taken.setSecurityGroups(template.getSecurityGroups());
        }
        if (templateInterface) {
            LaunchTemplateData.NetworkInterface placed = new LaunchTemplateData.NetworkInterface();
            placed.setDeviceIndex(0);
            placed.setDescription(primary.getDescription());
            placed.setDeleteOnTermination(primary.getDeleteOnTermination());
            placed.setSubnetId(existingInterface ? null : primary.getSubnetId());
            placed.setPrivateIpAddress(primary.getPrivateIpAddress());
            placed.setSecondaryPrivateIpAddressCount(primary.getSecondaryPrivateIpAddressCount());
            placed.setIpv6AddressCount(primary.getIpv6AddressCount());
            placed.setPrivateIpAddresses(primary.getPrivateIpAddresses());
            placed.setIpv6Addresses(primary.getIpv6Addresses());
            placed.setIpv4Prefixes(primary.getIpv4Prefixes());
            placed.setIpv4PrefixCount(primary.getIpv4PrefixCount());
            placed.setIpv6Prefixes(primary.getIpv6Prefixes());
            placed.setIpv6PrefixCount(primary.getIpv6PrefixCount());
            placed.setPrimaryIpv6(primary.getPrimaryIpv6());
            placed.setAssociatePublicIpAddress(primary.getAssociatePublicIpAddress());
            placed.setNetworkInterfaceId(primary.getNetworkInterfaceId());
            List<LaunchTemplateData.NetworkInterface> interfaces = new ArrayList<>(List.of(placed));
            interfaces.addAll(template.furtherNetworkInterfaces());
            taken.setNetworkInterfaces(interfaces);
        }
        if (request.keySet().stream().noneMatch(name -> name.startsWith("CapacityReservationSpecification."))) {
            taken.setCapacityReservationSpecification(template.getCapacityReservationSpecification());
        }
        LaunchTemplateData.Placement group = template.getPlacement();
        if (group != null && (isSet(group.getGroupName()) || isSet(group.getGroupId()))
                && !isSet(request.getFirst("Placement.GroupName")) && !isSet(request.getFirst("Placement.GroupId"))) {
            LaunchTemplateData.Placement placement = new LaunchTemplateData.Placement();
            placement.setGroupName(group.getGroupName());
            placement.setGroupId(group.getGroupId());
            placement.setPartitionNumber(group.getPartitionNumber());
            taken.setPlacement(placement);
        }
        if (!isSet(request.getFirst("InstanceType"))) {
            taken.setInstanceType(template.getInstanceType());
        }
        if (licenseSpecifications(request, "").isEmpty()) {
            taken.setLicenseSpecifications(template.getLicenseSpecifications());
        }
        if (boolParam(request, "EbsOptimized") == null) {
            taken.setEbsOptimized(template.getEbsOptimized());
        }
        taken.setBlockDeviceMappings(takenMappings(template, blockDeviceMappings(request, "")));
        boolean makesInterface = !existingInterface || (templateInterface ? template.furtherNetworkInterfaces().stream()
                : furtherInterfaces(request).stream()).anyMatch(further -> !further.existing());
        taken.setTagSpecifications(template.getTagSpecifications().stream().filter(tags -> makesInterface
                || !Ec2ResourceType.NETWORK_INTERFACE.typeName().equals(tags.getResourceType())).toList());
        return taken;
    }

    /**
     * The block device mappings a launch whose own are {@code own} (a request's, a fleet override's) applies from
     * {@code template}, each as the launch merges it ({@link #launchMappings}): those of each device its own map with
     * no snapshot of their own, so the snapshot each gives is the template's. None where the launch refuses its
     * mappings, making no volume.
     */
    private static List<LaunchTemplateData.BlockDeviceMapping> takenMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        Optional<List<LaunchTemplateData.BlockDeviceMapping>> applied = appliedMappings(template, own);
        if (applied.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> snapshotted = Ec2Service.spelledAs(template.getBlockDeviceMappings(), own).stream()
                .filter(mapping -> mapping.getEbs() != null && mapping.getEbs().getSnapshotId() != null)
                .map(LaunchTemplateData.BlockDeviceMapping::getDeviceName).collect(Collectors.toSet());
        return applied.get().stream().filter(mapping -> !snapshotted.contains(mapping.getDeviceName()))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * The security groups a launch request gives: its {@code SecurityGroupId.N}, numbered from 1 to the first missing
     * number, else those of its first interface where that one is the primary (device index 0, or none given), the
     * shape Terraform's {@code aws_instance} sends.
     */
    static List<String> requestSecurityGroupIds(MultivaluedMap<String, String> request) {
        List<String> own = getList(request, "SecurityGroupId");
        if (!own.isEmpty()) {
            return own;
        }
        return primary(request.getFirst("NetworkInterface.1.DeviceIndex"))
                ? getList(request, "NetworkInterface.1.SecurityGroupId") : List.of();
    }

    /**
     * The security groups a launch request gives by name, its {@code SecurityGroup.N}, which EC2 takes for a launch in
     * the default VPC alone and beside neither a network interface nor a subnet.
     */
    static List<String> requestSecurityGroupNames(MultivaluedMap<String, String> request) {
        return getList(request, "SecurityGroup");
    }

    /** Whether a launch request gives security groups of its own, by ID or by name, in place of its template's. */
    static boolean givesSecurityGroups(MultivaluedMap<String, String> request) {
        return !requestSecurityGroupIds(request).isEmpty() || !requestSecurityGroupNames(request).isEmpty();
    }

    /**
     * Whether an interface of the device index is the primary, as the handler reads the number: none, or 0. A value
     * that is no integer, which the handler refuses, is none here.
     */
    static boolean primary(String deviceIndex) {
        if (deviceIndex == null || deviceIndex.isEmpty()) {
            return true;
        }
        try {
            return Integer.parseInt(deviceIndex) == 0;
        } catch (NumberFormatException refused) {
            return true;
        }
    }

    /** The subnet a launch request names: its {@code SubnetId}, else its first interface's, as the handler reads it. */
    static String requestSubnetId(MultivaluedMap<String, String> request) {
        String subnetId = request.getFirst("SubnetId");
        return subnetId != null ? subnetId : request.getFirst("NetworkInterface.1.SubnetId");
    }

    /**
     * Whether a launch request asks for a public address: on its primary interface, as Terraform's
     * {@code associate_public_ip_address} does, else in the parameter of its own. AWS refuses both at once, so the
     * interface's wins. Null where it says nothing, which leaves it to its launch template and then to its subnet's
     * {@code MapPublicIpOnLaunch}.
     */
    static Boolean requestPublicAddress(MultivaluedMap<String, String> request) {
        String asked = request.getFirst("NetworkInterface.1.AssociatePublicIpAddress");
        if (asked == null) {
            asked = request.getFirst("AssociatePublicIpAddress");
        }
        return asked == null ? null : Boolean.valueOf(Boolean.parseBoolean(asked));
    }

    private static final String INTERFACES = "NetworkInterface";

    /**
     * A launch request with its primary interface as {@code NetworkInterface.1}, where a launch and its authorization
     * read it: the one of device index 0 changes places with the first one where that has another index.
     */
    static MultivaluedMap<String, String> primaryFirst(MultivaluedMap<String, String> request) {
        String first = INTERFACES + ".1";
        if (primary(request.getFirst(first + ".DeviceIndex"))) {
            return request;
        }
        String primary = sentInterfaces(request)
                .filter(prefix -> "0".equals(request.getFirst(prefix + ".DeviceIndex"))).findFirst().orElse(first);
        MultivaluedMap<String, String> ordered = new MultivaluedHashMap<>();
        request.forEach((name, values) -> ordered.put(name.startsWith(primary + ".")
                ? first + name.substring(primary.length()) : name.startsWith(first + ".")
                ? primary + name.substring(first.length()) : name, values));
        return ordered;
    }

    /**
     * The interfaces a launch request, its primary one first ({@link #primaryFirst}), sends beside that, as far as they
     * place one: its subnet, its security groups, whether it takes a public address and the interface it names.
     */
    static List<LaunchTemplateData.NetworkInterface> furtherInterfaces(MultivaluedMap<String, String> request) {
        return furtherPrefixes(request).map(prefix -> placement(request, prefix, "SecurityGroupId"))
                .filter(networkInterface -> !networkInterface.efaOnly()).toList();
    }

    /** As {@link #furtherInterfaces}, with all that the request says about them. */
    static List<LaunchTemplateData.NetworkInterface> furtherNetworkInterfaces(MultivaluedMap<String, String> request) {
        return furtherPrefixes(request).map(prefix -> networkInterface(request, prefix, "SecurityGroupId"))
                .filter(networkInterface -> !networkInterface.efaOnly()).toList();
    }

    private static Stream<String> furtherPrefixes(MultivaluedMap<String, String> request) {
        return sentInterfaces(request).skip(1);
    }

    /**
     * The interfaces a launch request sends, {@code NetworkInterface.N} from 1 to the first missing number, as its
     * authorization reads them: one it doesn't ask for must not be launched.
     */
    private static Stream<String> sentInterfaces(MultivaluedMap<String, String> request) {
        return IntStream.iterate(1, number -> number + 1).mapToObj(number -> INTERFACES + "." + number)
                .takeWhile(prefix -> anyParamStartsWith(request, prefix + "."));
    }

    /** The network interfaces launch template data gives under {@code prefix}. */
    static List<LaunchTemplateData.NetworkInterface> networkInterfaces(MultivaluedMap<String, String> p,
                                                                       String prefix) {
        return AwsQueryLists.members(p, prefix + INTERFACES, null).stream()
                .map(entry -> networkInterface(p, entry.prefix(), "SecurityGroupId", "Groups", "GroupId")).toList();
    }

    private static LaunchTemplateData.NetworkInterface placement(MultivaluedMap<String, String> p, String base,
                                                                 String... groups) {
        LaunchTemplateData.NetworkInterface networkInterface = new LaunchTemplateData.NetworkInterface();
        networkInterface.setNetworkInterfaceId(p.getFirst(base + ".NetworkInterfaceId"));
        networkInterface.setSubnetId(p.getFirst(base + ".SubnetId"));
        networkInterface.setInterfaceType(p.getFirst(base + ".InterfaceType"));
        networkInterface.setAssociatePublicIpAddress(boolParam(p, base + ".AssociatePublicIpAddress"));
        networkInterface.setGroups(getList(p, Arrays.stream(groups).map(list -> base + "." + list)
                .toArray(String[]::new)));
        return networkInterface;
    }

    private static LaunchTemplateData.NetworkInterface networkInterface(MultivaluedMap<String, String> p, String base,
                                                                        String... groups) {
        LaunchTemplateData.NetworkInterface networkInterface = placement(p, base, groups);
        networkInterface.setAssociateCarrierIpAddress(boolParam(p, base + ".AssociateCarrierIpAddress"));
        networkInterface.setDeleteOnTermination(boolParam(p, base + ".DeleteOnTermination"));
        networkInterface.setDescription(p.getFirst(base + ".Description"));
        networkInterface.setDeviceIndex(intParam(p, base + ".DeviceIndex"));
        networkInterface.setIpv6AddressCount(intParam(p, base + ".Ipv6AddressCount"));
        networkInterface.setPrivateIpAddress(p.getFirst(base + ".PrivateIpAddress"));
        networkInterface.setSecondaryPrivateIpAddressCount(intParam(p, base + ".SecondaryPrivateIpAddressCount"));
        networkInterface.setNetworkCardIndex(intParam(p, base + ".NetworkCardIndex"));
        networkInterface.setPrivateIpAddresses(AwsQueryLists.members(p, base + ".PrivateIpAddresses", null).stream()
                .map(entry -> new LaunchTemplateData.PrivateIpAddress(p.getFirst(entry.prefix() + ".PrivateIpAddress"),
                        boolParam(p, entry.prefix() + ".Primary"))).toList());
        networkInterface.setIpv6Addresses(fieldOfEach(p, base + ".Ipv6Addresses", "Ipv6Address").stream()
                .map(LaunchTemplateData.Ipv6Address::new).toList());
        networkInterface.setIpv4Prefixes(fieldOfEach(p, base + ".Ipv4Prefix", "Ipv4Prefix").stream()
                .map(LaunchTemplateData.Ipv4Prefix::new).toList());
        networkInterface.setIpv4PrefixCount(intParam(p, base + ".Ipv4PrefixCount"));
        networkInterface.setIpv6Prefixes(fieldOfEach(p, base + ".Ipv6Prefix", "Ipv6Prefix").stream()
                .map(LaunchTemplateData.Ipv6Prefix::new).toList());
        networkInterface.setIpv6PrefixCount(intParam(p, base + ".Ipv6PrefixCount"));
        networkInterface.setPrimaryIpv6(boolParam(p, base + ".PrimaryIpv6"));
        String trackingPrefix = base + ".ConnectionTrackingSpecification.";
        if (anyParamStartsWith(p, trackingPrefix)) {
            LaunchTemplateData.ConnectionTrackingSpecification tracking =
                    new LaunchTemplateData.ConnectionTrackingSpecification();
            tracking.setTcpEstablishedTimeout(intParam(p, trackingPrefix + "TcpEstablishedTimeout"));
            tracking.setUdpTimeout(intParam(p, trackingPrefix + "UdpTimeout"));
            tracking.setUdpStreamTimeout(intParam(p, trackingPrefix + "UdpStreamTimeout"));
            networkInterface.setConnectionTrackingSpecification(tracking);
        }
        return networkInterface;
    }

    /**
     * Reads into {@code data} what a launch request, or launch template data under {@code prefix}, says of the options
     * {@link Ec2InstanceLaunchSettings} keeps, {@code ramDisk} being its name of the RAM disk's member.
     */
    static void readInstanceOptions(LaunchTemplateData data, MultivaluedMap<String, String> p, String prefix,
                                    String ramDisk) {
        data.setKernelId(p.getFirst(prefix + "KernelId"));
        data.setRamDiskId(p.getFirst(prefix + ramDisk));
        data.setEbsOptimized(boolParam(p, prefix + "EbsOptimized"));
        data.setDisableApiTermination(boolParam(p, prefix + "DisableApiTermination"));
        data.setDisableApiStop(boolParam(p, prefix + "DisableApiStop"));
        Boolean monitored = boolParam(p, prefix + "Monitoring.Enabled");
        if (monitored != null) {
            LaunchTemplateData.Monitoring monitoring = new LaunchTemplateData.Monitoring();
            monitoring.setEnabled(monitored);
            data.setMonitoring(monitoring);
        }
        if (anyParamStartsWith(p, prefix + "CpuOptions.")) {
            LaunchTemplateData.CpuOptions cpuOptions = new LaunchTemplateData.CpuOptions();
            cpuOptions.setCoreCount(intParam(p, prefix + "CpuOptions.CoreCount"));
            cpuOptions.setThreadsPerCore(intParam(p, prefix + "CpuOptions.ThreadsPerCore"));
            cpuOptions.setAmdSevSnp(p.getFirst(prefix + "CpuOptions.AmdSevSnp"));
            cpuOptions.setNestedVirtualization(p.getFirst(prefix + "CpuOptions.NestedVirtualization"));
            data.setCpuOptions(cpuOptions);
        }
        Boolean enclaved = boolParam(p, prefix + "EnclaveOptions.Enabled");
        if (enclaved != null) {
            LaunchTemplateData.EnclaveOptions enclaveOptions = new LaunchTemplateData.EnclaveOptions();
            enclaveOptions.setEnabled(enclaved);
            data.setEnclaveOptions(enclaveOptions);
        }
        Boolean hibernates = boolParam(p, prefix + "HibernationOptions.Configured");
        if (hibernates != null) {
            LaunchTemplateData.HibernationOptions hibernationOptions = new LaunchTemplateData.HibernationOptions();
            hibernationOptions.setConfigured(hibernates);
            data.setHibernationOptions(hibernationOptions);
        }
        String autoRecovery = p.getFirst(prefix + "MaintenanceOptions.AutoRecovery");
        if (isSet(autoRecovery)) {
            LaunchTemplateData.MaintenanceOptions maintenanceOptions = new LaunchTemplateData.MaintenanceOptions();
            maintenanceOptions.setAutoRecovery(autoRecovery);
            data.setMaintenanceOptions(maintenanceOptions);
        }
        data.setLicenseSpecifications(licenseSpecifications(p, prefix));
    }

    private static List<LaunchTemplateData.LicenseSpecification> licenseSpecifications(
            MultivaluedMap<String, String> p, String prefix) {
        return fieldOfEach(p, prefix + "LicenseSpecification", "LicenseConfigurationArn").stream()
                .map(LaunchTemplateData.LicenseSpecification::new).toList();
    }

    /** RunInstances' refusals of an instance's own groups, subnet and addresses beside network interfaces. */
    public static void validateInstanceGroups(boolean instanceGroups, boolean interfaceGroups) {
        if (instanceGroups && interfaceGroups) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and an instance-level security groups may not be specified on the same request", 400);
        }
    }

    public static void validateInstanceIpv6(boolean instanceAddresses, boolean anyInterfaces) {
        if (instanceAddresses && anyInterfaces) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and instance-level IPv6 addresses may not be specified on the same request", 400);
        }
    }

    public static void validateInstancePlacement(String subnetId, String instancePrivateIp, boolean anyInterfaces) {
        if (subnetId != null && anyInterfaces) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and an instance-level subnet ID may not be specified on the same request", 400);
        }
        if (instancePrivateIp != null && anyInterfaces) {
            throw new AwsException("InvalidParameterCombination",
                    "Network interfaces and an instance-level private IP address may not be specified on the same request", 400);
        }
    }

    public static void validateInterfaceDeletion(String networkInterfaceId, Boolean deleteOnTermination) {
        // AWS only allows DeleteOnTermination=true for a newly created interface.
        if (Boolean.TRUE.equals(deleteOnTermination) && isSet(networkInterfaceId)) {
            throw new AwsException("InvalidParameterCombination",
                    "You can specify true for DeleteOnTermination only when creating a new network interface.", 400);
        }
    }

    /** Whether a launch request sends a network interface of its own, which the template's then do not place. */
    static boolean suppliesInterfaces(MultivaluedMap<String, String> request) {
        return request.keySet().stream().anyMatch(name -> name.startsWith("NetworkInterface."));
    }

    /**
     * The block device mappings a launch request gives, its own {@code BlockDeviceMapping.N} for an empty
     * {@code prefix}, else those of the launch template data under it.
     */
    static List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings(MultivaluedMap<String, String> p,
                                                                          String prefix) {
        List<LaunchTemplateData.BlockDeviceMapping> mappings = new ArrayList<>();
        for (int i = 1; ; i++) {
            // An empty prefix reads RunInstances' own top-level BlockDeviceMapping.N members.
            String base = (prefix.isEmpty() ? "" : prefix + ".") + "BlockDeviceMapping." + i;
            if (!anyParamStartsWith(p, base + ".")) {
                break;
            }
            LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
            mapping.setDeviceName(p.getFirst(base + ".DeviceName"));
            mapping.setVirtualName(p.getFirst(base + ".VirtualName"));
            mapping.setNoDevice(p.getFirst(base + ".NoDevice"));
            if (anyParamStartsWith(p, base + ".Ebs.")) {
                LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
                ebs.setEncrypted(boolParam(p, base + ".Ebs.Encrypted"));
                ebs.setDeleteOnTermination(boolParam(p, base + ".Ebs.DeleteOnTermination"));
                ebs.setIops(intParam(p, base + ".Ebs.Iops"));
                ebs.setKmsKeyId(p.getFirst(base + ".Ebs.KmsKeyId"));
                ebs.setSnapshotId(p.getFirst(base + ".Ebs.SnapshotId"));
                ebs.setVolumeSize(intParam(p, base + ".Ebs.VolumeSize"));
                ebs.setVolumeType(p.getFirst(base + ".Ebs.VolumeType"));
                ebs.setThroughput(intParam(p, base + ".Ebs.Throughput"));
                mapping.setEbs(ebs);
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    /**
     * The block device mappings a launch whose own are {@code own} applies from {@code template}, as
     * {@link #launchMappings} merges them; empty where the launch refuses them, making no volume.
     */
    static Optional<List<LaunchTemplateData.BlockDeviceMapping>> appliedMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        try {
            return Optional.of(launchMappings(template, own));
        } catch (AwsException expected) {
            // The launch refuses the same mappings itself, so it makes no volume and takes no snapshot to check.
            return Optional.empty();
        }
    }

    /**
     * The block device mappings a launch applies: the request's own ({@code own}) merged over those of its
     * {@code template}, device by device; {@code own} where the launch has no template.
     */
    public static List<LaunchTemplateData.BlockDeviceMapping> launchMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        if (template == null) {
            return own;
        }
        // Checked on each side before the merge, which would fold a device named twice into one;
        // a request entry spelling a template device differently ("xvdf") then merges into it.
        Ec2Service.requireValidLaunchDevices(template.getBlockDeviceMappings());
        Ec2Service.requireValidLaunchDevices(own);
        return LaunchTemplateData.BlockDeviceMapping.merge(template.getBlockDeviceMappings(),
                Ec2Service.spelledAs(template.getBlockDeviceMappings(), own));
    }

    /**
     * {@link #launchMappings} for a fleet's or a stack's launch, which is not held to RunInstances' check of each merged
     * device ({@link Ec2Service#requireLaunchableIopsAndThroughput}): an entry changing a template device's type keeps
     * the template's {@code Iops} and {@code Throughput} only where its type takes them.
     */
    public static List<LaunchTemplateData.BlockDeviceMapping> uncheckedLaunchMappings(
            LaunchTemplateData template, List<LaunchTemplateData.BlockDeviceMapping> own) {
        return template == null ? own : Ec2BlockDevices.mergeOverTemplate(template.getBlockDeviceMappings(), own);
    }

    /**
     * The metadata options a request sends under {@code prefix} (RunInstances' {@code MetadataOptions.}, a launch
     * template's, ModifyInstanceMetadataOptions' own), each field null where it sends none, so that a template's or
     * the launch default applies ({@link #launchMetadataOptions}).
     */
    static LaunchTemplateData.MetadataOptions metadataOptions(MultivaluedMap<String, String> p, String prefix) {
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setHttpTokens(p.getFirst(prefix + "HttpTokens"));
        options.setHttpPutResponseHopLimit(intParam(p, prefix + "HttpPutResponseHopLimit"));
        options.setHttpEndpoint(p.getFirst(prefix + "HttpEndpoint"));
        options.setHttpProtocolIpv6(p.getFirst(prefix + "HttpProtocolIpv6"));
        options.setInstanceMetadataTags(p.getFirst(prefix + "InstanceMetadataTags"));
        return options;
    }

    /**
     * The metadata options a launch applies: those it sends ({@code own}) merged over those of its {@code template},
     * field by field; {@code own} where the launch has no template or the template gives none. The launch defaults
     * fill the rest when the instance is made ({@code Ec2Service.runInstances}).
     */
    static LaunchTemplateData.MetadataOptions launchMetadataOptions(LaunchTemplateData template,
                                                                    LaunchTemplateData.MetadataOptions own) {
        return template == null || template.getMetadataOptions() == null ? own
                : LaunchTemplateData.MetadataOptions.merge(template.getMetadataOptions(), own);
    }

    /**
     * The instance type a launch applies: its own, else its launch template's ({@link #taken}), else none, for
     * {@link Ec2Service#runInstances} to give its default. The launch and IAM's check of the instances it makes both
     * read it here, so they agree.
     */
    static String instanceType(MultivaluedMap<String, String> request, LaunchTemplateData taken) {
        String own = request.getFirst("InstanceType");
        return isSet(own) || taken == null ? own : taken.getInstanceType();
    }

    /**
     * One override of a fleet's config: the parameters the fleet's launch reads from it in place of its launch
     * template's, its block device mappings merged over the template's ({@link #launchMappings}), and what the fleet
     * chooses its launches by: the units an instance of it counts for, its priority and its price limit, each null
     * where it gives none.
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record FleetOverride(String instanceType, String imageId, String subnetId, String availabilityZone,
                         List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings, Double weightedCapacity,
                         Double priority, String maxPrice) {

        /** The override of a config giving none, whose launch takes its template's parameters alone. */
        static final FleetOverride NONE = new FleetOverride(null, null, null, null);

        FleetOverride {
            blockDeviceMappings = blockDeviceMappings == null ? List.of() : List.copyOf(blockDeviceMappings);
        }

        FleetOverride(String instanceType, String imageId, String subnetId, String availabilityZone) {
            this(instanceType, imageId, subnetId, availabilityZone, List.of());
        }

        FleetOverride(String instanceType, String imageId, String subnetId, String availabilityZone,
                      List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings) {
            this(instanceType, imageId, subnetId, availabilityZone, blockDeviceMappings, null, null, null);
        }

        /** The units of the target capacity an instance of this launch fills. */
        double units() {
            return weightedCapacity == null ? 1 : weightedCapacity;
        }
    }

    /**
     * A config of a fleet: the launch template it names, by its id, its name and the version, as the request sends
     * them, and its overrides, each launching apart; none where it gives none.
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record FleetConfig(String launchTemplateId, String launchTemplateName, String version,
                       List<FleetOverride> overrides) {

        FleetConfig {
            overrides = overrides == null ? List.of() : List.copyOf(overrides);
        }

        /** The overrides the config launches with: its own, else one giving nothing. */
        List<FleetOverride> launches() {
            return overrides.isEmpty() ? List.of(FleetOverride.NONE) : overrides;
        }
    }

    /**
     * The configs of a CreateFleet request, under the wire name the generated IAM table reads them by, as the fleet
     * launches them: numbered from 1 to the first the request sends nothing of, each with its overrides numbered from
     * 1 to the first giving none of an instance type, an image, a subnet, an availability zone, a block device mapping,
     * a weight, a priority and a price.
     *
     * @throws AwsException for a weight or priority that is no number, or none AWS takes
     */
    static List<FleetConfig> fleetConfigs(MultivaluedMap<String, String> p) {
        String configs = RequestResources.ec2WireName("ec2:CreateFleet", "LaunchTemplateConfigs")
                .orElseThrow(() -> new IllegalStateException(
                        "The IAM request resources table gives CreateFleet's LaunchTemplateConfigs no wire name"));
        List<FleetConfig> found = new ArrayList<>();
        for (int i = 1; anyParamStartsWith(p, configs + "." + i + "."); i++) {
            String base = configs + "." + i;
            List<FleetOverride> overrides = new ArrayList<>();
            for (int j = 1; ; j++) {
                String overrideBase = base + ".Overrides." + j;
                FleetOverride override = new FleetOverride(p.getFirst(overrideBase + ".InstanceType"),
                        p.getFirst(overrideBase + ".ImageId"), p.getFirst(overrideBase + ".SubnetId"),
                        p.getFirst(overrideBase + ".AvailabilityZone"),
                        blockDeviceMappings(p, overrideBase),
                        fleetNumber(p, overrideBase + ".WeightedCapacity", false),
                        fleetNumber(p, overrideBase + ".Priority", true), blankAsNull(p.getFirst(overrideBase + ".MaxPrice")));
                if (override.equals(FleetOverride.NONE)) {
                    break;
                }
                overrides.add(override);
            }
            found.add(new FleetConfig(p.getFirst(base + ".LaunchTemplateSpecification.LaunchTemplateId"),
                    p.getFirst(base + ".LaunchTemplateSpecification.LaunchTemplateName"),
                    p.getFirst(base + ".LaunchTemplateSpecification.Version"), List.copyOf(overrides)));
        }
        return List.copyOf(found);
    }

    /** The number {@code name} gives, null for none: above 0, or from 0 where {@code zero} is one too. */
    private static Double fleetNumber(MultivaluedMap<String, String> p, String name, boolean zero) {
        String value = blankAsNull(p.getFirst(name));
        if (value == null) {
            return null;
        }
        try {
            double number = Double.parseDouble(value);
            if (Double.isFinite(number) && (number > 0 || zero && number == 0)) {
                return number;
            }
        } catch (NumberFormatException refused) {
            // answered below
        }
        throw new AwsException("InvalidParameterValue", "Value (" + value + ") for parameter " + name
                + " is invalid.", 400);
    }

    private static String blankAsNull(String value) {
        return isSet(value) ? value : null;
    }

    /**
     * The instance type a fleet's launch with {@code override} launches: the override's where it gives one that is not
     * blank, else its template's.
     */
    static String fleetInstanceType(LaunchTemplateData template, FleetOverride override) {
        return isSet(override.instanceType()) ? override.instanceType() : template.getInstanceType();
    }

    /**
     * The launch a fleet makes its instance numbered {@code instance} with, counting from 0: its {@code launches} in
     * turn, starting again from the first.
     */
    static <T> T fleetLaunchAt(List<T> launches, int instance) {
        return launches.get(instance % launches.size());
    }

    /**
     * The order, as positions in {@code launches}, a fleet tries its launches in for the instance numbered
     * {@code instance}: in turn from the one {@link #fleetLaunchAt} gives, or, {@code byPriority}, those of the
     * highest priority in turn and then the others by theirs. AWS: "The lower the number, the higher the priority. If
     * no number is set, the launch template override has the lowest priority."
     */
    static List<Integer> fleetLaunchOrder(List<FleetOverride> launches, boolean byPriority, int instance) {
        ToDoubleFunction<Integer> priority = position -> {
            Double given = launches.get(position).priority();
            return !byPriority ? 0 : given == null ? Double.MAX_VALUE : given;
        };
        List<Integer> ranked = IntStream.range(0, launches.size()).boxed()
                .sorted(Comparator.comparingDouble(priority)).toList();
        List<Integer> first = ranked.stream().filter(position -> priority.applyAsDouble(position)
                == priority.applyAsDouble(ranked.getFirst())).toList();
        List<Integer> order = new ArrayList<>();
        for (int next = 0; next < first.size(); next++) {
            order.add(fleetLaunchAt(first, instance + next));
        }
        order.addAll(ranked.subList(first.size(), ranked.size()));
        return order;
    }

    /**
     * The launches, as positions in {@code launches}, that fill {@code capacity} units at once, each filling its own
     * ({@link FleetOverride#units}), so that the last may go past it, but no more than {@code limit} of them.
     */
    static List<Integer> fleetLaunches(List<FleetOverride> launches, double capacity, boolean byPriority, int limit) {
        List<Integer> made = new ArrayList<>();
        for (double units = 0; units < capacity && made.size() < limit; ) {
            int next = fleetLaunchOrder(launches, byPriority, made.size()).getFirst();
            made.add(next);
            units += launches.get(next).units();
        }
        return made;
    }

    /**
     * The parts of {@code template} a fleet's launch with {@code override} takes: the image where the override gives
     * none that is not blank; the key pair; the security groups (its own, else its primary interface's); the subnet it
     * takes ({@link #fleetTemplateSubnetId}) where the override gives none that is not blank, as its primary
     * interface's; the interfaces it makes beside that one; its capacity reservation; and its block device mappings, as
     * the launch merges its override's over them, for each device its override gives no snapshot of its own
     * ({@link #takenMappings}), the snapshots of which the launch makes volumes from; its tags; and its license
     * configurations. A fleet
     * places no launch on an interface its template names.
     */
    static LaunchTemplateData fleetTaken(LaunchTemplateData template, FleetOverride override) {
        LaunchTemplateData taken = new LaunchTemplateData();
        if (!isSet(override.imageId())) {
            taken.setImageId(template.getImageId());
        }
        taken.setKeyName(template.getKeyName());
        taken.setSecurityGroupIds(new ArrayList<>(template.effectiveSecurityGroupIds()));
        taken.setSecurityGroups(template.getSecurityGroups());
        String subnetId = fleetTemplateSubnetId(template);
        if (!isSet(override.subnetId()) && subnetId != null) {
            LaunchTemplateData.NetworkInterface placed = new LaunchTemplateData.NetworkInterface();
            placed.setDeviceIndex(0);
            placed.setSubnetId(subnetId);
            taken.setNetworkInterfaces(new ArrayList<>(List.of(placed)));
        }
        template.furtherNetworkInterfaces().stream().filter(further -> !further.existing())
                .forEach(taken.getNetworkInterfaces()::add);
        taken.setCapacityReservationSpecification(template.getCapacityReservationSpecification());
        taken.setBlockDeviceMappings(takenMappings(template, override.blockDeviceMappings()));
        taken.setTagSpecifications(template.getTagSpecifications());
        taken.setLicenseSpecifications(template.getLicenseSpecifications());
        return taken;
    }

    /**
     * Where a fleet's launch is placed, as the fleet places it and IAM's check of the instances it makes reads it: in
     * its override's zone, else, where its override names a subnet, that subnet's, else in its template's zone, else
     * its template subnet's ({@link #fleetTemplateSubnetId}). The subnet is its override's, else its template's.
     */
    static FleetPlacement fleetPlacement(LaunchTemplateData template, FleetOverride override) {
        String subnetId = isSet(override.subnetId()) ? override.subnetId() : fleetTemplateSubnetId(template);
        String zone = isSet(override.availabilityZone()) || isSet(override.subnetId()) || template.getPlacement() == null
                ? override.availabilityZone() : template.getPlacement().getAvailabilityZone();
        return new FleetPlacement(isSet(zone) ? zone : null, subnetId);
    }

    /**
     * Where a fleet's launch is placed ({@link #fleetPlacement}): in the zone it names, null for none, else in the
     * subnet's, null for none, else where a launch naming neither is placed.
     */
    record FleetPlacement(String availabilityZone, String subnetId) {
    }

    /**
     * The subnet a fleet's launch takes from {@code template}: its primary interface's (device index 0), else the
     * first of its interfaces naming one; null where none does.
     */
    static String fleetTemplateSubnetId(LaunchTemplateData template) {
        LaunchTemplateData.NetworkInterface primary = template.primaryNetworkInterface();
        if (primary != null && isSet(primary.getSubnetId())) {
            return primary.getSubnetId();
        }
        return template.getNetworkInterfaces().stream()
                .map(LaunchTemplateData.NetworkInterface::getSubnetId)
                .filter(Ec2LaunchTemplateInputs::isSet)
                .findFirst()
                .orElse(null);
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
