package io.floci.aws.services.ec2;

import java.util.List;

/**
 * The container image an AMI runs and how it boots. {@code guestVmMemoryOverheadMib} is above zero only for an image
 * whose container boots a full guest virtual machine under its own startup contract ({@code guestRuntime: image}): the
 * MiB its emulator needs beside the guest's memory, which is the instance type's. {@code swapDevice} is where the image
 * looks for an EBS volume to make its swap space of, or null, and {@code swapGib} the size of the volume that the
 * instance has there, 0 without one. {@code tmpfsMounts} are the file systems in memory that the image expects.
 * {@code dockerRuntime} names the OCI runtime of the container, or is null for the Docker daemon's default.
 */
public record ResolvedAmiImage(String dockerImage, String guestRuntime, boolean cloudInit,
                               String dockerPlatform, List<Ec2ImageCatalog.VolumeMount> volumeMounts,
                               int guestVmMemoryOverheadMib, String swapDevice, int swapGib,
                               List<Ec2ImageCatalog.TmpfsMount> tmpfsMounts, String dockerRuntime) {
    public static final String DEFAULT_RUNTIME = "minimal";
    public static final String SYSTEMD_RUNTIME = "systemd";
    public static final String SYSTEMD_V1_RUNTIME = "systemd-v1";
    public static final String IMAGE_RUNTIME = "image";

    public ResolvedAmiImage {
        volumeMounts = volumeMounts == null ? List.of() : List.copyOf(volumeMounts);
        tmpfsMounts = List.copyOf(tmpfsMounts);
        if (guestVmMemoryOverheadMib < 0) {
            throw new IllegalArgumentException("A guest VM memory overhead cannot be negative");
        }
        if (guestVmMemoryOverheadMib > 0 && !IMAGE_RUNTIME.equals(guestRuntime)) {
            throw new IllegalArgumentException("A guest VM image needs guestRuntime: image");
        }
    }

    public ResolvedAmiImage(String dockerImage, String guestRuntime, boolean cloudInit, String dockerPlatform,
                            List<Ec2ImageCatalog.VolumeMount> volumeMounts, int guestVmMemoryOverheadMib,
                            String swapDevice, int swapGib, List<Ec2ImageCatalog.TmpfsMount> tmpfsMounts) {
        this(dockerImage, guestRuntime, cloudInit, dockerPlatform, volumeMounts, guestVmMemoryOverheadMib, swapDevice,
                swapGib, tmpfsMounts, null);
    }

    public ResolvedAmiImage(String dockerImage, String guestRuntime, boolean cloudInit, String dockerPlatform,
                            List<Ec2ImageCatalog.VolumeMount> volumeMounts, int guestVmMemoryOverheadMib) {
        this(dockerImage, guestRuntime, cloudInit, dockerPlatform, volumeMounts, guestVmMemoryOverheadMib, null, 0,
                List.of());
    }

    public ResolvedAmiImage(String dockerImage, String guestRuntime, boolean cloudInit,
                            String dockerPlatform, List<Ec2ImageCatalog.VolumeMount> volumeMounts) {
        this(dockerImage, guestRuntime, cloudInit, dockerPlatform, volumeMounts, 0);
    }

    public ResolvedAmiImage(String dockerImage, String guestRuntime, boolean cloudInit, String dockerPlatform) {
        this(dockerImage, guestRuntime, cloudInit, dockerPlatform, List.of());
    }

    public static ResolvedAmiImage minimal(String dockerImage) {
        return new ResolvedAmiImage(dockerImage, DEFAULT_RUNTIME, false, null);
    }

    public boolean systemd() {
        return SYSTEMD_RUNTIME.equals(guestRuntime) || systemdV1();
    }

    public boolean systemdV1() {
        return SYSTEMD_V1_RUNTIME.equals(guestRuntime);
    }

    public boolean imageRuntime() {
        return IMAGE_RUNTIME.equals(guestRuntime);
    }

    /** Whether the container boots a full guest virtual machine, with its own kernel, init and kubelet. */
    public boolean guestVm() {
        return guestVmMemoryOverheadMib > 0;
    }

    /** The same image run from {@code launchImage}, a captured or locally resolved image of it. */
    public ResolvedAmiImage withDockerImage(String launchImage) {
        return new ResolvedAmiImage(launchImage, guestRuntime, cloudInit, dockerPlatform, volumeMounts,
                guestVmMemoryOverheadMib, swapDevice, swapGib, tmpfsMounts, dockerRuntime);
    }

    /** The same image with only {@code mounts} of its declared data-volume mounts. */
    public ResolvedAmiImage withVolumeMounts(List<Ec2ImageCatalog.VolumeMount> mounts) {
        return new ResolvedAmiImage(dockerImage, guestRuntime, cloudInit, dockerPlatform, mounts,
                guestVmMemoryOverheadMib, swapDevice, swapGib, tmpfsMounts, dockerRuntime);
    }

    /** The same image on an instance that has a volume of {@code gib} at its swap device, or none there with 0. */
    public ResolvedAmiImage withSwapGib(int gib) {
        return new ResolvedAmiImage(dockerImage, guestRuntime, cloudInit, dockerPlatform, volumeMounts,
                guestVmMemoryOverheadMib, swapDevice, gib, tmpfsMounts, dockerRuntime);
    }
}
