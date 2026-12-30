package io.floci.aws.services.autoscaling;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.ResolvedAmiImage;
import io.floci.aws.testing.TestAccounts;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.regions.Region;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.services.autoscaling.AutoScalingEventSdkFixture.TERMINATE;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(AutoScalingExitedGuestDockerIntegrationTest.Profile.class)
@Timeout(420)
class AutoScalingNativeEventSdkTest {
    private static final String AMI = "ami-0123456789abcdef0";

    @Inject
    DockerClient docker;

    @Inject
    ImageCacheService imageCache;

    @InjectMock
    AmiImageResolver images;

    @Test
    void nativeTerminationEventRequiresObservedContainerAbsence(@TempDir Path directory) throws IOException {
        imageCache.ensureImageExists(TestImages.DEBIAN);
        // The label makes the image this test's own, so its containers are found by it.
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                LABEL floci.test.owner="asg-event-%s"
                ENTRYPOINT ["sh", "-c", "trap 'exit 0' TERM; sleep 2147483647 & wait"]
                """.formatted(TestImages.DEBIAN, UUID.randomUUID()));
        String image = docker.inspectImageCmd(docker.buildImageCmd(directory.toFile()).withPull(false)
                .start().awaitImageId()).exec().getId();
        when(images.resolveImage(AMI)).thenReturn(new ResolvedAmiImage(image, "image", false, null));
        AtomicBoolean absenceObserved = new AtomicBoolean();
        try (AutoScalingEventSdkFixture owned = new AutoScalingEventSdkFixture(TestAccounts.randomId(),
                Region.US_EAST_1)) {
            owned.create(AMI);
            owned.onEvent = event -> {
                if (TERMINATE.equals(event.path("detail-type").asText())) {
                    assertTrue(containers(image).isEmpty(),
                            "Success event arrived while the owned native container existed");
                    absenceObserved.set(true);
                }
            };
            String instance = owned.launchOne();
            assertEquals("running", owned.state(instance));
            // An instance is in service before its guest has started.
            List<Container> running = await().atMost(Duration.ofSeconds(30)).until(() -> containers(image),
                    all -> !all.isEmpty() && "running".equals(all.getFirst().getState()));
            assertEquals(1, running.size());
            InspectContainerResponse inspected = docker.inspectContainerCmd(running.getFirst().getId()).exec();
            assertEquals(image, inspected.getImageId());
            assertEquals(false, inspected.getHostConfig().getPrivileged());

            owned.desired(0);
            owned.ready(0);
            owned.receive(TERMINATE, Set.of(instance));

            assertTrue(absenceObserved.get());
            assertEquals("terminated", owned.state(instance));
            assertTrue(containers(image).isEmpty());
        } finally {
            docker.removeImageCmd(image).exec();
        }
    }

    private List<Container> containers(String image) {
        return docker.listContainersCmd().withShowAll(true).withAncestorFilter(List.of(image)).exec();
    }
}
