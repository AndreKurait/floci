package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What AWS refuses in the name, the version description and the data of a launch template, with the codes and texts its
 * evaluation suite records. AWS stores the rest as it is given, an instance type or a market type that does not exist
 * too, and refuses it at the launch.
 */
final class LaunchTemplateRules {

    private static final String DATA = "LaunchTemplateData.";
    /** The members of {@code RequestLaunchTemplateData}, as its page in the API reference names them. */
    private static final Set<String> DATA_MEMBERS = Set.of("BlockDeviceMapping", "CapacityReservationSpecification",
            "CpuOptions", "CreditSpecification", "DisableApiStop", "DisableApiTermination", "EbsOptimized",
            "ElasticGpuSpecification", "ElasticInferenceAccelerator", "EnclaveOptions", "HibernationOptions",
            "IamInstanceProfile", "ImageId", "InstanceInitiatedShutdownBehavior", "InstanceMarketOptions",
            "InstanceRequirements", "InstanceType", "KernelId", "KeyName", "LicenseSpecification",
            "MaintenanceOptions", "MetadataOptions", "Monitoring", "NetworkInterface", "NetworkPerformanceOptions",
            "Operator", "Placement", "PrivateDnsNameOptions", "RamDiskId", "SecondaryInterface", "SecurityGroup",
            "SecurityGroupId", "TagSpecification", "UserData");
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9().\\-/_]{3,128}");
    private static final Pattern VERSION_NUMBER = Pattern.compile("[-+]?[0-9]{1,18}");
    private static final int DESCRIPTION_LENGTH = 255;
    private static final int LISTED_INSTANCE_TYPES = 400;
    private static final Pattern LISTED_INSTANCE_TYPE = Pattern.compile("[a-zA-Z0-9.*-]{1,30}");

    /** The options of one value among a few, by the name and the list of values AWS's text gives. */
    private enum Choice {
        HTTP_TOKENS("http-tokens", "‘optional’ or ‘required’", "optional", "required"),
        HTTP_ENDPOINT("http-endpoint", "‘enabled’ or ‘disabled’", "enabled", "disabled"),
        HTTP_PROTOCOL_IPV6("http-protocol-ipv6", "‘enabled’ or ‘disabled’", "enabled", "disabled"),
        HOST_NAME_TYPE("host-name-type", "‘ip-name’ or ‘resource-name’", "ip-name", "resource-name"),
        AUTO_RECOVERY("auto-recovery", "‘default’ or ‘disabled’", "default", "disabled"),
        INSTANCE_GENERATION("instance-generation", "‘current’ or ‘previous’", "current", "previous"),
        BURSTABLE_PERFORMANCE("burstable-performance", "‘included’, ‘required’, or ‘excluded’",
                "included", "required", "excluded"),
        BARE_METAL("bare-metal", "‘included’, ‘required’, or ’excluded’", "included", "required", "excluded"),
        /** The API reference has {@code habana} beside the values of the text. */
        ACCELERATOR_MANUFACTURER("accelerator-manufacturer", "‘nvidia’, ‘amd’, ‘amazon-web-services’, or ‘xilinx’",
                "nvidia", "amd", "amazon-web-services", "xilinx", "habana"),
        /** The API reference has more values than the text. */
        ACCELERATOR_NAME("accelerator-name", "‘a100’, ‘v100’, ‘k80’, ‘t4’, ‘m60’, ‘radeon-pro-v520’, ‘vu9p’, "
                + "‘inferentia’ or ‘k520’", "a100", "inferentia", "k520", "k80", "m60", "radeon-pro-v520", "t4", "vu9p",
                "v100", "a10g", "h100", "t4g", "l40s", "l4", "gaudi-hl-205", "inferentia2", "trainium", "trainium2",
                "u30");

        private final String option;
        private final String listed;
        private final Set<String> values;

        Choice(String option, String listed, String... values) {
            this.option = option;
            this.listed = listed;
            this.values = Set.of(values);
        }

        void require(String value) {
            if (Ec2QueryProtocol.isSet(value) && !values.contains(value)) {
                throw invalidValue("A value of ‘" + value + "’ is not valid for " + option + ". Valid values are "
                        + listed + ".");
            }
        }
    }

    private LaunchTemplateRules() {
    }

    static boolean isName(String name) {
        return NAME.matcher(name).matches();
    }

    static void requireName(String name) {
        if (!isName(name)) {
            throw new AwsException("InvalidLaunchTemplateName.MalformedException", "A launch template name must be "
                    + "between 3 and 128 characters, and may contain letters, numbers, and the following characters: "
                    + "- ( ) . / _.", 400);
        }
    }

    /** What AWS answers to an id no template has. */
    static AwsException idNotFound(String id) {
        return new AwsException("InvalidLaunchTemplateId.NotFound",
                "The specified launch template, with template ID " + id + ", does not exist.", 400);
    }

    /** What AWS answers to a name no template has: one that none can have is malformed. */
    static AwsException nameNotFound(String name) {
        requireName(name);
        return new AwsException("InvalidLaunchTemplateName.NotFoundException",
                "The specified launch template, with template name " + name + ", does not exist.", 400);
    }

    /** Refuses version numbers where no template is named: what AWS then lists is that of all templates. */
    static void requireTemplateOfVersions(String id, String name, List<String> versions) {
        boolean named = (id != null && !id.isBlank()) || (name != null && !name.isBlank());
        if (!named && !Set.of("$Latest", "$Default").containsAll(versions)) {
            throw invalidValue("To describe the launch template data for all your launch templates, for ‘--versions’ "
                    + "specify ‘$Latest’, ‘$Default’, or both, and omit ‘--launch-template-id’, "
                    + "‘--launch-template-name’, and version numbers. To describe the launch template data for a "
                    + "specific launch template, specify ‘--launch-template-id’ or ‘--launch-template-name’, and for "
                    + "‘--versions’ specify one or more of the following values: ‘$Latest’, ‘$Default’, or one or more "
                    + "version numbers.");
        }
    }

    static AwsException versionNotFound(String message) {
        return new AwsException("InvalidLaunchTemplateId.VersionNotFound", message, 400);
    }

    /** The number {@code version} is, once {@code $Default} and {@code $Latest} are read as theirs; else refused. */
    static String versionNumber(String version) {
        if (!VERSION_NUMBER.matcher(version).matches()) {
            throw invalidValue("Invalid launch template version: either '$Default', '$Latest', or a numeric version "
                    + "are allowed.");
        }
        return Long.toString(Long.parseLong(version));
    }

    static void requireDescription(String description) {
        if (description != null && description.length() > DESCRIPTION_LENGTH) {
            throw invalidValue("Launch template version description must be less than 256 characters.");
        }
    }

    /** Refuses a member the template data does not have, which AWS names without what stands before it. */
    static void requireKnownMembers(MultivaluedMap<String, String> request) {
        for (String parameter : request.keySet()) {
            if (parameter.startsWith(DATA)) {
                String member = parameter.substring(DATA.length()).split("\\.", 2)[0];
                if (!DATA_MEMBERS.contains(member)) {
                    throw new AwsException("UnknownParameter", "The parameter " + member + " is not recognized", 400);
                }
            }
        }
    }

    /** Checks the values of the data a request gives, not those a new version takes from its source. */
    static void requireValues(LaunchTemplateData data) {
        if (data == null) {
            return;
        }
        requireImage(data.getImageId());
        LaunchTemplateData.MetadataOptions metadata = data.getMetadataOptions();
        if (metadata != null) {
            Choice.HTTP_TOKENS.require(metadata.getHttpTokens());
            Choice.HTTP_ENDPOINT.require(metadata.getHttpEndpoint());
            Choice.HTTP_PROTOCOL_IPV6.require(metadata.getHttpProtocolIpv6());
        }
        if (data.getPrivateDnsNameOptions() != null) {
            Choice.HOST_NAME_TYPE.require(data.getPrivateDnsNameOptions().getHostnameType());
        }
        if (data.getMaintenanceOptions() != null) {
            Choice.AUTO_RECOVERY.require(data.getMaintenanceOptions().getAutoRecovery());
        }
        requireCpuOptions(data.getCpuOptions());
        requireOneZone(data.getPlacement());
        requireInstanceRequirements(data.getInstanceRequirements());
    }

    /** Floci's own images have a name after the prefix, so what follows it is not checked. */
    private static void requireImage(String imageId) {
        if (Ec2QueryProtocol.isSet(imageId) && !imageId.startsWith("ami-") && !imageId.startsWith("resolve:ssm:")) {
            throw new AwsException("InvalidAMIID.Malformed", "The image ID '" + imageId + "' is not valid. The "
                    + "expected format is ami-xxxxxxxx or ami-xxxxxxxxxxxxxxxxx.", 400);
        }
    }

    private static void requireCpuOptions(LaunchTemplateData.CpuOptions options) {
        if (options == null) {
            return;
        }
        List<String> valid = List.of("enabled", "disabled");
        String amdSevSnp = options.getAmdSevSnp();
        if (Ec2QueryProtocol.isSet(amdSevSnp) && !valid.contains(amdSevSnp)) {
            throw invalidValue("A value of '" + amdSevSnp + "' is not valid for AmdSevSnp. Valid values: "
                    + String.join(",", valid));
        }
        String nested = options.getNestedVirtualization();
        if (Ec2QueryProtocol.isSet(nested) && !valid.contains(nested)) {
            throw invalidValue("A value of '" + nested + "' is not valid for Nested Virtualization");
        }
    }

    private static void requireOneZone(LaunchTemplateData.Placement placement) {
        if (placement != null && Ec2QueryProtocol.isSet(placement.getAvailabilityZone())
                && Ec2QueryProtocol.isSet(placement.getAvailabilityZoneId())) {
            throw new AwsException("InvalidParameterCombination", "You cannot specify a value for AvailabilityZone and "
                    + "AvailabilityZoneId in the same request. Specify either a AvailabilityZoneId or an "
                    + "AvailabilityZone and try again.", 400);
        }
    }

    private static void requireInstanceRequirements(LaunchTemplateData.InstanceRequirements requirements) {
        if (requirements == null) {
            return;
        }
        requireInstanceTypes("AllowedInstanceTypes", requirements.getAllowedInstanceTypes());
        requireInstanceTypes("ExcludedInstanceTypes", requirements.getExcludedInstanceTypes());
        requirements.getInstanceGenerations().forEach(Choice.INSTANCE_GENERATION::require);
        Choice.BARE_METAL.require(requirements.getBareMetal());
        Choice.BURSTABLE_PERFORMANCE.require(requirements.getBurstablePerformance());
        requirements.getAcceleratorManufacturers().forEach(Choice.ACCELERATOR_MANUFACTURER::require);
        requirements.getAcceleratorNames().forEach(Choice.ACCELERATOR_NAME::require);
    }

    private static void requireInstanceTypes(String member, List<String> types) {
        if (types.size() > LISTED_INSTANCE_TYPES) {
            throw invalidValue(member + " contains more than the maximum allowed number of items (400).");
        }
        types.stream().filter(Objects::nonNull).filter(type -> !LISTED_INSTANCE_TYPE.matcher(type).matches())
                .findFirst().ifPresent(type -> {
                    throw invalidValue("The value '" + type + "' is not valid for InstanceRequirements." + member
                            + ". Specify one instance type only.");
                });
    }

    private static AwsException invalidValue(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
