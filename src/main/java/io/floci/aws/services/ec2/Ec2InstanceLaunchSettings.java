package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.ws.rs.core.MultivaluedMap;

/**
 * What a launch fixes about its instances beside RunInstances' arguments in Floci: where they are placed, and of
 * {@code options} the kernel and RAM disk, the CPU, hibernation, enclave and maintenance options, EBS optimization,
 * detailed monitoring, the license configurations, and the termination and stop protection. A null member leaves the
 * launch default, which DescribeInstances reports as one core with one thread, no hibernation, no enclave, no EBS
 * optimization, basic monitoring and automatic recovery.
 */
public record Ec2InstanceLaunchSettings(InstancePlacementRequest placement, LaunchTemplateData options) {

    public Ec2InstanceLaunchSettings(InstancePlacementRequest placement, LaunchTemplateData.CpuOptions cpuOptions,
                                     LaunchTemplateData.HibernationOptions hibernationOptions,
                                     LaunchTemplateData.EnclaveOptions enclaveOptions) {
        this(placement, new LaunchTemplateData());
        options.setCpuOptions(cpuOptions);
        options.setHibernationOptions(hibernationOptions);
        options.setEnclaveOptions(enclaveOptions);
    }

    /**
     * The settings of a launch whose own parameters are {@code request}, each option the request's, else that of its
     * launch template {@code template}, null for none.
     */
    public static Ec2InstanceLaunchSettings ofLaunch(MultivaluedMap<String, String> request,
                                                     InstancePlacementRequest placement, LaunchTemplateData template) {
        LaunchTemplateData own = new LaunchTemplateData();
        Ec2LaunchTemplateInputs.readInstanceOptions(own, request, "", "RamdiskId");
        String hostResourceGroup = request.getFirst("Placement.HostResourceGroupArn");
        if (set(hostResourceGroup)) {
            LaunchTemplateData.Placement placed = new LaunchTemplateData.Placement();
            placed.setHostResourceGroupArn(hostResourceGroup);
            own.setPlacement(placed);
        }
        return new Ec2InstanceLaunchSettings(placement, template == null ? own : template.mergedWith(own));
    }

    /** The settings of a launch that takes its options from {@code template} alone and gives no placement. */
    public static Ec2InstanceLaunchSettings ofTemplate(LaunchTemplateData template) {
        return new Ec2InstanceLaunchSettings(null, template);
    }

    /**
     * These settings without the termination and the stop protection, either of which keeps an instance from being
     * terminated, for a launch that is still to be undone if a step fails.
     */
    public Ec2InstanceLaunchSettings withoutProtection() {
        if (options.getDisableApiTermination() == null && options.getDisableApiStop() == null) {
            return this;
        }
        LaunchTemplateData unprotected = new LaunchTemplateData(options);
        unprotected.setDisableApiTermination(null);
        unprotected.setDisableApiStop(null);
        return new Ec2InstanceLaunchSettings(placement, unprotected);
    }

    public LaunchTemplateData.CpuOptions cpuOptions() {
        return options.getCpuOptions();
    }

    public LaunchTemplateData.HibernationOptions hibernationOptions() {
        return options.getHibernationOptions();
    }

    public LaunchTemplateData.EnclaveOptions enclaveOptions() {
        return options.getEnclaveOptions();
    }

    /** The name of the placement group; null for none, and for one named by its id. */
    public String placementGroupName() {
        return placement == null ? null : placement.groupName();
    }

    /** Whether {@code instance} is given any of the options, which are recorded on it. */
    boolean recordOn(Instance instance) {
        boolean recorded = false;
        if (set(options.getKernelId())) {
            instance.setKernelId(options.getKernelId());
            recorded = true;
        }
        if (set(options.getRamDiskId())) {
            instance.setRamdiskId(options.getRamDiskId());
            recorded = true;
        }
        if (cpuOptions() != null) {
            instance.setCpuOptions(cpuOptions());
            recorded = true;
        }
        if (hibernationOptions() != null) {
            instance.setHibernationOptions(hibernationOptions());
            recorded = true;
        }
        if (enclaveOptions() != null) {
            instance.setEnclaveOptions(enclaveOptions());
            recorded = true;
        }
        if (options.getMaintenanceOptions() != null) {
            instance.setMaintenanceOptions(options.getMaintenanceOptions());
            recorded = true;
        }
        if (options.getEbsOptimized() != null) {
            instance.setEbsOptimized(options.getEbsOptimized());
            recorded = true;
        }
        if (options.getMonitoring() != null && options.getMonitoring().getEnabled() != null) {
            instance.setMonitoring(options.getMonitoring().getEnabled() ? "enabled" : "disabled");
            recorded = true;
        }
        if (!options.getLicenseSpecifications().isEmpty()) {
            instance.setLicenses(options.getLicenseSpecifications());
            recorded = true;
        }
        if (options.getDisableApiStop() != null) {
            instance.setDisableApiStop(options.getDisableApiStop());
            recorded = true;
        }
        if (options.getDisableApiTermination() != null) {
            instance.setDisableApiTermination(options.getDisableApiTermination());
            recorded = true;
        }
        return recorded;
    }

    private static boolean set(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Refuses a combination or value EC2 refuses, with the error code and message EC2 gives, and a launch into a host
     * resource group: Floci has none, and an instance launched beside it would not be on the hosts asked for.
     */
    public void validate() {
        if (options.getPlacement() != null) {
            requireNoHostResourceGroup(options.getPlacement().getHostResourceGroupArn());
        }
        LaunchTemplateData.CpuOptions cpuOptions = cpuOptions();
        if (cpuOptions != null) {
            Integer cores = cpuOptions.getCoreCount();
            if (cores != null && cores < 1) {
                throw new AwsException("InvalidParameterValue",
                        "Value (" + cores + ") for parameter CoreCount is invalid. Valid values are 1 or more.", 400);
            }
            Integer threads = cpuOptions.getThreadsPerCore();
            if (threads != null && threads != 1 && threads != 2) {
                throw new AwsException("InvalidParameterValue",
                        "Value (" + threads + ") for parameter ThreadsPerCore is invalid. Valid values are 1 or 2.",
                        400);
            }
            String nested = cpuOptions.getNestedVirtualization();
            if (set(nested) && !"enabled".equals(nested) && !"disabled".equals(nested)) {
                throw new AwsException("InvalidParameterValue", "The value specified for Nested Virtualization in "
                        + "CpuOptions is not valid. Specify a valid value and try again.", 400);
            }
        }
        requireNoHibernatedEnclave(hibernationOptions(), enclaveOptions());
        LaunchTemplateData.MaintenanceOptions maintenance = options.getMaintenanceOptions();
        if (maintenance != null) {
            Ec2Service.requireParameterValue("AutoRecovery", maintenance.getAutoRecovery(), "disabled", "default");
        }
    }

    static void requireNoHostResourceGroup(String arn) {
        if (set(arn)) {
            throw new AwsException("UnsupportedOperation", "Host resource groups are not supported.", 400);
        }
    }

    static void requireNoHibernatedEnclave(LaunchTemplateData.HibernationOptions hibernation,
                                           LaunchTemplateData.EnclaveOptions enclave) {
        if (hibernation != null && Boolean.TRUE.equals(hibernation.getConfigured())
                && enclave != null && Boolean.TRUE.equals(enclave.getEnabled())) {
            throw new AwsException("InvalidParameterCombination",
                    "You can't enable hibernation and Nitro Enclaves on the same instance.", 400);
        }
    }
}
