package io.floci.aws.services.ec2;

import java.util.List;

/**
 * The container image an AMI runs and how it boots. {@code guestVmMemoryOverheadMib} is above zero only for an image
 * whose container boots a full guest virtual machine under its own startup contract ({@code guestRuntime: image}): the
 * MiB its emulator needs beside the guest's memory, which is the instance type's.
 */
public record ResolvedAmiImage(String dockerImage, String guestRuntime, boolean cloudInit,
                               String dockerPlatform, List<Ec2ImageCatalog.VolumeMount> volumeMounts,
                               int guestVmMemoryOverheadMib) {
    public static final String DEFAULT_RUNTIME = "minimal";
    public static final String SYSTEMD_RUNTIME = "systemd";
    public static final String SYSTEMD_V1_RUNTIME = "systemd-v1";
    public static final String IMAGE_RUNTIME = "image";

    public ResolvedAmiImage {
        volumeMounts = volumeMounts == null ? List.of() : List.copyOf(volumeMounts);
        if (guestVmMemoryOverheadMib < 0) {
            throw new IllegalArgumentException("A guest VM memory overhead cannot be negative");
        }
        if (guestVmMemoryOverheadMib > 0 && !IMAGE_RUNTIME.equals(guestRuntime)) {
            throw new IllegalArgumentException("A guest VM image needs guestRuntime: image");
        }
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
                guestVmMemoryOverheadMib);
    }

    /** The same image with only {@code mounts} of its declared data-volume mounts. */
    public ResolvedAmiImage withVolumeMounts(List<Ec2ImageCatalog.VolumeMount> mounts) {
        return new ResolvedAmiImage(dockerImage, guestRuntime, cloudInit, dockerPlatform, mounts,
                guestVmMemoryOverheadMib);
    }
}
