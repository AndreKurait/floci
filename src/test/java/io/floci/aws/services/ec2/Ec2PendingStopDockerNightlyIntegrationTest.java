package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A stop or termination asked for while an instance is still pending wins over its launch, with real containers. */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class Ec2PendingStopDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    Ec2Service ec2Service;
    @Inject
    DockerClient dockerClient;
    @InjectMock
    AmiImageResolver images;

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available for EC2 stop tests");
    }

    // The guest counts its boots, and UserData notes the count it finds: "2" alone means that UserData ran once, at the
    // start after the stop.
    @Test
    void anInstanceStoppedWhilePendingStopsAndRunsItsUserDataAtItsNextStart(@TempDir Path directory) throws Exception {
        String image = buildGuest(directory);
        try {
            Instance instance = launch();
            List<String> ids = List.of(instance.getInstanceId());
            try {
                Map<String, String> stopping = ec2Service.stopInstances(REGION, ids).getFirst();
                assertEquals("pending", stopping.get("previousState"), "the stop has to come before the launch ends");
                assertEquals("stopping", stopping.get("currentState"));

                Set<String> seen = new TreeSet<>();
                await().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50)).atMost(Duration.ofMinutes(2))
                        .until(() -> {
                            String state = described(ids).getState().getName();
                            seen.add(state);
                            return !"stopping".equals(state);
                        });
                assertEquals(Set.of("stopping", "stopped"), seen);
                assertNull(described(ids).getPublicIpAddress());
                assertNotEquals(Boolean.TRUE, dockerClient.inspectContainerCmd(instance.getDockerContainerId()).exec()
                        .getState().getRunning(), "the guest of a stopped instance runs");

                ec2Service.startInstances(REGION, ids);
                await().atMost(Duration.ofMinutes(1))
                        .until(() -> "running".equals(described(ids).getState().getName()));
                await().pollInterval(Duration.ofSeconds(1)).atMost(Duration.ofMinutes(3)).untilAsserted(() -> {
                    ContainerExec.Result ran = ContainerExec.runMerged(dockerClient, instance.getDockerContainerId(),
                            new String[] {"cat", "/root/user-data"}, 10);
                    assertEquals("2", ran.stdout().strip(), ran.summary());
                });
            } finally {
                ec2Service.terminateInstances(REGION, ids);
                await().atMost(Duration.ofMinutes(1)).until(() -> "terminated".equals(instance.getState().getName()));
            }
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    @Test
    void anInstanceTerminatedWhilePendingLeavesNoContainer(@TempDir Path directory) throws Exception {
        String image = buildGuest(directory);
        try {
            Instance instance = launch();
            List<String> ids = List.of(instance.getInstanceId());

            assertEquals("pending", ec2Service.terminateInstances(REGION, ids).getFirst().get("previousState"),
                    "the termination has to come before the launch ends");

            // Its network helper has the instance's ID in its name, too. The launch may still be at work when the
            // instance is terminated, so both have to stay away for longer than a launch takes.
            await().during(Duration.ofSeconds(10)).atMost(Duration.ofMinutes(2)).until(() ->
                    "terminated".equals(described(ids).getState().getName()) && dockerClient.listContainersCmd()
                            .withShowAll(true).withNameFilter(ids).exec().isEmpty());
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    /** Builds a guest that counts its boots and has every launch use it. */
    private String buildGuest(Path directory) throws IOException {
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-c", "trap 'exit 0' TERM; echo boot >> /root/boots; while :; do sleep 1; done"]
                """.formatted(TestImages.PYTHON_ALPINE));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage(anyString()))
                .thenReturn(new ResolvedAmiImage(image, ResolvedAmiImage.IMAGE_RUNTIME, false, null));
        return image;
    }

    private Instance launch() {
        return ec2Service.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1, null, List.of(), null, null, List.of(),
                "#!/bin/sh\nwc -l < /root/boots >> /root/user-data\n", null).getInstances().getFirst();
    }

    private Instance described(List<String> ids) {
        return ec2Service.describeInstances(REGION, ids, Map.of()).getFirst().getInstances().getFirst();
    }
}
