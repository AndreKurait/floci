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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A guest that ends its container as a reboot does, with exit code 129, is started again in the same container. */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class Ec2GuestRebootDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    Ec2Service ec2Service;
    @Inject
    DockerClient dockerClient;
    @InjectMock
    AmiImageResolver images;

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available for EC2 guest reboot tests");
    }

    // The guest counts its boots, and UserData notes the count it finds: it has to stay "1" after a further boot. Every
    // boot between the first and the last ends at once, so the next reboot comes while Floci still finishes this one.
    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void anInstanceWhoseGuestRebootsKeepsRunningInItsContainer(int boots, @TempDir Path directory) throws Exception {
        onInstance(directory, boots, instance -> rebootFromWithin(instance, boots));
    }

    // The new guest is another container, whose ends have to be seen as the launched one's were. Floci stops the old
    // one, which would terminate the instance if it were taken for a shutdown from within.
    @Test
    void theGuestOfAReplacedRootVolumeRebootsAndShutsDownFromWithin(@TempDir Path directory) throws Exception {
        onInstance(directory, 2, instance -> {
            List<String> ids = List.of(instance.getInstanceId());
            ec2Service.modifyInstanceAttribute(REGION, instance.getInstanceId(), "instanceInitiatedShutdownBehavior",
                    "terminate");
            String launched = instance.getDockerContainerId();
            String task = ec2Service.createReplaceRootVolumeTask(REGION, instance.getInstanceId(), null, null, false,
                    null, List.of(), false).getReplaceRootVolumeTaskId();
            await().atMost(Duration.ofMinutes(3)).untilAsserted(() -> assertEquals("succeeded",
                    ec2Service.describeReplaceRootVolumeTasks(REGION, List.of(task), null, null, null).items()
                            .getFirst().getTaskState()));
            String container = instance.getDockerContainerId();
            assertNotEquals(launched, container);
            assertEquals("running", described(ids).getState().getName());

            rebootFromWithin(instance, 2);

            ec2Service.modifyInstanceAttribute(REGION, instance.getInstanceId(), "instanceInitiatedShutdownBehavior",
                    "stop");
            dockerClient.killContainerCmd(container).withSignal("TERM").exec();
            await().atMost(Duration.ofMinutes(1))
                    .untilAsserted(() -> assertEquals("stopped", described(ids).getState().getName()));
            assertEquals("Client.InstanceInitiatedShutdown", described(ids).getStateReasonCode());
        });
    }

    private void onInstance(Path directory, int boots, Consumer<Instance> test) throws Exception {
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-c", "trap 'exit 129' HUP; trap 'exit 0' TERM; echo boot >> /root/boots; \
                n=$(wc -l < /root/boots); [ $n -eq 1 ] || [ $n -ge %d ] || exit 129; while :; do sleep 1; done"]
                """.formatted(TestImages.PYTHON_ALPINE, boots));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage(anyString()))
                .thenReturn(new ResolvedAmiImage(image, ResolvedAmiImage.IMAGE_RUNTIME, false, null));
        try {
            Instance instance = ec2Service.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1, null, List.of(),
                    null, null, List.of(), "#!/bin/sh\nwc -l < /root/boots >> /root/user-data\n", null)
                    .getInstances().getFirst();
            try {
                ec2Service.awaitContainerLaunch(instance);
                test.accept(instance);
            } finally {
                ec2Service.terminateInstances(REGION, List.of(instance.getInstanceId()));
                await().atMost(Duration.ofMinutes(1)).until(() -> "terminated".equals(instance.getState().getName()));
            }
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    private void rebootFromWithin(Instance instance, int boots) {
        List<String> ids = List.of(instance.getInstanceId());
        String container = instance.getDockerContainerId();
        String privateAddress = instance.getPrivateIpAddress();
        await().pollInterval(Duration.ofSeconds(1)).atMost(Duration.ofMinutes(3))
                .untilAsserted(() -> assertEquals("1", inGuest(container, "cat /root/user-data")));

        dockerClient.killContainerCmd(container).withSignal("HUP").exec();

        Set<String> seen = new TreeSet<>();
        // Docker refuses a command in the container between its end and its start.
        await().pollInterval(Duration.ofMillis(100)).atMost(Duration.ofMinutes(1)).ignoreExceptions()
                .untilAsserted(() -> {
                    seen.add(described(ids).getState().getName());
                    assertEquals(Set.of("running"), seen);
                    assertEquals(String.valueOf(boots), inGuest(container, "wc -l < /root/boots"));
                });
        assertEquals("1", inGuest(container, "cat /root/user-data"), "UserData ran again");
        Instance rebooted = described(ids);
        assertEquals("running", rebooted.getState().getName());
        assertEquals(container, rebooted.getDockerContainerId());
        assertEquals(privateAddress, rebooted.getPrivateIpAddress());
    }

    private String inGuest(String container, String command) {
        ContainerExec.Result result = ContainerExec.runMerged(dockerClient, container,
                new String[] {"sh", "-c", command}, 10);
        return result.exitCode() == 0 ? result.stdout().strip() : result.summary();
    }

    private Instance described(List<String> ids) {
        return ec2Service.describeInstances(REGION, ids, Map.of()).getFirst().getInstances().getFirst();
    }
}
