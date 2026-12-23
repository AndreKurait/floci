package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A container goes with the anonymous volumes that the VOLUME lines of its image gave it, whichever way Floci removes it. */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class ContainerVolumeRemovalDockerIntegrationTest {

    @Inject
    DockerClient docker;
    @Inject
    ContainerLifecycleManager lifecycle;
    @TempDir
    Path directory;

    private final String marker = "floci-volume-line-" + UUID.randomUUID();
    private String image;

    @BeforeEach
    void buildAnImageWithAVolumeLine() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required to see which volumes stay");
        Path context = Files.createDirectory(directory.resolve("context"));
        Files.writeString(context.resolve("Dockerfile"), "FROM " + TestImages.BUSYBOX + "\nRUN mkdir /data && touch /data/" + marker
                + "\nVOLUME /data\nCMD [\"sleep\", \"300\"]\n");
        image = marker + ":test";
        try (BuildImageResultCallback build = docker.buildImageCmd(context.toFile()).withTags(Set.of(image))
                .exec(new BuildImageResultCallback())) {
            build.awaitImageId(120, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void removeTheImage() {
        if (image != null) {
            docker.removeImageCmd(image).withForce(true).exec();
        }
    }

    @Test
    void everyRemovalTakesTheAnonymousVolumeAlong() throws Exception {
        String kept = started();
        String volume = docker.inspectContainerCmd(kept).exec().getMounts().getFirst().getName();
        docker.removeContainerCmd(kept).withForce(true).exec();
        assertEquals(1, volumesLeft(), "Docker itself keeps the volume, and the test sees it");
        docker.removeVolumeCmd(volume).exec();

        Map<String, Consumer<String>> removals = new LinkedHashMap<>();
        removals.put("stopAndRemove", container -> lifecycle.stopAndRemove(container, null, 0));
        removals.put("stopAndRemoveStrict", container -> lifecycle.stopAndRemoveStrict(container, null, 0));
        removals.put("stopAndConfirmRemoved", container -> lifecycle.stopAndConfirmRemoved(container, null, 0, true));
        removals.put("removeIfExists", lifecycle::removeIfExists);
        removals.put("removeIfExistsStrict", lifecycle::removeIfExistsStrict);
        removals.put("removeWithVolumes", container -> ContainerLifecycleManager.removeWithVolumes(docker, container));
        for (Map.Entry<String, Consumer<String>> removal : removals.entrySet()) {
            removal.getValue().accept(started());
            assertEquals(0, volumesLeft(), "volumes left by " + removal.getKey());
        }
        lifecycle.ensureBindDirectory(Files.createDirectory(directory.resolve("bind")).toString(), image, "/data");
        assertEquals(0, volumesLeft(), "volumes left by the helper that prepares a directory");
    }

    private String started() {
        String container = docker.createContainerCmd(image).exec().getId();
        docker.startContainerCmd(container).exec();
        return container;
    }

    /** How many of the daemon's volumes hold the image's file: Docker copies it into each volume of the image's VOLUME line. */
    private int volumesLeft() {
        Bind volumes = new Bind(docker.infoCmd().exec().getDockerRootDir() + "/volumes", new Volume("/volumes"), AccessMode.ro);
        String search = docker.createContainerCmd(TestImages.BUSYBOX)
                .withHostConfig(HostConfig.newHostConfig().withBinds(volumes).withNetworkMode("none"))
                .withCmd("sh", "-c", "set -- /volumes/*/_data/" + marker + "; if [ -e \"$1\" ]; then exit $#; fi")
                .exec().getId();
        try {
            docker.startContainerCmd(search).exec();
            return docker.waitContainerCmd(search).exec(new WaitContainerResultCallback()).awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            docker.removeContainerCmd(search).withForce(true).exec();
        }
    }
}
