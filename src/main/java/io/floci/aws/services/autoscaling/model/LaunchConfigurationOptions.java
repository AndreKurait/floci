package io.floci.aws.services.autoscaling.model;

import java.util.List;

/**
 * The CreateLaunchConfiguration members that are stored and described without driving a launch:
 * the retired ClassicLink link, EBS optimisation, the kernel and RAM disk, the tenancy and the
 * spot price. Every member is optional.
 */
public record LaunchConfigurationOptions(
        String classicLinkVpcId,
        List<String> classicLinkVpcSecurityGroups,
        Boolean ebsOptimized,
        String kernelId,
        String ramDiskId,
        String placementTenancy,
        String spotPrice) {

    private static final LaunchConfigurationOptions NONE =
            new LaunchConfigurationOptions(null, List.of(), null, null, null, null, null);

    /** No member set. */
    public static LaunchConfigurationOptions none() {
        return NONE;
    }
}
