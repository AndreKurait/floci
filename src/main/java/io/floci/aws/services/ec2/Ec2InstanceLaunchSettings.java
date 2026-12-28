package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.LaunchTemplateData;

/**
 * What a CloudFormation instance fixes at launch that RunInstances' arguments do not carry in Floci: the placement
 * group it joins and its partition of it, its CPU options and whether it is configured for hibernation or enclaves. A
 * null member leaves the launch default, which DescribeInstances reports as one core with one thread, no hibernation
 * and no enclave.
 */
public record Ec2InstanceLaunchSettings(InstancePlacementRequest placement, LaunchTemplateData.CpuOptions cpuOptions,
                                        LaunchTemplateData.HibernationOptions hibernationOptions,
                                        LaunchTemplateData.EnclaveOptions enclaveOptions) {

    /** The name of the placement group; null for none, and for one named by its id. */
    public String placementGroupName() {
        return placement == null ? null : placement.groupName();
    }

    /** Whether the settings change nothing about the launch. */
    public boolean isEmpty() {
        return (placement == null || !placement.followsLaunch()) && cpuOptions == null && hibernationOptions == null
                && enclaveOptions == null;
    }

    /** Refuses a combination or value EC2 refuses, with the error code and message EC2 gives. */
    public void validate() {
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
        }
        if (hibernationOptions != null && Boolean.TRUE.equals(hibernationOptions.getConfigured())
                && enclaveOptions != null && Boolean.TRUE.equals(enclaveOptions.getEnabled())) {
            throw new AwsException("InvalidParameterCombination",
                    "You can't enable hibernation and Nitro Enclaves on the same instance.", 400);
        }
    }
}
