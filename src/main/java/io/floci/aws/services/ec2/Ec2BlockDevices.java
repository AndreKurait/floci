package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.LaunchTemplateData;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Request-local, field-wise launch overrides; never changes an AMI or template. */
public final class Ec2BlockDevices {
    private Ec2BlockDevices() {}

    /** A launch's entries over an image's: one changing a device's type leaves the image's performance settings. */
    static List<LaunchTemplateData.BlockDeviceMapping> merge(
            List<LaunchTemplateData.BlockDeviceMapping> image,
            List<LaunchTemplateData.BlockDeviceMapping> overrides) {
        return merge(image, overrides, false);
    }

    /** A launch's entries over a template's: one changing a device's type keeps the settings its type takes. */
    static List<LaunchTemplateData.BlockDeviceMapping> mergeOverTemplate(
            List<LaunchTemplateData.BlockDeviceMapping> template,
            List<LaunchTemplateData.BlockDeviceMapping> overrides) {
        return merge(template, overrides, true);
    }

    private static List<LaunchTemplateData.BlockDeviceMapping> merge(
            List<LaunchTemplateData.BlockDeviceMapping> inherited,
            List<LaunchTemplateData.BlockDeviceMapping> overrides, boolean keepsTaken) {
        Ec2Service.requireValidLaunchDevices(inherited);
        Ec2Service.requireValidLaunchDevices(overrides);
        Map<String, LaunchTemplateData.BlockDeviceMapping> result = new LinkedHashMap<>();
        for (List<LaunchTemplateData.BlockDeviceMapping> layer
                : List.of(inherited, Ec2Service.spelledAs(inherited, overrides))) {
            for (LaunchTemplateData.BlockDeviceMapping mapping : layer) {
                validatePerformance(mapping);
                LaunchTemplateData.BlockDeviceMapping old = result.get(mapping.getDeviceName());
                LaunchTemplateData.BlockDeviceMapping merged = old == null ? mapping
                        : LaunchTemplateData.BlockDeviceMapping.merge(List.of(old), List.of(mapping)).getFirst();
                if (old != null && old.getEbs() != null && mapping.getEbs() != null && merged.getEbs() != null
                        && mapping.getEbs().getVolumeType() != null
                        && !Objects.equals(mapping.getEbs().getVolumeType(), old.getEbs().getVolumeType())) {
                    String type = mapping.getEbs().getVolumeType();
                    if (!keepsTaken || !Ec2Service.takesIops(type)) {
                        merged.getEbs().setIops(mapping.getEbs().getIops());
                    }
                    if (!keepsTaken || !Ec2Service.takesThroughput(type)) {
                        merged.getEbs().setThroughput(mapping.getEbs().getThroughput());
                    }
                }
                result.put(mapping.getDeviceName(), merged);
            }
        }
        return new ArrayList<>(result.values());
    }

    private static void validatePerformance(LaunchTemplateData.BlockDeviceMapping mapping) {
        LaunchTemplateData.Ebs ebs = mapping.getEbs();
        if (mapping.getNoDevice() != null || mapping.namesInstanceStore() || ebs == null) {
            return;
        }
        if ((ebs.getIops() != null && ebs.getIops() <= 0)
                || (ebs.getThroughput() != null && ebs.getThroughput() <= 0)) {
            throw new AwsException("InvalidBlockDeviceMapping", "Invalid EBS size, type or performance settings.", 400);
        }
        if (ebs.getVolumeType() == null) {
            return;
        }
        String type = ebs.getVolumeType();
        if (ebs.getIops() != null && !Ec2Service.takesIops(type)) {
            throw new AwsException("InvalidParameterCombination", "The parameter Iops is not supported for " + type, 400);
        }
        if (ebs.getThroughput() != null && !Ec2Service.takesThroughput(type)) {
            throw new AwsException("InvalidParameterCombination", "The parameter Throughput is not supported for " + type, 400);
        }
    }
}
