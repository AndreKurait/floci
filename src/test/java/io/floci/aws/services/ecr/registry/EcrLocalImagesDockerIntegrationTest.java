package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.ecr.registry.RegistryHttpClient.RegistryErrorException;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

/** A registry with {@code floci.services.ecr.accept-local-images}: the manifest of an image that Docker has is enough. */
@QuarkusTest
class EcrLocalImagesDockerIntegrationTest {

    private static final String REPOSITORY = "000000000000/us-east-1/local/app";
    private static final String OTHER_REPOSITORY = "000000000000/us-east-1/local/other";
    private static final String MANIFEST_TYPE = "application/vnd.docker.distribution.manifest.v2+json";
    private static final byte[] LAYER = "a layer".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PUSHED_LAYER = "a layer that somebody pushes, too".getBytes(StandardCharsets.UTF_8);

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    ContainerLogStreamer logStreamer;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    CurrentContainerNetworkResolver networkResolver;

    @Inject
    RegionResolver regionResolver;

    @Test
    void theManifestOfAnImageThatDockerHasNeedsNoLayers() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for the ECR registry test");
        EmulatorConfig config = EcrRegistryTestConfig.memoryRegistry("ecrlocal", 15900, 15999);
        when(config.services().ecr().acceptLocalImages()).thenReturn(true);
        EcrRegistryManager manager = new EcrRegistryManager(containerBuilder, lifecycleManager, logStreamer,
                containerDetector, networkResolver, new PortAllocator(dockerClient), config, regionResolver,
                backendNetworks);
        try {
            manager.ensureStarted();
            RegistryHttpClient registry = manager.httpClient();
            // The registry runs from it, so the daemon has it.
            String image = dockerClient.inspectImageCmd(TestImages.REGISTRY).exec().getId();
            String manifest = manifest(image, LAYER, PUSHED_LAYER);
            String digest = "sha256:" + Digests.sha256Hex(manifest.getBytes(StandardCharsets.UTF_8));

            assertEquals(digest, registry.putManifest(REPOSITORY, "v1", MANIFEST_TYPE, manifest));

            assertEquals(manifest, registry.getManifest(REPOSITORY, "v1", List.of(MANIFEST_TYPE)).body());
            for (String blob : List.of(image, digest(LAYER), digest(PUSHED_LAYER))) {
                assertNull(registry.headBlob(REPOSITORY, blob), "the repository does not say that it has " + blob);
            }

            // Whoever pushes one of the layers has it there, and nobody else gets to it by naming it in a manifest.
            registry.finishUpload(registry.patchUpload(registry.startUpload(OTHER_REPOSITORY), PUSHED_LAYER, 0),
                    digest(PUSHED_LAYER));
            assertEquals(digest, registry.putManifest(OTHER_REPOSITORY, digest, MANIFEST_TYPE, manifest));
            String newer = manifest(image, PUSHED_LAYER);
            String newerDigest = digest(newer.getBytes(StandardCharsets.UTF_8));
            assertEquals(newerDigest, registry.putManifest(REPOSITORY, "v1", MANIFEST_TYPE, newer), "the tag moves");

            manager.runGarbageCollect(60);

            assertEquals(newer, registry.getManifest(REPOSITORY, "v1", List.of(MANIFEST_TYPE)).body());
            for (String repository : List.of(REPOSITORY, OTHER_REPOSITORY)) {
                assertEquals(manifest, registry.getManifest(repository, digest, List.of(MANIFEST_TYPE)).body());
                assertNull(registry.headBlob(repository, digest(LAYER)));
            }
            assertEquals(Set.of(digest, newerDigest), manager.heldManifestDigests(REPOSITORY));
            assertNull(registry.headBlob(REPOSITORY, digest(PUSHED_LAYER)), "a layer of the other repository");
            assertEquals(PUSHED_LAYER.length, registry.headBlob(OTHER_REPOSITORY, digest(PUSHED_LAYER)),
                    "a layer that somebody pushed stays");

            RegistryErrorException refused = assertThrows(RegistryErrorException.class, () -> registry.putManifest(
                    REPOSITORY, "v2", MANIFEST_TYPE, manifest(digest(LAYER), PUSHED_LAYER)),
                    "Docker has no image with this configuration");
            assertEquals("MANIFEST_BLOB_UNKNOWN", refused.code());
        } finally {
            manager.shutdown();
        }
    }

    private static String manifest(String configuration, byte[]... layers) {
        return """
                {
                  "schemaVersion": 2,
                  "mediaType": "%s",
                  "config": {"mediaType": "application/vnd.docker.container.image.v1+json", "size": 7, "digest": "%s"},
                  "layers": [%s]
                }""".formatted(MANIFEST_TYPE, configuration, Stream.of(layers).map(layer -> """
                {"mediaType": "application/vnd.docker.image.rootfs.diff.tar.gzip", "size": %d, "digest": "%s"}"""
                .formatted(layer.length, digest(layer))).collect(Collectors.joining(", ")));
    }

    private static String digest(byte[] blob) {
        return "sha256:" + Digests.sha256Hex(blob);
    }
}
