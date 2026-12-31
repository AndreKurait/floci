package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.DockerException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * The local disk of an i3.large in a real container, through its life as EC2 documents it: "The data on an instance
 * store volume persists even if the instance is rebooted. However, the data does not persist if the instance is
 * stopped, hibernated, or terminated."
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
class Ec2LocalDiskDockerIntegrationTest {

    @Inject
    Ec2VolumeBlockDeviceManager volumes;

    @Inject
    Ec2Service ec2Service;

    @Inject
    DockerClient dockerClient;

    @Inject
    EmulatorConfig config;

    @InjectMock
    AmiImageResolver images;

    @TestHTTPResource
    URI endpoint;

    @BeforeEach
    void requireDocker() {
        try {
            dockerClient.pingCmd().exec();
        } catch (RuntimeException unavailable) {
            Assumptions.abort("Docker daemon is unavailable: " + unavailable.getMessage());
        }
    }

    @Test
    void theDiskHasTheSizeOfTheTypeAndLivesAsLongAsOnEc2(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-ec", "trap 'exit 0' TERM; sleep 2147483647 & wait"]
                """.formatted(TestImages.DEBIAN));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage("ami-local-disk")).thenReturn(new ResolvedAmiImage(image, "image", false, null,
                List.of(new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4", true),
                        new Ec2ImageCatalog.VolumeMount("sdb", "/logs", "ext4", true))));
        String id = null;
        try (Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            try {
                id = sdk.runInstances(request -> request.imageId("ami-local-disk").instanceType("i3.large")
                        .minCount(1).maxCount(1)).instances().getFirst().instanceId();
                String instanceId = id;
                Instance instance = ec2Service.describeInstances("us-east-1", List.of(id), Map.of())
                        .getFirst().getInstances().getFirst();
                // An instance is running before its guest has started.
                ec2Service.awaitContainerLaunch(instance);

                assertEquals(442L << 30, Long.parseLong(output(instance, "blockdev --getsize64 /dev/nvme1n1")));
                long mounted = Long.parseLong(output(instance, "df -B1 --output=size /data | tail -n 1"));
                assertTrue(mounted > 430L << 30 && mounted < 442L << 30, "size of the file system: " + mounted);
                output(instance, "echo kept > /data/document");
                assertEquals("kept", output(instance, "cat /logs/document"), "Both mounts show the one disk");
                assertTrue(backingMib(instanceId) < 100, "The disk takes only what is written");
                AwsException mountedStill = assertThrows(AwsException.class, () -> volumes.eraseLocalDisk(instance));
                assertTrue(mountedStill.getMessage().contains("busy"), mountedStill.getMessage());
                assertEquals("kept", output(instance, "cat /data/document"));
                assertEquals(1, sdk.describeVolumes(request -> request.filters(filter ->
                        filter.name("attachment.instance-id").values(instanceId))).volumes().size(),
                        "EC2 knows the root volume only");

                String started = startedAt(instance);
                sdk.rebootInstances(request -> request.instanceIds(instanceId));
                await().atMost(Duration.ofSeconds(90)).ignoreExceptionsInstanceOf(DockerException.class)
                        .until(() -> !started.equals(startedAt(instance))
                        && execIn(instance.getDockerContainerId(), "true").exitCode() == 0);
                assertEquals("kept", output(instance, "cat /data/document"));

                String replaced = instance.getDockerContainerId();
                sdk.createReplaceRootVolumeTask(request -> request.instanceId(instanceId));
                await().atMost(Duration.ofSeconds(90)).ignoreExceptionsInstanceOf(DockerException.class)
                        .until(() -> !replaced.equals(instance.getDockerContainerId())
                        && execIn(instance.getDockerContainerId(), "true").exitCode() == 0);
                assertEquals("kept", output(instance, "cat /logs/document"));

                sdk.stopInstances(request -> request.instanceIds(instanceId));
                awaitState(instance, "stopped");
                loseFileSystem(instanceId);
                sdk.startInstances(request -> request.instanceIds(instanceId));
                awaitState(instance, "running");
                assertEquals("lost+found", output(instance, "ls -A /data"));
                assertTrue(backingMib(instanceId) < 100, "Nor does an erased disk take more");
                output(instance, "echo again > /data/document");

                sdk.stopInstances(request -> request.instanceIds(instanceId));
                awaitState(instance, "stopped");
                loseFileSystem(instanceId);
                sdk.terminateInstances(request -> request.instanceIds(instanceId));
                awaitState(instance, "terminated");
                String volume = ContainerStorageHelper.resourceName(config, "ec2", null,
                        Ec2VolumeBlockDeviceManager.localDiskId(instance));
                await().atMost(Duration.ofSeconds(60)).until(() -> dockerClient.listVolumesCmd().exec().getVolumes()
                        .stream().noneMatch(row -> volume.equals(row.getName())));
                await().atMost(Duration.ofSeconds(30)).until(() ->
                        execIn(helper(), "test ! -e " + backingFile(instanceId)).exitCode() == 0);
                assertEquals("", execIn(helper(), "losetup -a | grep " + backingFile(instanceId) + " || true")
                        .stdout().trim());
                // Cleared once the deletion has answered, which is after the file is gone.
                await().atMost(Duration.ofSeconds(30)).until(() -> instance.getLocalDiskGib() == 0);
            } finally {
                if (id != null) {
                    String launched = id;
                    sdk.terminateInstances(request -> request.instanceIds(launched));
                    await().atMost(Duration.ofSeconds(60)).until(() -> "terminated".equals(
                            sdk.describeInstances(request -> request.instanceIds(launched)).reservations().getFirst()
                                    .instances().getFirst().state().nameAsString()));
                }
            }
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    private static void awaitState(Instance instance, String state) {
        await().atMost(Duration.ofSeconds(90)).until(() -> state.equals(instance.getState().getName()));
    }

    private String startedAt(Instance instance) {
        return dockerClient.inspectContainerCmd(instance.getDockerContainerId()).exec().getState().getStartedAt();
    }

    private String helper() {
        return ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
    }

    private static String backingFile(String instanceId) {
        return "/volumes/vol-" + instanceId.substring(2) + ".raw";
    }

    /** Leaves the disk as an erasure that was cut short does. */
    private void loseFileSystem(String instanceId) {
        ContainerExec.Result lost = execIn(helper(), "dd if=/dev/zero of=" + backingFile(instanceId)
                + " bs=1M count=1 conv=notrunc && ! blkid -p " + backingFile(instanceId));
        assertEquals(0, lost.exitCode(), lost.summary());
    }

    private long backingMib(String instanceId) {
        ContainerExec.Result used = execIn(helper(), "du -m " + backingFile(instanceId) + " | cut -f1");
        assertEquals(0, used.exitCode(), used.summary());
        return Long.parseLong(used.stdout().trim());
    }

    private ContainerExec.Result execIn(String container, String command) {
        return ContainerExec.runMerged(dockerClient, container, new String[]{"sh", "-c", command}, 30);
    }

    private String output(Instance instance, String command) {
        ContainerExec.Result result = execIn(instance.getDockerContainerId(), command);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().trim();
    }
}
