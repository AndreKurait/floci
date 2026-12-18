package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A catalog image whose container boots a full guest VM, which keeps its own kernel and so needs no privilege. */
class Ec2GuestVmImageTest {

    @Test
    void aGuestVmImageResolvesWithItsOverheadAndNeedsNoPrivilegedInstance(@TempDir Path directory) throws Exception {
        Ec2ImageCatalog catalog = catalog(directory, "image", "768", "");
        AmiImageResolver resolver = new AmiImageResolver(catalog);

        ResolvedAmiImage resolved = resolver.resolveImage("ami-guest-vm");

        assertTrue(resolved.guestVm());
        assertTrue(resolved.imageRuntime());
        assertTrue(resolved.cloudInit());
        assertEquals(768, resolved.guestVmMemoryOverheadMib());
        assertEquals("linux/amd64", resolved.dockerPlatform());
        assertFalse(resolver.needsPrivilegedInstance("ami-guest-vm"));
        // The same kubelet image run in a container still needs one.
        assertTrue(resolver.needsPrivilegedInstance("ami-container-kubelet"));
    }

    @Test
    void aCapturedOrResolvedGuestVmImageKeepsItsOverhead() {
        ResolvedAmiImage image = new ResolvedAmiImage("example/guest-vm:1", ResolvedAmiImage.IMAGE_RUNTIME, true,
                "linux/amd64", List.of(), 512);

        ResolvedAmiImage captured = image.withDockerImage("sha256:captured");

        assertEquals("sha256:captured", captured.dockerImage());
        assertEquals(512, captured.guestVmMemoryOverheadMib());
        assertEquals(512, captured.withVolumeMounts(List.of()).guestVmMemoryOverheadMib());
        assertFalse(ResolvedAmiImage.minimal("ubuntu:24.04").guestVm());
        assertEquals(new ResolvedAmiImage("a", "image", false, null, List.of()),
                new ResolvedAmiImage("a", "image", false, null, List.of(), 0));
    }

    @Test
    void aGuestVmImageRecordNeedsTheImagesOwnStartupContract() {
        assertThrows(IllegalArgumentException.class, () -> new ResolvedAmiImage("example/guest-vm:1",
                ResolvedAmiImage.SYSTEMD_RUNTIME, true, null, List.of(), 512));
        assertThrows(IllegalArgumentException.class, () -> new ResolvedAmiImage("example/guest-vm:1",
                ResolvedAmiImage.IMAGE_RUNTIME, true, null, List.of(), -1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"systemd", "minimal"})
    void aGuestVmCatalogEntryNeedsTheImageRuntime(String runtime, @TempDir Path directory) throws Exception {
        Ec2ImageCatalog catalog = catalog(directory, runtime, "768", "");
        assertThrows(IllegalStateException.class, catalog::images);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "8193"})
    void aGuestVmCatalogEntryNeedsABoundedOverhead(String overhead, @TempDir Path directory) throws Exception {
        Ec2ImageCatalog catalog = catalog(directory, "image", overhead, "");
        assertThrows(IllegalStateException.class, catalog::images);
    }

    @Test
    void aGuestVmCatalogEntryTakesNoContainerVolumeMount(@TempDir Path directory) throws Exception {
        Ec2ImageCatalog catalog = catalog(directory, "image", "768", """
                    volumeMounts:
                      - {device: sdf, target: /data, filesystem: ext4}
                """);
        assertThrows(IllegalStateException.class, catalog::images);
    }

    @Test
    void onlyAGuestVmImageServesClusterDnsOnItsNode(@TempDir Path directory) throws Exception {
        Ec2ImageCatalog guestVm = catalog(directory, "image", "768", """
                    nodeLocalClusterDns: true
                """);
        assertTrue(guestVm.images().stream().filter(image -> "ami-guest-vm".equals(image.imageId))
                .allMatch(image -> Boolean.TRUE.equals(image.nodeLocalClusterDns)));

        Path file = directory.resolve("container.yaml");
        Files.writeString(file, """
                defaultDockerImage: debian:bookworm-slim
                images:
                  - imageId: ami-container-kubelet
                    dockerImage: example/kubelet-worker:1
                    name: container-kubelet
                    description: Container whose kubelet registers its node
                    creationDate: '2026-12-16T00:00:00.000Z'
                    architecture: x86_64
                    guestRuntime: image
                    kubeletRegistersNode: true
                    nodeLocalClusterDns: true
                """);
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                new Ec2ImageCatalog(file)::images);
        assertTrue(refused.getMessage().contains("nodeLocalClusterDns"), refused.getMessage());
    }

    private static Ec2ImageCatalog catalog(Path directory, String runtime, String overhead, String extra)
            throws Exception {
        Path file = directory.resolve("catalog.yaml");
        Files.writeString(file, """
                defaultDockerImage: debian:bookworm-slim
                images:
                  - imageId: ami-guest-vm
                    dockerImage: example/guest-vm:1
                    name: guest-vm
                    description: Guest VM whose kubelet registers its node
                    creationDate: '2026-12-16T00:00:00.000Z'
                    architecture: x86_64
                    guestRuntime: %s
                    cloudInit: true
                    kubeletRegistersNode: true
                    guestVmMemoryOverheadMib: %s
                %s
                  - imageId: ami-container-kubelet
                    dockerImage: example/kubelet-worker:1
                    name: container-kubelet
                    description: Container whose kubelet registers its node
                    creationDate: '2026-12-16T00:00:00.000Z'
                    architecture: x86_64
                    guestRuntime: image
                    kubeletRegistersNode: true
                """.formatted(runtime, overhead, extra));
        return new Ec2ImageCatalog(file);
    }
}
