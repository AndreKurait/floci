package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * The registries of two Flocis on one Docker: one after the other with the same
 * {@code floci.services.ecr.registry-volume}, or at the same time under the same container name.
 */
@QuarkusTest
class EcrRegistryVolumeDockerIntegrationTest {

    private static final String REPOSITORY = "000000000000/us-east-1/kept/app";
    private static final String MANIFEST_TYPE = "application/vnd.docker.distribution.manifest.v2+json";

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

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for the ECR registry volume test");
    }

    @Test
    void theNextFlociFindsTheImagesOfAGivenVolumeAndTakesOverNoRepository() throws Exception {
        String volume = "floci-test-images-" + UUID.randomUUID();
        EmulatorConfig firstConfig = config(volume);
        EmulatorConfig nextConfig = config(volume);
        EcrRegistryManager first = manager(firstConfig);
        EcrRegistryManager next = manager(nextConfig);
        List<List<String>> takenOver = new ArrayList<>();
        next.setReconcileHook(takenOver::add);
        try {
            first.ensureStarted();
            String digest = push(first.httpClient());
            // In memory mode, which removes a volume of its own.
            first.shutdown();

            next.ensureStarted();

            assertEquals(List.of(List.of()), takenOver);
            assertEquals(digest, next.httpClient().getManifest(REPOSITORY, "v1", List.of(MANIFEST_TYPE)).digest());
        } finally {
            first.shutdown();
            next.shutdown();
            dockerClient.removeVolumeCmd(volume).exec();
        }
        for (EmulatorConfig config : List.of(firstConfig, nextConfig)) {
            assertTrue(lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "ecr-registry")).isEmpty(),
                    "the test leaves no registry behind");
        }
    }

    /** Both use one volume, which the first one, in memory mode, made and would remove with its last repository. */
    @Test
    void theImagesOfAFlociThatTookTheRegistryStayWhenTheOneThatMadeTheVolumeRemovesItsStorage() throws Exception {
        EmulatorConfig firstConfig = EcrRegistryTestConfig.memoryRegistry("ecrboth", 15900, 15999);
        Optional<String> namespace = firstConfig.docker().resourceNamespace();
        EmulatorConfig nextConfig = EcrRegistryTestConfig.memoryRegistry("ecrboth", 15900, 15999);
        when(nextConfig.docker().resourceNamespace()).thenReturn(namespace);
        when(nextConfig.storage().mode()).thenReturn("persistent");
        EcrRegistryManager first = manager(firstConfig);
        EcrRegistryManager next = manager(nextConfig);
        String volume = ContainerStorageHelper.dockerName(firstConfig, "ecr-registry-data");
        try {
            first.ensureStarted();
            next.ensureStarted();
            String digest = push(next.httpClient());

            first.pruneStorage();

            next.ensureStarted();
            assertEquals(digest, next.httpClient().getManifest(REPOSITORY, "v1", List.of(MANIFEST_TYPE)).digest());
        } finally {
            next.shutdown();
            first.shutdown();
            lifecycleManager.removeOwnedVolumeStrict(volume);
        }
        String registry = ContainerStorageHelper.dockerName(firstConfig, "ecr-registry");
        assertTrue(lifecycleManager.findByName(registry).isEmpty(), "the test leaves no registry behind");
    }

    /** The second Floci is on another port and names no resource namespace that would give it another container. */
    @Test
    void aFlociTakesPushesAndPullsAfterAnotherOneFoundItsRegistry() throws Exception {
        EmulatorConfig config = EcrRegistryTestConfig.memoryRegistry("ecrowner", 15900, 15999);
        when(config.port()).thenReturn(4566);
        Optional<String> namespace = config.docker().resourceNamespace();
        EmulatorConfig otherConfig = EcrRegistryTestConfig.memoryRegistry("ecrowner", 15900, 15999);
        when(otherConfig.port()).thenReturn(4567);
        when(otherConfig.docker().resourceNamespace()).thenReturn(namespace);
        EcrRegistryManager manager = manager(config);
        EcrRegistryManager other = manager(otherConfig);
        try {
            manager.ensureStarted();
            String digest = push(manager.httpClient());

            assertThrows(RuntimeException.class, other::ensureStarted);
            other.pruneStorage();
            other.shutdown();

            assertFalse(other.isStarted());
            assertEquals(digest, manager.httpClient().getManifest(REPOSITORY, "v1", List.of(MANIFEST_TYPE)).digest());
            assertEquals(digest, push(manager.httpClient()));
        } finally {
            manager.shutdown();
        }
        assertTrue(lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "ecr-registry")).isEmpty(),
                "the test leaves no registry behind");
    }

    /** An image of a configuration alone, under the tag {@code v1}. Returns its digest. */
    private static String push(RegistryHttpClient registry) throws Exception {
        byte[] imageConfig = "{\"architecture\":\"amd64\",\"os\":\"linux\"}".getBytes(StandardCharsets.UTF_8);
        String configDigest = "sha256:" + Digests.sha256Hex(imageConfig);
        registry.finishUpload(registry.patchUpload(registry.startUpload(REPOSITORY), imageConfig, 0), configDigest);
        return registry.putManifest(REPOSITORY, "v1", MANIFEST_TYPE, """
                {
                  "schemaVersion": 2,
                  "mediaType": "%s",
                  "config": {"mediaType": "application/vnd.docker.container.image.v1+json", "size": %d, "digest": "%s"},
                  "layers": []
                }""".formatted(MANIFEST_TYPE, imageConfig.length, configDigest));
    }

    private EcrRegistryManager manager(EmulatorConfig config) {
        return new EcrRegistryManager(containerBuilder, lifecycleManager, logStreamer, containerDetector,
                networkResolver, new PortAllocator(dockerClient), config, regionResolver, backendNetworks);
    }

    private static EmulatorConfig config(String volume) {
        EmulatorConfig config = EcrRegistryTestConfig.memoryRegistry("ecrvolume", 15900, 15999);
        when(config.services().ecr().registryVolume()).thenReturn(Optional.of(volume));
        return config;
    }
}
