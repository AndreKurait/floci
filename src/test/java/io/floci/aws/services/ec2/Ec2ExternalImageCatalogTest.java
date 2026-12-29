package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Ec2ExternalImageCatalogTest {
    @TempDir
    Path directory;

    @Test
    void externalCatalogSelectsLocalSystemdImageWithoutChangingBundledCatalog() throws Exception {
        Path catalog = directory.resolve("images.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-worker
                    aliases: [ami-worker-alias]
                    dockerImage: example/worker:1
                    name: local-worker
                    description: local worker
                    architecture: arm64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: systemd
                """);
        Ec2ImageCatalog external = new Ec2ImageCatalog(catalog);
        assertEquals("example/worker:1", external.findByIdOrAlias("ami-worker-alias").orElseThrow().dockerImage);
        assertEquals("systemd", external.findByIdOrAlias("ami-local-worker").orElseThrow().guestRuntime);
        assertEquals("example/base:1", external.defaultDockerImage());
        assertTrue(external.findByIdOrAlias("ami-amazonlinux2023").isEmpty());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-amazonlinux2023").isPresent());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-local-worker").isEmpty());
    }

    @Test
    void additiveCatalogRetainsPublicAmiSelectionAlongsideLocalRuntimeBindings() throws Exception {
        Ec2ImageCatalog catalog = extension("", "");
        Ec2ImageCatalog bundled = new Ec2ImageCatalog();
        AmiImageResolver resolver = new AmiImageResolver(catalog);

        assertEquals(bundled.defaultDockerImage(), catalog.defaultDockerImage());
        assertEquals(bundled.images().size() + 1, catalog.images().size());
        assertEquals(bundled.publicParameterNames(), catalog.publicParameterNames());
        for (String architecture : List.of("x86_64", "arm64")) {
            String parameter = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-" + architecture;
            Ec2ImageCatalog.CatalogImage image = catalog.findByPublicParameterName(parameter).orElseThrow();
            assertEquals(bundled.findByPublicParameterName(parameter).orElseThrow().imageId, image.imageId);
            assertEquals(architecture, image.architecture);
            assertEquals("arm64".equals(architecture) ? "linux/arm64" : "linux/amd64",
                    resolver.resolveImage(image.imageId).dockerPlatform());
            assertFalse(resolver.resolveImage(image.imageId).imageRuntime());
        }
        Ec2ImageCatalog.CatalogImage worker = catalog.findByRegistrationName("worker-release").orElseThrow();
        assertEquals("ami-local-worker", worker.imageId);
        assertEquals(new ResolvedAmiImage("example/worker:1", ResolvedAmiImage.IMAGE_RUNTIME, false, "linux/arm64"),
                resolver.resolveImage("ami-worker-alias"));
        assertTrue(bundled.findByIdOrAlias(worker.imageId).isEmpty());
    }

    @Test
    void additiveCatalogCanSetFallbackWithoutReplacingBundledImages() throws Exception {
        Ec2ImageCatalog catalog = extension("defaultDockerImage: example/fallback:1\n", "");
        AmiImageResolver resolver = new AmiImageResolver(catalog);

        assertEquals(ResolvedAmiImage.minimal("example/fallback:1"), resolver.resolveImage("ami-unknown"));
        assertEquals(new AmiImageResolver(new Ec2ImageCatalog()).resolveImage("ami-amazonlinux2023"),
                resolver.resolveImage("ami-amazonlinux2023"));
    }

    @Test
    void additiveCatalogWithNoEntriesRetainsTheBundledCatalog() throws Exception {
        Path file = directory.resolve("no-additions.yaml");
        Files.writeString(file, "includeDefaultImages: true\nimages: []\n");
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(file);
        Ec2ImageCatalog bundled = new Ec2ImageCatalog();

        assertEquals(bundled.defaultDockerImage(), catalog.defaultDockerImage());
        assertEquals(bundled.images().size(), catalog.images().size());
        assertEquals(bundled.publicParameterNames(), catalog.publicParameterNames());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "alias", "public-parameter"})
    void additiveCatalogRejectsAmbiguousBindingsToBundledImages(String collision) throws Exception {
        Ec2ImageCatalog.CatalogImage builtin =
                new Ec2ImageCatalog().findByIdOrAlias("ami-amazonlinux2023").orElseThrow();
        String field = switch (collision) {
            case "id" -> "imageId: " + builtin.imageId;
            case "alias" -> "aliases: [ami-amazonlinux2023]";
            default -> "publicParameterNames: [" + builtin.publicParameterNames().getFirst() + "]";
        };
        Ec2ImageCatalog catalog = extension("defaultDockerImage: example/fallback:1\n", field);

        IllegalStateException error = assertThrows(IllegalStateException.class, catalog::images);
        assertTrue(error.getMessage().contains("Duplicate EC2 image catalog"), error.getMessage());
    }

    @Test
    void additiveCatalogDoesNotSilentlyReplaceAnExplicitBlankFallback() throws Exception {
        Ec2ImageCatalog catalog = extension("defaultDockerImage: ' '\n", "");

        IllegalStateException error = assertThrows(IllegalStateException.class, catalog::images);
        assertTrue(error.getMessage().contains("defaultDockerImage"));
    }

    @Test
    void anImageNamesTheDeviceOfItsSwapVolume() throws Exception {
        ResolvedAmiImage image = new AmiImageResolver(extension("", "swapDevice: sdc")).resolveImage("ami-local-worker");
        assertEquals("/dev/sdc", image.swapDevice());
        assertEquals(0, image.swapGib());
        assertThrows(IllegalStateException.class, () -> extension("", "swapDevice: ../sdc").images());
    }

    @Test
    void anImageNamesItsFileSystemsInMemory() throws Exception {
        String mount = "tmpfsMounts: [{target: /var/cache/metrics, sizeMib: 64}]";
        assertEquals(List.of(new Ec2ImageCatalog.TmpfsMount("/var/cache/metrics", 64)),
                new AmiImageResolver(extension("", mount)).resolveImage("ami-local-worker").tmpfsMounts());
        for (String refused : List.of("tmpfsMounts: [{target: /var/cache/metrics}]",
                "tmpfsMounts: [{target: var/cache, sizeMib: 1}]", "tmpfsMounts: [{target: /, sizeMib: 1}]",
                "tmpfsMounts: [{target: /proc/x, sizeMib: 1}]", "tmpfsMounts: [{sizeMib: 1}]",
                "tmpfsMounts: [{target: /a, sizeMib: 1}, {target: /a/, sizeMib: 2}]",
                mount + "\n    volumeMounts: [{device: /dev/sdf, target: /var/cache/metrics, filesystem: ext4}]",
                mount + "\n    guestVmMemoryOverheadMib: 512")) {
            assertThrows(IllegalStateException.class, () -> extension("", refused).images(), refused);
        }
    }

    @Test
    void anImageNamesTheDockerRuntimeOfItsInstances() throws Exception {
        ResolvedAmiImage image =
                new AmiImageResolver(extension("", "dockerRuntime: own-clock")).resolveImage("ami-local-worker");
        assertEquals("own-clock", image.dockerRuntime());
        assertEquals("own-clock", image.withDockerImage("other:1").withVolumeMounts(List.of()).withSwapGib(1).dockerRuntime());
        assertNull(new AmiImageResolver(extension("", "")).resolveImage("ami-local-worker").dockerRuntime());
        assertThrows(IllegalStateException.class, () -> extension("", "dockerRuntime: ../runc").images());
    }

    private Ec2ImageCatalog extension(String settings, String field) throws Exception {
        Path file = directory.resolve("extension.yaml");
        String id = field.startsWith("imageId: ") ? field.substring("imageId: ".length()) : "ami-local-worker";
        String aliases = field.startsWith("aliases: ") ? field : "aliases: [ami-worker-alias]";
        String parameter = field.isEmpty() || field.startsWith("imageId: ") || field.startsWith("aliases: ")
                ? "" : "    " + field + "\n";
        Files.writeString(file, settings + """
                includeDefaultImages: true
                images:
                  - imageId: %s
                    %s
                    dockerImage: example/worker:1
                    name: local-worker
                    description: local worker
                    architecture: arm64
                    creationDate: '2026-10-08T00:00:00.000Z'
                    guestRuntime: image
                    registrationNames: [worker-release]
                """.formatted(id, aliases) + parameter);
        return new Ec2ImageCatalog(file);
    }

    @Test
    void i386CatalogImageLaunchesOnTheLinux386Platform() throws Exception {
        Path catalog = directory.resolve("i386.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-i386
                    dockerImage: i386/alpine:3
                    name: local-i386
                    description: local i386
                    architecture: i386
                    creationDate: 2025-11-05T00:00:00.000Z
                """);
        AmiImageResolver resolver = new AmiImageResolver(new Ec2ImageCatalog(catalog));
        assertEquals("linux/386", resolver.resolveImage("ami-local-i386").dockerPlatform());
    }

    // Catches: an image that boots systemd or runs a kubelet passing as one an unprivileged container can run.
    @Test
    void systemdAndKubeletImagesNeedAPrivilegedInstance() throws Exception {
        Path catalog = directory.resolve("privilege.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-systemd
                    aliases: [ami-systemd-alias]
                    dockerImage: example/systemd:1
                    name: systemd
                    description: systemd guest
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: systemd
                  - imageId: ami-kubelet
                    dockerImage: example/kubelet:1
                    name: kubelet
                    description: kubelet without systemd
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    kubeletRegistersNode: true
                  - imageId: ami-minimal
                    dockerImage: example/minimal:1
                    name: minimal
                    description: minimal guest
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    kubeletRegistersNode: false
                """);
        AmiImageResolver resolver = new AmiImageResolver(new Ec2ImageCatalog(catalog));

        assertTrue(resolver.needsPrivilegedInstance("ami-systemd"));
        assertTrue(resolver.needsPrivilegedInstance("ami-systemd-alias"));
        assertTrue(resolver.needsPrivilegedInstance("ami-kubelet"));
        assertFalse(resolver.needsPrivilegedInstance("ami-minimal"));
        // An unknown id launches the catalog's minimal default image.
        assertFalse(resolver.needsPrivilegedInstance("ami-0123456789abcdef0"));
        assertFalse(resolver.needsPrivilegedInstance(null));
    }

    @Test
    void kubeletRegistrationIsAnExplicitImageCapability() {
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(Path.of("src/test/resources/ec2/kubelet-image-catalog.yaml"));
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-worker").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-alias").orElseThrow().kubeletRegistersNode);
        assertNull(catalog.findByIdOrAlias("ami-systemd-guest").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.FALSE, catalog.findByIdOrAlias("ami-simulated-worker").orElseThrow().kubeletRegistersNode);
        assertTrue(new Ec2ImageCatalog().images().stream().noneMatch(image -> Boolean.TRUE.equals(image.kubeletRegistersNode)));
    }

    @Test
    void missingOrInvalidFileFailsInsteadOfSilentlyUsingBundledImages() throws Exception {
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(directory.resolve("missing.yaml")).images());
        Path invalid = directory.resolve("invalid.yaml");
        Files.writeString(invalid, "images: [not-valid");
        assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(invalid).images());
    }

    @Test
    void externalImageRuntimeSurvivesResolutionWithoutChangingDefaultRuntime() throws Exception {
        Path catalog = directory.resolve("image-runtime.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-worker
                    aliases: [ami-worker-alias]
                    dockerImage: example/worker:1
                    name: local-worker
                    description: local worker
                    architecture: arm64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: image
                    registrationNames: [worker-release, worker-next]
                """);
        Ec2ImageCatalog external = new Ec2ImageCatalog(catalog);
        AmiImageResolver resolver = new AmiImageResolver(external);

        ResolvedAmiImage image = resolver.resolveImage("ami-worker-alias");
        assertEquals("example/worker:1", image.dockerImage());
        assertEquals(ResolvedAmiImage.IMAGE_RUNTIME, image.guestRuntime());
        assertEquals("linux/arm64", image.dockerPlatform());
        assertTrue(image.imageRuntime());
        assertFalse(image.systemd());
        assertFalse(image.cloudInit());
        assertEquals("ami-local-worker", external.findByRegistrationName("worker-release").orElseThrow().imageId);
        assertEquals("ami-local-worker", external.findByRegistrationName("worker-next").orElseThrow().imageId);
        assertTrue(external.findByRegistrationName("Worker-release").isEmpty());
        assertTrue(external.findByRegistrationName("worker-release-extra").isEmpty());
        assertTrue(external.findByRegistrationName("local-worker").isEmpty());
        assertTrue(external.findByRegistrationName(null).isEmpty());
        assertTrue(external.findByRegistrationName(" ").isEmpty());

        ResolvedAmiImage fallback = resolver.resolveImage("ami-unknown");
        assertEquals("example/base:1", fallback.dockerImage());
        assertEquals(ResolvedAmiImage.DEFAULT_RUNTIME, fallback.guestRuntime());
        assertFalse(fallback.imageRuntime());
    }

    @Test
    void ambiguousRegistrationNamesFailCatalogAdmission() {
        Ec2ImageCatalog.Catalog catalog = new Ec2ImageCatalog.Catalog();
        catalog.defaultDockerImage = "example/base:1";
        catalog.images = List.of(registrationImage("ami-one", List.of("same-name")),
                registrationImage("ami-two", List.of("same-name")));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(catalog));
        assertTrue(error.getMessage().contains("Duplicate EC2 image catalog registration name"));
    }

    @Test
    void blankRegistrationNamesFailCatalogAdmission() {
        for (String name : Arrays.asList("", "  ", null)) {
            Ec2ImageCatalog.Catalog catalog = new Ec2ImageCatalog.Catalog();
            catalog.defaultDockerImage = "example/base:1";
            catalog.images = List.of(registrationImage("ami-one", Collections.singletonList(name)));

            IllegalStateException error = assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(catalog));
            assertTrue(error.getMessage().contains("registrationNames"));
        }
    }

    @Test
    void absentRegistrationNamesDoNotInferABindingFromTheImageName() {
        Ec2ImageCatalog.Catalog catalog = new Ec2ImageCatalog.Catalog();
        catalog.defaultDockerImage = "example/base:1";
        catalog.images = List.of(registrationImage("ami-one", null));

        assertTrue(new Ec2ImageCatalog(catalog).findByRegistrationName("local-worker").isEmpty());
    }

    private static Ec2ImageCatalog.CatalogImage registrationImage(String id, List<String> names) {
        Ec2ImageCatalog.CatalogImage image = new Ec2ImageCatalog.CatalogImage();
        image.imageId = id;
        image.dockerImage = "example/worker:1";
        image.name = "local-worker";
        image.description = "local worker";
        image.architecture = "arm64";
        image.creationDate = "2025-11-05T00:00:00.000Z";
        image.registrationNames = names;
        return image;
    }

    @Test
    void overlayReplacesKnownEntriesAndAppendsNewOnes() throws Exception {
        Path base = directory.resolve("base.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-built
                    aliases: [ami-built-alias]
                    dockerImage: example/built:1
                    name: built
                    description: built image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                  - imageId: ami-untouched
                    dockerImage: example/untouched:1
                    name: untouched
                    description: untouched image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path overlay = directory.resolve("overlay.yaml");
        Files.writeString(overlay, """
                images:
                  - imageId: ami-built
                    dockerImage: example/local:2
                    name: locally-built
                    description: local rebuild
                    architecture: arm64
                    creationDate: '2026-01-01T00:00:00.000Z'
                  - imageId: ami-added
                    dockerImage: example/added:1
                    name: added
                    description: added image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);

        Ec2ImageCatalog catalog = new Ec2ImageCatalog(base, overlay);

        assertEquals(List.of("ami-built", "ami-untouched", "ami-added"),
                catalog.images().stream().map(image -> image.imageId).toList());
        Ec2ImageCatalog.CatalogImage rebuilt = catalog.findByIdOrAlias("ami-built").orElseThrow();
        assertEquals("example/local:2", rebuilt.dockerImage);
        assertEquals("locally-built", rebuilt.name);
        assertEquals("arm64", rebuilt.architecture);
        assertTrue(catalog.findByIdOrAlias("ami-built-alias").isEmpty(), "a replaced entry loses the base aliases");
        assertEquals("example/added:1", catalog.findByIdOrAlias("ami-added").orElseThrow().dockerImage);
        assertEquals("example/untouched:1", catalog.findByIdOrAlias("ami-untouched").orElseThrow().dockerImage);
        assertEquals("example/base:1", catalog.defaultDockerImage(), "an overlay without a default keeps the base one");
    }

    @Test
    void overlayAddsOneImageToTheBundledCatalogWithoutRecopyingIt() throws Exception {
        Path overlay = directory.resolve("one-image.yaml");
        Files.writeString(overlay, """
                defaultDockerImage: example/default:2
                images:
                  - imageId: ami-mine
                    dockerImage: example/mine:1
                    name: mine
                    description: my image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);

        Ec2ImageCatalog catalog = new Ec2ImageCatalog(null, overlay);

        assertEquals("example/mine:1", catalog.findByIdOrAlias("ami-mine").orElseThrow().dockerImage);
        assertTrue(catalog.findByIdOrAlias("ami-amazonlinux2023").isPresent(), "the bundled entries stay");
        assertEquals("example/default:2", catalog.defaultDockerImage());
    }

    @Test
    void overlayThatCollidesWithTheCatalogItOverlaysFailsOnFirstUse() throws Exception {
        Path base = directory.resolve("colliding-base.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-built
                    aliases: [ami-shared]
                    dockerImage: example/built:1
                    name: built
                    description: built image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path colliding = directory.resolve("colliding.yaml");
        Files.writeString(colliding, """
                images:
                  - imageId: ami-shared
                    dockerImage: example/other:1
                    name: other
                    description: other image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);
        Path incomplete = directory.resolve("incomplete.yaml");
        Files.writeString(incomplete, """
                images:
                  - imageId: ami-without-a-docker-image
                    name: incomplete
                    description: incomplete image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);

        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(base, colliding).images());
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(base, incomplete).images());

        Path defaultOnly = directory.resolve("default-only.yaml");
        Files.writeString(defaultOnly, "defaultDockerImage: example/default:9\n");
        assertEquals("example/default:9", new Ec2ImageCatalog(base, defaultOnly).defaultDockerImage());
        assertEquals(1, new Ec2ImageCatalog(base, defaultOnly).images().size());
    }

    @Test
    void idRepeatedWithinOneFileFailsInsteadOfLettingTheMergeChoose() throws Exception {
        Path duplicatedBase = directory.resolve("repeated-base.yaml");
        Files.writeString(duplicatedBase, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-twice
                    dockerImage: example/first:1
                    name: first
                    description: first image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                  - imageId: ami-twice
                    dockerImage: example/second:1
                    name: second
                    description: second image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path cleanBase = directory.resolve("clean-base.yaml");
        Files.writeString(cleanBase, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-clean
                    dockerImage: example/clean:1
                    name: clean
                    description: clean image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path duplicatedOverlay = directory.resolve("repeated-overlay.yaml");
        Files.writeString(duplicatedOverlay, """
                images:
                  - imageId: ami-added
                    dockerImage: example/first-added:1
                    name: first-added
                    description: first added image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                  - imageId: ami-added
                    dockerImage: example/second-added:1
                    name: second-added
                    description: second added image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);
        Path defaultOnly = directory.resolve("default-only-over-overlay.yaml");
        Files.writeString(defaultOnly, "defaultDockerImage: example/default:9\n");

        IllegalStateException baseError = assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(duplicatedBase, defaultOnly).images());
        assertTrue(baseError.getMessage().contains("ami-twice"), baseError.getMessage());
        IllegalStateException overlayError = assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(cleanBase, duplicatedOverlay).images());
        assertTrue(overlayError.getMessage().contains("ami-added"), overlayError.getMessage());
        assertTrue(assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(duplicatedBase).images()).getMessage().contains("ami-twice"));
    }

    @Test
    void overlayRetainsDefaultImagesIncludedByTheBaseCatalog() throws Exception {
        Path base = directory.resolve("include-defaults.yaml");
        Files.writeString(base, "includeDefaultImages: true\nimages: []\n");
        Path overlay = directory.resolve("default-image-overlay.yaml");
        Files.writeString(overlay, "defaultDockerImage: example/overlay:1\n");
        Ec2ImageCatalog bundled = new Ec2ImageCatalog();
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(base, overlay);
        assertEquals(bundled.images().size(), catalog.images().size());
        assertEquals(bundled.publicParameterNames(), catalog.publicParameterNames());
        assertEquals("example/overlay:1", catalog.defaultDockerImage());
        assertTrue(catalog.findByIdOrAlias("ami-amazonlinux2023").isPresent());
    }
}
