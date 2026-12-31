package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.autoscaling.DeletedGroups;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager.IoCounters;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.model.VolumeModification;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.when;

/**
 * EBS volumes backed by real storage: attaching one gives a running instance container a block
 * device of the right size, and detaching, resizing, restoring and deleting it act on that device
 * and its backing file.
 *
 * <p>Real instances and volume block devices come from {@link IndependentServiceSettingsProfile},
 * which this class shares with other classes that each call a different service.
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class Ec2VolumeBlockDeviceDockerNightlyIntegrationTest {

    @InjectSpy
    Ec2Service ec2Service;

    @Inject
    Ec2VolumeBlockDeviceManager volumeBlockDeviceManager;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    DockerClient dockerClient;

    @Inject
    EmulatorConfig config;

    @Inject
    CloudWatchMetricsService cloudWatch;

    @Inject
    Ec2OwnUsage usage;

    @InjectMock
    AmiImageResolver images;

    @TestHTTPResource
    URI endpoint;

    private static final Logger LOG = Logger.getLogger(Ec2VolumeBlockDeviceDockerNightlyIntegrationTest.class);

    private final List<String> containersToClean = new ArrayList<>();
    private final List<String> volumesToClean = new ArrayList<>();
    private final List<String> syntheticRootVolumesToClean = new ArrayList<>();
    private final List<String> instancesToClean = new ArrayList<>();

    @BeforeEach
    void checkPrerequisites() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for EC2 volume block device tests");
    }

    @AfterEach
    void cleanup() {
        for (String volId : volumesToClean) {
            try {
                Volume vol = ec2Service.describeVolumes("us-east-1", List.of(volId), Map.of()).getFirst();
                if (vol != null && vol.getAttachments() != null) {
                    for (VolumeAttachment att : vol.getAttachments()) {
                        try {
                            ec2Service.detachVolume("us-east-1", att.getVolumeId(), att.getInstanceId(), att.getDevice(), true);
                        } catch (Exception e) {
                            LOG.debugv("Ignoring detach volume error during test cleanup: {0}", e.getMessage());
                        }
                    }
                }
            } catch (Exception e) {
                LOG.debugv("Ignoring describe volume error during test cleanup: {0}", e.getMessage());
            }
            try {
                ec2Service.deleteVolume("us-east-1", volId);
            } catch (Exception e) {
                LOG.debugv("Ignoring delete volume error during test cleanup: {0}", e.getMessage());
            }
        }
        volumesToClean.clear();

        for (String volId : syntheticRootVolumesToClean) {
            try {
                ec2Service.deleteVolumeForTest("us-east-1", volId);
            } catch (Exception e) {
                LOG.debugv("Ignoring delete synthetic root volume error during test cleanup: {0}", e.getMessage());
            }
        }
        syntheticRootVolumesToClean.clear();

        for (String iid : instancesToClean) {
            try {
                ec2Service.deleteInstanceForTest("us-east-1", iid);
            } catch (Exception e) {
                LOG.debugv("Ignoring delete test instance error during test cleanup: {0}", e.getMessage());
            }
        }
        instancesToClean.clear();

        // After the volumes: detaching one from a cluster node finds the node through the provider.
        ec2Service.setClusterNodeInstanceProvider(null);

        for (String cid : containersToClean) {
            try {
                dockerClient.stopContainerCmd(cid).withTimeout(2).exec();
            } catch (Exception e) {
                LOG.debugv("Ignoring stop container error during test cleanup: {0}", e.getMessage());
            }
            try {
                dockerClient.removeContainerCmd(cid).withForce(true).exec();
            } catch (Exception e) {
                LOG.debugv("Ignoring remove container error during test cleanup: {0}", e.getMessage());
            }
        }
        containersToClean.clear();
    }

    private Instance createRunningTestInstance(String suffix) {
        return createRunningTestInstance(suffix, Map.of());
    }

    private Instance createRunningTestInstance(String suffix, Map<String, String> readOnlyBinds) {
        String containerName = "floci-test-instance-" + suffix;
        ContainerBuilder.Builder container = containerBuilder.newContainer("alpine:3.21")
                .withName(containerName)
                .withPrivileged(true)
                // PID 1 gets no default SIGTERM handler, so a bare "sleep 3600" sits out the whole
                // grace period of every stop: 30 seconds when stopInstances stops it, 2 in cleanup.
                .withEntrypoint(List.of("sh", "-c", "trap 'exit 0' TERM; sleep 3600 & wait"));
        readOnlyBinds.forEach(container::withReadOnlyBind);

        String containerId = lifecycleManager.createAndStart(container.build()).containerId();
        containersToClean.add(containerId);
        execIn(containerId, "apk add --no-cache e2fsprogs");

        String instanceId = "i-" + suffix;
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        String rootVolId = "vol-root-" + suffix;
        instance.setDockerContainerId(containerId);
        instance.setRegion("us-east-1");
        instance.setRootVolumeId(rootVolId);
        instance.setRootDeviceName("/dev/xvda");
        Placement placement = new Placement();
        placement.setAvailabilityZone("us-east-1a");
        instance.setPlacement(placement);
        instance.setState(InstanceState.running());

        Volume rootVol = new Volume();
        rootVol.setVolumeId(rootVolId);
        rootVol.setVolumeType("gp3");
        rootVol.setSize(8);
        rootVol.setState("in-use");
        rootVol.setRegion("us-east-1");
        rootVol.setAvailabilityZone("us-east-1a");
        VolumeAttachment rootAtt = new VolumeAttachment();
        rootAtt.setVolumeId(rootVolId);
        rootAtt.setInstanceId(instanceId);
        rootAtt.setDevice("/dev/xvda");
        rootAtt.setState("attached");
        rootVol.getAttachments().add(rootAtt);
        ec2Service.putVolumeForTest(rootVol);
        syntheticRootVolumesToClean.add(rootVolId);
        instancesToClean.add(instanceId);

        // Register directly into service storage for hermetic test execution
        ec2Service.putInstanceForTest(instance);
        return instance;
    }

    @Test
    void sdkManagedVolumeBootsMountedGrowsAndSurvivesHelperRestart(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-ec", "test -b /dev/sdf; findmnt -n -o FSTYPE /data | grep -qx ext4; printf mounted > /data/first-boot; exec sleep 2147483647"]
                """.formatted(TestImages.DEBIAN));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage(anyString())).thenReturn(new ResolvedAmiImage(image, "image", false, null,
                List.of(new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"))));
        try (Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            String instanceId = sdk.runInstances(request -> request.imageId("ami-managed-volume")
                    .instanceType("t3.micro").minCount(1).maxCount(1)
                    .blockDeviceMappings(mapping -> mapping.deviceName("/dev/sdf")
                            .ebs(ebs -> ebs.volumeType("gp3").volumeSize(1).deleteOnTermination(true))))
                    .instances().getFirst().instanceId();
            instancesToClean.add(instanceId);
            Instance instance = ec2Service.describeInstances("us-east-1", List.of(instanceId), Map.of())
                    .getFirst().getInstances().getFirst();
            try {
                await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
                    assertEquals("running", sdk.describeInstances(request -> request.instanceIds(instanceId))
                            .reservations().getFirst().instances().getFirst().state().nameAsString());
                    assertNotNull(instance.getDockerContainerId());
                    assertEquals("mounted", successfulOutput(instance, "cat /data/first-boot"));
                });
                String volumeId = sdk.describeInstances(request -> request.instanceIds(instanceId))
                        .reservations().getFirst().instances().getFirst().blockDeviceMappings().stream()
                        .filter(mapping -> "/dev/sdf".equals(mapping.deviceName()))
                        .findFirst().orElseThrow().ebs().volumeId();
                String uuid = successfulOutput(instance, "blkid -s UUID -o value /dev/sdf");
                assertEquals(successfulOutput(instance, "basename $(findmnt -n -o SOURCE /data)"),
                        writtenSectors(instance).replaceFirst(" .*", ""));
                String before = successfulOutput(instance, "stat -f -c '%b %S' /data");
                assertFalse(Boolean.TRUE.equals(dockerClient.inspectContainerCmd(instance.getDockerContainerId())
                        .exec().getHostConfig().getPrivileged()));
                successfulOutput(instance, "printf retained-data > /data/document");

                assertEquals("completed", sdk.modifyVolume(request -> request.volumeId(volumeId).size(2))
                        .volumeModification().modificationStateAsString());
                assertEquals("2147483648", successfulOutput(instance, "blockdev --getsize64 /dev/sdf"));
                assertEquals(before, successfulOutput(instance, "stat -f -c '%b %S' /data"),
                        "EC2 block growth must not perform the guest's filesystem resize");
                ContainerExec.Result denied = execIn(instance.getDockerContainerId(),
                        "setpriv --bounding-set=-sys_resource resize2fs /dev/sdf");
                assertTrue(denied.exitCode() != 0, "Online ext4 growth must require SYS_RESOURCE");
                assertTrue(denied.summary().contains("Permission denied")
                                || denied.summary().contains("Operation not permitted"),
                        denied.summary());
                assertEquals(before, successfulOutput(instance, "stat -f -c '%b %S' /data"));
                successfulOutput(instance, "resize2fs $(readlink -f /dev/sdf)");
                assertFalse(before.equals(successfulOutput(instance, "stat -f -c '%b %S' /data")));
                assertEquals(uuid, successfulOutput(instance, "blkid -s UUID -o value /dev/sdf"));
                assertEquals("retained-data", successfulOutput(instance, "cat /data/document"));

                sdk.stopInstances(request -> request.instanceIds(instanceId));
                await().atMost(Duration.ofSeconds(60)).until(() -> "stopped".equals(instance.getState().getName()));
                volumeBlockDeviceManager.stopManagedContainers();
                sdk.startInstances(request -> request.instanceIds(instanceId));
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    assertEquals("running", instance.getState().getName());
                    assertEquals(uuid, successfulOutput(instance, "blkid -s UUID -o value /dev/sdf"));
                    assertEquals("retained-data", successfulOutput(instance, "cat /data/document"));
                });

                sdk.terminateInstances(request -> request.instanceIds(instanceId));
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    assertEquals("terminated", instance.getState().getName());
                    Ec2Exception missing = assertThrows(Ec2Exception.class,
                            () -> sdk.describeVolumes(request -> request.volumeIds(volumeId)));
                    assertEquals("InvalidVolume.NotFound", missing.awsErrorDetails().errorCode());
                });
                String helper = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
                assertEquals(0, execIn(helper, "test ! -e /volumes/" + volumeId + ".raw").exitCode());
                assertThrows(NotFoundException.class,
                        () -> dockerClient.inspectVolumeCmd(
                                ContainerStorageHelper.resourceName(config, "ec2", null, volumeId)).exec());
            } finally {
                sdk.terminateInstances(request -> request.instanceIds(instanceId));
                await().atMost(Duration.ofSeconds(60)).until(() -> "terminated".equals(instance.getState().getName()));
            }
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    @Test
    void aVolumesMetricsAreWhatItsInstanceDidWithIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Instance instance = createRunningTestInstance(suffix);
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());
        ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/sdf");
        // Hours before the started publisher's samples, which go to the same place.
        Instant minute = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofHours(3));
        EbsVolumeMetricsPublisher publisher = new EbsVolumeMetricsPublisher(ec2Service, volumeBlockDeviceManager,
                cloudWatch, config);

        publisher.publish(minute.plusSeconds(1));
        assertEquals(0, execIn(instance.getDockerContainerId(),
                "dd if=/dev/zero of=/dev/sdf bs=1M count=8 conv=fsync").exitCode());
        publisher.publish(minute.plusSeconds(61));

        assertEquals(8 * 1024 * 1024, metric("VolumeWriteBytes", volume.getVolumeId(), minute));
        assertTrue(metric("VolumeWriteOps", volume.getVolumeId(), minute) > 0);
        // Such a write can take less than a tick of the kernel's clock.
        assertEquals(60, metric("VolumeIdleTime", volume.getVolumeId(), minute), 5);
        assertEquals(60, metric("VolumeIdleTime", instance.getRootVolumeId(), minute));
    }

    /** In a /proc/diskstats and a /sys/block of its own, which Docker lays over those of the Docker host. */
    @Test
    void anInstanceSeesItsOwnVolumesAmongTheDisksOfTheDockerHost() {
        Assumptions.assumeTrue(Files.exists(Path.of("/sys/fs/cgroup/cgroup.controllers")), "needs cgroup v2");
        List<Instance> instances = new ArrayList<>();
        try {
            for (int each = 0; each < 2; each++) {
                String suffix = UUID.randomUUID().toString().substring(0, 8);
                Map<String, String> files = usage.files("i-" + suffix, null, null, 0, List.of());
                Instance instance = createRunningTestInstance(suffix, files);
                instances.add(instance);
                usage.follow(instance.getInstanceId(), instance.getDockerContainerId(), false);
            }
            List<String> volumeIds = new ArrayList<>();
            for (Instance instance : instances) {
                String volumeId = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null,
                        null).getVolumeId();
                volumesToClean.add(volumeId);
                volumeIds.add(volumeId);
                assertEquals("", writtenSectors(instance));
                ec2Service.attachVolume("us-east-1", volumeId, instance.getInstanceId(), "/dev/sdf");
            }
            Instance writes = instances.getFirst();
            successfulOutput(writes, "dd if=/dev/zero of=/dev/sdf bs=1M count=8 conv=fsync");

            Map<String, IoCounters> counted = volumeBlockDeviceManager.ioCounters();
            for (int each = 0; each < 2; each++) {
                Instance instance = instances.get(each);
                IoCounters own = counted.get(volumeIds.get(each));
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                        own.device() + " " + own.writtenBytes() / 512, writtenSectors(instance)));
            }
            assertTrue(counted.get(volumeIds.getFirst()).writtenBytes() >= 8 * 1024 * 1024);

            ec2Service.detachVolume("us-east-1", volumeIds.getFirst(), writes.getInstanceId(), "/dev/sdf", false);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals("", writtenSectors(writes)));
            Instance other = instances.getLast();
            assertEquals(1, writtenSectors(other).lines().count());
            ec2Service.attachVolume("us-east-1", volumeIds.getFirst(), other.getInstanceId(), "/dev/sdg");
            await().atMost(Duration.ofSeconds(10)).untilAsserted(
                    () -> assertEquals(2, writtenSectors(other).lines().count()));
            assertEquals("", writtenSectors(writes));
        } finally {
            instances.forEach(instance -> {
                lifecycleManager.removeIfExists(instance.getDockerContainerId());
                usage.forget(instance.getInstanceId());
            });
        }
    }

    /** A line for each loop device that the instance sees: its name, and the sectors written to it. */
    private String writtenSectors(Instance instance) {
        String counted = successfulOutput(instance, "awk '$3 ~ /^loop/ { print $3, $10 }' /proc/diskstats | sort");
        // The two are made one after the other.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                successfulOutput(instance, "awk '$3 ~ /^loop/ { print $3 }' /proc/diskstats | sort"),
                successfulOutput(instance, "cd /sys/block && for disk in loop*; do"
                        + " [ ! -e $disk/stat ] || echo $disk; done")));
        return counted;
    }

    private double metric(String name, String volumeId, Instant minute) {
        return cloudWatch.getMetricStatistics("AWS/EBS", name, List.of(new Dimension("VolumeId", volumeId)), minute,
                minute.plusSeconds(60), 60, List.of("Sum"), null, "us-east-1").getFirst().sum();
    }

    /**
     * Floci formats the volume, which on AWS the guest does with its own mkfs. Amazon Linux 2's resize2fs opens no file
     * system with a feature that came after it.
     */
    @Test
    void anAmazonLinux2GuestGrowsItsVolumeWithItsOwnTool(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                RUN yum install -y -q e2fsprogs util-linux
                ENTRYPOINT ["sh", "-ec", "printf retained-data > /data/document; exec sleep 2147483647"]
                """.formatted(TestImages.AMAZON_LINUX_2));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage(anyString())).thenReturn(new ResolvedAmiImage(image, "image", false, null,
                List.of(new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"))));
        try (Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            String instanceId = sdk.runInstances(request -> request.imageId("ami-managed-volume")
                    .instanceType("t3.micro").minCount(1).maxCount(1)
                    .blockDeviceMappings(mapping -> mapping.deviceName("/dev/sdf")
                            .ebs(ebs -> ebs.volumeType("gp3").volumeSize(1).deleteOnTermination(true))))
                    .instances().getFirst().instanceId();
            instancesToClean.add(instanceId);
            Instance instance = ec2Service.describeInstances("us-east-1", List.of(instanceId), Map.of())
                    .getFirst().getInstances().getFirst();
            try {
                await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
                    assertEquals("running", instance.getState().getName());
                    assertNotNull(instance.getDockerContainerId());
                    assertEquals("retained-data", successfulOutput(instance, "cat /data/document"));
                });
                String volumeId = sdk.describeInstances(request -> request.instanceIds(instanceId))
                        .reservations().getFirst().instances().getFirst().blockDeviceMappings().stream()
                        .filter(mapping -> "/dev/sdf".equals(mapping.deviceName()))
                        .findFirst().orElseThrow().ebs().volumeId();
                long before = Long.parseLong(successfulOutput(instance, "stat -f -c %b /data"));

                sdk.modifyVolume(request -> request.volumeId(volumeId).size(2));
                successfulOutput(instance, "resize2fs $(readlink -f /dev/sdf)");

                long after = Long.parseLong(successfulOutput(instance, "stat -f -c %b /data"));
                assertTrue(after > before * 3 / 2, before + " blocks before, " + after + " after");
                assertEquals("retained-data", successfulOutput(instance, "cat /data/document"));
            } finally {
                sdk.terminateInstances(request -> request.instanceIds(instanceId));
                await().atMost(Duration.ofSeconds(60)).until(() -> "terminated".equals(instance.getState().getName()));
            }
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    private String successfulOutput(Instance instance, String command) {
        ContainerExec.Result result = execIn(instance.getDockerContainerId(), command);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().trim();
    }

    @Test
    void sdkRefusedFleetRemovesRetainedVolumesAfterMountedGuestTeardown(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-ec", "test -b /dev/sdf; findmnt -n /data; exec sleep 2147483647"]
                """.formatted(TestImages.DEBIAN));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage(anyString())).thenReturn(new ResolvedAmiImage(image, "image", false, null,
                List.of(new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"))));
        List<Instance> attempted = new CopyOnWriteArrayList<>();
        List<String> launchVolumes = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            List<Instance> admitted = call.getArgument(1);
            attempted.addAll(admitted);
            for (Instance instance : admitted) {
                launchVolumes.addAll(ec2Service.instanceVolumeAttachments("us-east-1", instance.getInstanceId())
                        .stream().map(VolumeAttachment::getVolumeId).toList());
            }
            if (attempted.size() > 1) {
                // Model capacity disappearing after the first accepted instance really mounts its volume.
                Instance first = attempted.getFirst();
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    assertEquals("running", first.getState().getName());
                    assertEquals("ext4", successfulOutput(first, "findmnt -n -o FSTYPE /data"));
                });
                throw new AwsException("InsufficientInstanceCapacity", "capacity lost during fleet launch", 500);
            }
            return call.callRealMethod();
        }).when(ec2Service).acquireCapacity(anyString(), anyList());
        try (Ec2Client ec2 = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(options -> options.retryPolicy(RetryPolicy.none())).build()) {
            String template = ec2.createLaunchTemplate(request -> request
                    .launchTemplateName("volume-rollback-" + UUID.randomUUID())
                    .launchTemplateData(data -> data.imageId("ami-managed-rollback-volume").instanceType("t3.micro")
                            .blockDeviceMappings(mapping -> mapping.deviceName("/dev/sdf")
                                    .ebs(ebs -> ebs.volumeSize(1).volumeType("gp3").deleteOnTermination(false)))))
                    .launchTemplate().launchTemplateId();
            try {
                Ec2Exception refused = assertThrows(Ec2Exception.class, () -> ec2.createFleet(request ->
                        request.type("instant").targetCapacitySpecification(capacity ->
                                        capacity.totalTargetCapacity(2).defaultTargetCapacityType("on-demand"))
                                .launchTemplateConfigs(launch -> launch.launchTemplateSpecification(spec ->
                                        spec.launchTemplateId(template).version("1")))));
                assertEquals("InsufficientInstanceCapacity", refused.awsErrorDetails().errorCode());
                assertEquals(2, attempted.size());
                assertEquals(4, launchVolumes.size());
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    assertTrue(attempted.stream().allMatch(instance ->
                            "terminated".equals(instance.getState().getName())));
                    assertTrue(dockerClient.listContainersCmd().withShowAll(true)
                            .withAncestorFilter(List.of(image)).exec().isEmpty());
                    for (String volume : launchVolumes) {
                        Ec2Exception missing = assertThrows(Ec2Exception.class,
                                () -> ec2.describeVolumes(request -> request.volumeIds(volume)));
                        assertEquals("InvalidVolume.NotFound", missing.awsErrorDetails().errorCode());
                        assertThrows(NotFoundException.class, () -> dockerClient.inspectVolumeCmd(
                                ContainerStorageHelper.resourceName(config, "ec2", null, volume)).exec());
                    }
                });
            } finally {
                ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template));
                for (Instance instance : attempted) {
                    instancesToClean.add(instance.getInstanceId());
                    ec2.terminateInstances(request -> request.instanceIds(instance.getInstanceId()));
                }
                volumesToClean.addAll(launchVolumes);
                await().atMost(Duration.ofSeconds(60)).until(() -> dockerClient.listContainersCmd()
                        .withShowAll(true).withAncestorFilter(List.of(image)).exec().isEmpty());
            }
        } finally {
            doCallRealMethod().when(ec2Service).acquireCapacity(anyString(), anyList());
            dockerClient.removeImageCmd(image).exec();
        }
    }

    @Test
    void sdkForceDeletesAutoScalingGroupWithMountedVolumes(@TempDir Path directory) throws Exception {
        String name = "volume-delete-" + UUID.randomUUID();
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-ec", "test -b /dev/sdf; findmnt -n /data; exec sleep 2147483647"]
                """.formatted(TestImages.DEBIAN));
        String image = dockerClient.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage(anyString())).thenReturn(new ResolvedAmiImage(image, "image", false, null,
                List.of(new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"))));
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create("test", "test"));
        try (Ec2Client ec2 = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(credentials).httpClientBuilder(UrlConnectionHttpClient.builder()).build();
             AutoScalingClient asg = AutoScalingClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                     .credentialsProvider(credentials).httpClientBuilder(UrlConnectionHttpClient.builder()).build()) {
            asg.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                    .imageId("ami-managed-asg-volume").instanceType("t3.micro")
                    .blockDeviceMappings(mapping -> mapping.deviceName("/dev/sdf")
                            .ebs(ebs -> ebs.volumeSize(1).volumeType("gp3").deleteOnTermination(true))));
            try {
                asg.createAutoScalingGroup(request -> request.autoScalingGroupName(name)
                        .launchConfigurationName(name).minSize(0).maxSize(4).desiredCapacity(4)
                        .availabilityZones("us-east-1a"));
                await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
                    AutoScalingGroup group = asg.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                            .autoScalingGroups().getFirst();
                    assertEquals(4, group.instances().size());
                    assertTrue(group.instances().stream().allMatch(member -> "InService".equals(
                            member.lifecycleStateAsString())));
                });
                List<String> ids = asg.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                        .autoScalingGroups().getFirst().instances().stream().map(member -> member.instanceId())
                        .toList();
                instancesToClean.addAll(ids);
                List<String> volumes = ec2.describeInstances(request -> request.instanceIds(ids)).reservations()
                        .stream().flatMap(reservation -> reservation.instances().stream())
                        .flatMap(instance -> instance.blockDeviceMappings().stream())
                        .filter(mapping -> "/dev/sdf".equals(mapping.deviceName()))
                        .map(mapping -> mapping.ebs().volumeId()).toList();
                assertEquals(4, volumes.size());

                asg.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));

                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    assertTrue(asg.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                            .autoScalingGroups().isEmpty());
                    assertTrue(ec2.describeInstances(request -> request.instanceIds(ids)).reservations().stream()
                            .flatMap(reservation -> reservation.instances().stream())
                            .allMatch(instance -> "terminated".equals(instance.state().nameAsString())));
                    assertTrue(dockerClient.listContainersCmd().withShowAll(true)
                            .withAncestorFilter(List.of(image)).exec().isEmpty());
                    for (String volume : volumes) {
                        Ec2Exception missing = assertThrows(Ec2Exception.class,
                                () -> ec2.describeVolumes(request -> request.volumeIds(volume)));
                        assertEquals("InvalidVolume.NotFound", missing.awsErrorDetails().errorCode());
                        assertThrows(NotFoundException.class, () -> dockerClient.inspectVolumeCmd(
                                ContainerStorageHelper.resourceName(config, "ec2", null, volume)).exec());
                    }
                });
            } finally {
                if (!asg.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                        .autoScalingGroups().isEmpty()) {
                    asg.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
                }
                DeletedGroups.onceGone(() ->
                        asg.deleteLaunchConfiguration(request -> request.launchConfigurationName(name)));
                await().atMost(Duration.ofSeconds(60)).until(() -> dockerClient.listContainersCmd()
                        .withShowAll(true).withAncestorFilter(List.of(image)).exec().isEmpty());
            }
        } finally {
            dockerClient.removeImageCmd(image).exec();
        }
    }

    @Test
    void runInstancesMountsDataBeforeTheFirstUserDataCommand() {
        when(images.resolveImage(anyString())).thenReturn(new ResolvedAmiImage(
                TestImages.DEBIAN, ResolvedAmiImage.DEFAULT_RUNTIME, false, null,
                List.of(new Ec2ImageCatalog.VolumeMount("xvdf", "/data", "ext4"))));
        LaunchTemplateData.BlockDeviceMapping data = new LaunchTemplateData.BlockDeviceMapping();
        data.setDeviceName("/dev/xvdf");
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeSize(1);
        ebs.setVolumeType("gp3");
        data.setEbs(ebs);
        Instance instance = ec2Service.runInstances("us-east-1", "ami-first-boot-data", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(),
                "#!/bin/sh\nif test -b /dev/xvdf && findmnt -n -o FSTYPE /data | grep -qx ext4; "
                        + "then echo ready; else echo missing; fi > /root/first-boot-data\n",
                null, null, null, 0, null, null, null, null, false, null, null, List.of(data))
                .getInstances().getFirst();
        instancesToClean.add(instance.getInstanceId());
        try {
            await().atMost(Duration.ofSeconds(45)).untilAsserted(() -> {
                assertEquals("running", instance.getState().getName());
                assertNotNull(instance.getDockerContainerId());
                ContainerExec.Result result = execIn(instance.getDockerContainerId(), "cat /root/first-boot-data");
                assertEquals(0, result.exitCode(), result.summary());
                assertEquals("ready", result.stdout().trim());
            });
            assertFalse(Boolean.TRUE.equals(dockerClient.inspectContainerCmd(instance.getDockerContainerId())
                    .exec().getHostConfig().getPrivileged()));
        } finally {
            ec2Service.terminateInstances("us-east-1", List.of(instance.getInstanceId()));
            await().atMost(Duration.ofSeconds(30)).until(() -> "terminated".equals(instance.getState().getName()));
        }
    }

    @Test
    void volumeAttachedProducesUsableBlockDeviceOfCorrectSize() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        VolumeAttachment attachment = ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        assertNotNull(attachment);
        assertEquals("attached", attachment.getState());
        assertEquals("/dev/xvdf", attachment.getDevice());

        String targetContainerId = instance.getDockerContainerId();

        // 1. Device node exists in container
        ContainerExec.Result checkDev = execIn(targetContainerId, "test -b /dev/xvdf || test -L /dev/xvdf");
        assertEquals(0, checkDev.exitCode(), "Device /dev/xvdf should exist as block or symlink: " + checkDev.summary());

        // 2. Size matches 1 GiB (1073741824 bytes)
        ContainerExec.Result checkSize = execIn(targetContainerId, "blockdev --getsize64 /dev/xvdf");
        assertEquals(0, checkSize.exitCode(), "blockdev query should succeed: " + checkSize.summary());
        assertEquals("1073741824", checkSize.stdout().trim());

        // 3. Format filesystem, mount, write data, unmount
        ContainerExec.Result mkfs = execIn(targetContainerId, "mkfs.ext4 -F /dev/xvdf");
        assertEquals(0, mkfs.exitCode(), "mkfs.ext4 should succeed: " + mkfs.summary());

        ContainerExec.Result mountAndWrite = execIn(targetContainerId,
                "mkdir -p /mnt/vol && mount -t ext4 /dev/xvdf /mnt/vol && echo 'floci-ebs-test-data' > /mnt/vol/test.txt && cat /mnt/vol/test.txt && umount /mnt/vol");
        assertEquals(0, mountAndWrite.exitCode(), "Mount, write, read and umount should succeed: " + mountAndWrite.summary());
        assertTrue(mountAndWrite.stdout().contains("floci-ebs-test-data"));
    }

    @Test
    void detachingRemovesDeviceAndDeletingRemovesBackingFile() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        String targetContainerId = instance.getDockerContainerId();

        ContainerExec.Result existsBefore = execIn(targetContainerId, "test -e /dev/xvdf");
        assertEquals(0, existsBefore.exitCode());

        // Detach volume
        VolumeAttachment detached = ec2Service.detachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf", false);
        assertEquals("detached", detached.getState());

        // Device node should be removed from container
        ContainerExec.Result existsAfter = execIn(targetContainerId, "test ! -e /dev/xvdf");
        assertEquals(0, existsAfter.exitCode(), "Device /dev/xvdf should no longer exist in container");

        // Delete volume
        ec2Service.deleteVolume("us-east-1", volume.getVolumeId());
        volumesToClean.remove(volume.getVolumeId());

        // Verify helper container removed backing file
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result checkFile = execIn(helperName, "test ! -f /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkFile.exitCode(), "Backing file should be removed on volume deletion");
    }

    @Test
    void failedLoopDetachPreservesBackingDataAndVolumeUntilDeletionRetry() {
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125,
                null, List.of(new Tag("Owner", "retained")));
        String volumeId = volume.getVolumeId();
        volumesToClean.add(volumeId);
        String helper = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        String raw = "/volumes/" + volumeId + ".raw";
        String realLosetup = execIn(helper, "command -v losetup").stdout().trim();
        ContainerExec.Result allocated = execIn(helper,
                "printf keep-data | dd of=" + raw + " conv=notrunc 2>/dev/null; "
                        + "loop=$(losetup -f); losetup \"$loop\" " + raw + " && printf '%s' \"$loop\"");
        assertEquals(0, allocated.exitCode(), allocated.summary());
        String loop = allocated.stdout().trim();
        assertTrue(loop.matches("/dev/loop[0-9]+"));
        String injected = "/usr/local/bin/losetup";
        boolean removeInjected = false;
        try {
            assertEquals(0, execIn(helper, "test ! -e " + injected).exitCode());
            removeInjected = true;
            ContainerExec.Result installed = execIn(helper,
                    "test ! -e " + injected + " && mkdir -p /usr/local/bin && printf '%s\\n' '#!/bin/sh' "
                            + "'if [ \"$1\" = \"-d\" ]; then exit 1; fi' "
                            + "'exec " + realLosetup + " \"$@\"' > " + injected + " && chmod 755 " + injected);
            assertEquals(0, installed.exitCode(), installed.summary());
            assertEquals(injected, execIn(helper, "command -v losetup").stdout().trim());

            AwsException failure = null;
            try {
                ec2Service.deleteVolume("us-east-1", volumeId);
            } catch (AwsException error) {
                failure = error;
            }
            AwsException deletionFailure = failure;
            ContainerExec.Result retained = execIn(helper, "head -c 9 " + raw);
            assertAll(
                    () -> {
                        assertNotNull(deletionFailure, "A failed loop detach must fail DeleteVolume");
                        assertEquals("InternalError", deletionFailure.getErrorCode());
                        assertEquals(500, deletionFailure.getHttpStatus());
                    },
                    () -> assertEquals("keep-data", retained.stdout(), retained.summary()),
                    () -> assertTrue(ec2Service.describeVolumes("us-east-1", List.of(), Map.of()).stream()
                            .anyMatch(current -> volumeId.equals(current.getVolumeId()))),
                    () -> assertEquals(1, ec2Service.describeTags("us-east-1",
                            Map.of("resource-id", List.of(volumeId))).size()));

            assertEquals(0, execIn(helper, "rm " + injected).exitCode());
            ec2Service.deleteVolume("us-east-1", volumeId);
            volumesToClean.remove(volumeId);
            assertEquals(0, execIn(helper, "test ! -e " + raw).exitCode());
            assertFalse(ec2Service.describeVolumes("us-east-1", List.of(), Map.of()).stream()
                    .anyMatch(current -> volumeId.equals(current.getVolumeId())));
            assertTrue(ec2Service.describeTags("us-east-1", Map.of("resource-id", List.of(volumeId))).isEmpty());
        } finally {
            if (removeInjected) {
                execIn(helper, "rm -f " + injected);
            }
            ContainerExec.Result binding = execIn(helper, realLosetup + " " + loop);
            if (binding.stdout().contains(raw)) {
                assertEquals(0, execIn(helper, realLosetup + " -d " + loop).exitCode());
            }
        }
    }

    @Test
    void busyLoopDeletionFailsPromptlyAndCannotDeleteDataAfterReturning() {
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125,
                null, List.of(new Tag("Owner", "busy-loop")));
        String volumeId = volume.getVolumeId();
        volumesToClean.add(volumeId);
        String helper = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        String raw = "/volumes/" + volumeId + ".raw";
        ContainerExec.Result allocated = execIn(helper,
                "printf keep-data | dd of=" + raw + " conv=notrunc 2>/dev/null; "
                        + "loop=$(losetup -f); losetup \"$loop\" " + raw + " && printf '%s' \"$loop\"");
        assertEquals(0, allocated.exitCode(), allocated.summary());
        String loop = allocated.stdout().trim();
        assertTrue(loop.matches("/dev/loop[0-9]+"));
        ContainerExec.Result held = execIn(helper,
                "sh -c 'exec 9<" + loop + "; exec sleep 180' </dev/null >/dev/null 2>&1 & echo $!");
        assertEquals(0, held.exitCode(), held.summary());
        String holder = held.stdout().trim();
        assertTrue(holder.matches("[0-9]+"));
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertEquals(loop, execIn(helper, "readlink /proc/" + holder + "/fd/9").stdout().trim()));
            long started = System.nanoTime();
            AwsException failure = assertThrows(AwsException.class,
                    () -> ec2Service.deleteVolume("us-east-1", volumeId));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
            assertEquals("InternalError", failure.getErrorCode());
            assertEquals(500, failure.getHttpStatus());
            assertEquals("keep-data", execIn(helper, "head -c 9 " + raw).stdout());

            assertEquals(0, execIn(helper, "kill " + holder).exitCode());
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    !execIn(helper, "losetup " + loop).stdout().contains(raw));
            assertAll(
                    () -> assertTrue(elapsed.compareTo(Duration.ofSeconds(10)) < 0,
                            "A busy loop must fail without waiting for the 30-second exec timeout: " + elapsed),
                    () -> await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                            assertEquals("keep-data", execIn(helper, "head -c 9 " + raw).stdout(),
                                    "A returned failure must not leave a process that later removes the data")),
                    () -> assertTrue(ec2Service.describeVolumes("us-east-1", List.of(), Map.of()).stream()
                            .anyMatch(current -> volumeId.equals(current.getVolumeId()))),
                    () -> assertEquals(1, ec2Service.describeTags("us-east-1",
                            Map.of("resource-id", List.of(volumeId))).size()));

            ec2Service.deleteVolume("us-east-1", volumeId);
            volumesToClean.remove(volumeId);
            assertEquals(0, execIn(helper, "test ! -e " + raw).exitCode());
            assertFalse(ec2Service.describeVolumes("us-east-1", List.of(), Map.of()).stream()
                    .anyMatch(current -> volumeId.equals(current.getVolumeId())));
            assertTrue(ec2Service.describeTags("us-east-1", Map.of("resource-id", List.of(volumeId))).isEmpty());
        } finally {
            if (loop.equals(execIn(helper, "readlink /proc/" + holder + "/fd/9").stdout().trim())) {
                assertEquals(0, execIn(helper, "kill " + holder).exitCode());
            }
            if (execIn(helper, "losetup " + loop).stdout().contains(raw)) {
                assertEquals(0, execIn(helper, "losetup -d " + loop).exitCode());
            }
        }
    }

    @Test
    void secondAttachWhileAttachedFailsAndReAttachPreservesData() {
        String suffix1 = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String suffix2 = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance1 = createRunningTestInstance(suffix1);
        Instance instance2 = createRunningTestInstance(suffix2);

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        // Attach to instance1
        ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance1.getInstanceId(), "/dev/xvdf");

        // Attempt second attach to instance2 while in-use: must fail with VolumeInUse
        AwsException ex = assertThrows(AwsException.class, () ->
                ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance2.getInstanceId(), "/dev/xvdg"));
        assertEquals("VolumeInUse", ex.getErrorCode());

        // Format and write data on instance1
        ContainerExec.Result formatAndWrite = execIn(instance1.getDockerContainerId(),
                "mkfs.ext4 -F /dev/xvdf && mkdir -p /mnt/vol1 && mount -t ext4 /dev/xvdf /mnt/vol1 && echo 'persisted-payload' > /mnt/vol1/hello.txt && umount /mnt/vol1");
        assertEquals(0, formatAndWrite.exitCode(), formatAndWrite.summary());

        // Detach from instance1
        ec2Service.detachVolume("us-east-1", volume.getVolumeId(), instance1.getInstanceId(), "/dev/xvdf", false);

        // Re-attach to instance2 at /dev/xvdg
        ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance2.getInstanceId(), "/dev/xvdg");

        // Verify device exists on instance2 and data is preserved
        ContainerExec.Result verifyData = execIn(instance2.getDockerContainerId(),
                "mkdir -p /mnt/vol2 && mount -t ext4 /dev/xvdg /mnt/vol2 && cat /mnt/vol2/hello.txt && umount /mnt/vol2");
        assertEquals(0, verifyData.exitCode(), "Data should be preserved across detach and re-attach: " + verifyData.summary());
        assertTrue(verifyData.stdout().contains("persisted-payload"));
    }

    @Test
    void restoreInstanceVolumeDevicesRecreatesBlockDevice() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        String targetContainerId = instance.getDockerContainerId();

        // Simulate device node loss (e.g. container reboot or tmpfs recreation)
        execIn(targetContainerId, "rm -f /dev/xvdf");
        ContainerExec.Result deleted = execIn(targetContainerId, "test ! -e /dev/xvdf");
        assertEquals(0, deleted.exitCode());

        // Call restoreInstanceVolumeDevices
        volumeBlockDeviceManager.restoreInstanceVolumeDevices(instance, volume.getAttachments(),
                volId -> Optional.of(volume));

        // Verify device node is restored
        ContainerExec.Result restored = execIn(targetContainerId, "test -b /dev/xvdf || test -L /dev/xvdf");
        assertEquals(0, restored.exitCode(), "Device /dev/xvdf should be restored: " + restored.summary());
    }

    /**
     * A loop detached while its instance had it mounted, as an older release's shutdown did, is only marked to be
     * released at its last close. The restore reuses it as it is, never detaching it, points the instance's device
     * node at it again, and warns that it goes at the instance's next unmount.
     */
    @Test
    void restoreWarnsAboutAReusedLoopMarkedToBeReleasedAndKeepsItBound() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());
        ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        String targetContainerId = instance.getDockerContainerId();
        try {
            ContainerExec.Result mounted = execIn(targetContainerId, "mkfs.ext4 -F /dev/xvdf && mkdir -p /mnt/vol"
                    + " && mount /dev/xvdf /mnt/vol && echo kept > /mnt/vol/a.txt");
            assertEquals(0, mounted.exitCode(), mounted.summary());

            // What an older release's shutdown did: detaching the mounted loop only marks it to go at its last close.
            String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
            String findLoop = "losetup -a | grep -E \"[ (]/volumes/" + volume.getVolumeId() + ".raw[) ]?$\""
                    + " | cut -d: -f1 | head -n1";
            String loop = execIn(helperName, findLoop).stdout().trim();
            assertTrue(loop.matches("/dev/loop[0-9]+"), "no loop bound to the volume: " + loop);
            String loopSysfs = "/sys/block/" + loop.substring("/dev/".length());
            ContainerExec.Result marked = execIn(helperName, "losetup -d " + loop
                    + " && cat " + loopSysfs + "/loop/autoclear");
            assertEquals(0, marked.exitCode(), marked.summary());
            assertEquals("1", marked.stdout().trim(), "detaching a mounted loop should only mark it");
            ContainerExec.Result removed = execIn(targetContainerId, "rm -f /dev/xvdf && test ! -e /dev/xvdf");
            assertEquals(0, removed.exitCode(), "the device node should be gone before the restore: "
                    + removed.summary());

            List<String> warnings = LogCapture.warnings(LogCapture.capture(Ec2VolumeBlockDeviceManager.class,
                    () -> volumeBlockDeviceManager.restoreInstanceVolumeDevices(instance, volume.getAttachments(),
                            volId -> Optional.of(volume))));

            String warning = "The reused loop device " + loop + " of volume " + volume.getVolumeId() + " on instance "
                    + instance.getInstanceId() + " is marked to be released when it is last closed, so the volume"
                    + " loses its device at the instance's next unmount. An earlier Floci's shutdown, or a detach"
                    + " while the volume was mounted, marks it this way. Stop the instance, or the EKS cluster it"
                    + " belongs to, and restart Floci so the volume gets a new loop device.";
            assertTrue(warnings.contains(warning), String.valueOf(warnings));
            assertEquals(loop, execIn(helperName, findLoop).stdout().trim(),
                    "the restore must reuse the marked loop, not detach it");
            ContainerExec.Result loopNumbers = execIn(helperName, "cat " + loopSysfs + "/dev");
            assertEquals(0, loopNumbers.exitCode(), loopNumbers.summary());
            ContainerExec.Result nodeNumbers = execIn(targetContainerId,
                    "set -- $(stat -L -c '%t %T' /dev/xvdf) && printf '%d:%d' 0x$1 0x$2");
            assertEquals(0, nodeNumbers.exitCode(), nodeNumbers.summary());
            assertEquals(loopNumbers.stdout().trim(), nodeNumbers.stdout().trim(),
                    "the restored device node should reach the marked loop");
            ContainerExec.Result usable = execIn(targetContainerId, "cat /mnt/vol/a.txt");
            assertEquals(0, usable.exitCode(), usable.summary());
            assertEquals("kept", usable.stdout().trim());
        } finally {
            // A loop still mounted would keep the cleanup's delete detaching it until its command times out.
            execIn(targetContainerId, "umount /mnt/vol 2>/dev/null || true");
        }
    }

    @Test
    void attachVolumeToClusterNodeInstanceCreatesBlockDevice() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String containerName = "floci-test-eks-node-" + suffix;
        ContainerSpec spec = containerBuilder.newContainer("alpine:3.21")
                .withName(containerName)
                .withPrivileged(true)
                // As in createRunningTestInstance: lets cleanup's stop return at once.
                .withEntrypoint(List.of("sh", "-c", "trap 'exit 0' TERM; sleep 3600 & wait"))
                .build();

        String containerId = lifecycleManager.createAndStart(spec).containerId();
        containersToClean.add(containerId);

        String instanceId = "i-" + suffix;
        Instance nodeInstance = new Instance();
        nodeInstance.setInstanceId(instanceId);
        nodeInstance.setDockerContainerId(containerId);
        nodeInstance.setRegion("us-east-1");
        Placement placement = new Placement();
        placement.setAvailabilityZone("us-east-1a");
        nodeInstance.setPlacement(placement);
        nodeInstance.setState(InstanceState.running());

        // Register via ClusterNodeInstanceProvider
        ec2Service.setClusterNodeInstanceProvider(new ClusterNodeInstanceProvider() {
            @Override
            public Optional<Instance> findInstance(String accountId, String region, String id) {
                if (instanceId.equals(id)) {
                    return Optional.of(nodeInstance);
                }
                return Optional.empty();
            }

            @Override
            public List<Instance> listInstances(String accountId, String region) {
                return List.of(nodeInstance);
            }
        });

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        VolumeAttachment attachment = ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instanceId, "/dev/xvdf");
        assertNotNull(attachment);

        ContainerExec.Result checkDev = execIn(containerId, "test -b /dev/xvdf || test -L /dev/xvdf");
        assertEquals(0, checkDev.exitCode(), "Block device should exist inside cluster node container: " + checkDev.summary());
    }

    @Test
    void attachVolumeGracefullyDegradesWhenContainerNotRunning() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = new Instance();
        instance.setInstanceId("i-" + suffix);
        instance.setDockerContainerId("non-existent-container-id");
        instance.setRegion("us-east-1");
        Placement placement = new Placement();
        placement.setAvailabilityZone("us-east-1a");
        instance.setPlacement(placement);
        instance.setState(InstanceState.running());
        ec2Service.putInstanceForTest(instance);
        instancesToClean.add(instance.getInstanceId());

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        // attachVolume succeeds at metadata level even if target container is missing
        VolumeAttachment att = ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        assertNotNull(att);
        assertEquals("attached", att.getState());
    }

    @Test
    void attachVolumeRejectsInvalidDeviceName() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        AwsException ex1 = assertThrows(AwsException.class, () ->
                ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf$(touch /tmp/bad)"));
        assertEquals("InvalidParameterValue", ex1.getErrorCode());

        AwsException ex2 = assertThrows(AwsException.class, () ->
                ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/../etc/passwd"));
        assertEquals("InvalidParameterValue", ex2.getErrorCode());
    }

    @Test
    void attachVolumeRejectsDuplicateDeviceName() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);

        Volume vol1 = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(vol1.getVolumeId());
        Volume vol2 = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(vol2.getVolumeId());

        ec2Service.attachVolume("us-east-1", vol1.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");

        AwsException ex = assertThrows(AwsException.class, () ->
                ec2Service.attachVolume("us-east-1", vol2.getVolumeId(), instance.getInstanceId(), "/dev/xvdf"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("already in use by volume"));
    }

    @Test
    void modifyVolumeAttachedExpandsBackingFileLoopDeviceAndAllowsWritingBeyondOriginalCapacity() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);

        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        VolumeAttachment attachment = ec2Service.attachVolume("us-east-1", volume.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        assertNotNull(attachment);

        String targetContainerId = instance.getDockerContainerId();

        // 1. Initial size is 1 GiB (1073741824 bytes)
        ContainerExec.Result checkInitialSize = execIn(targetContainerId, "blockdev --getsize64 /dev/xvdf");
        assertEquals(0, checkInitialSize.exitCode());
        assertEquals("1073741824", checkInitialSize.stdout().trim());

        // 2. Modify volume to 2 GiB
        VolumeModification mod = ec2Service.modifyVolume("us-east-1", volume.getVolumeId(), 2, null, null, null, null, false);
        assertNotNull(mod);
        assertEquals("completed", mod.getModificationState());
        assertEquals(2, mod.getTargetSize());

        // 3. Backing file size on helper is 2 GiB (2147483648 bytes)
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result checkFileSize = execIn(helperName, "stat -c %s /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkFileSize.exitCode());
        assertEquals("2147483648", checkFileSize.stdout().trim());

        // 4. Loop device capacity inside instance container refreshed to 2 GiB
        ContainerExec.Result checkResizedSize = execIn(targetContainerId, "blockdev --getsize64 /dev/xvdf");
        assertEquals(0, checkResizedSize.exitCode());
        assertEquals("2147483648", checkResizedSize.stdout().trim());

        // 5. Writing beyond the original 1 GiB capacity (at 1.5 GiB offset) succeeds
        ContainerExec.Result writeBeyond = execIn(targetContainerId,
                "dd if=/dev/zero of=/dev/xvdf bs=1M count=10 seek=1500 conv=notrunc");
        assertEquals(0, writeBeyond.exitCode(), "Writing beyond original capacity should succeed: " + writeBeyond.summary());
    }

    @Test
    void stopManagedContainersRemovesHelperAndKeepsBackingFile() {
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        assertTrue(lifecycleManager.findByName(helperName).isPresent());

        volumeBlockDeviceManager.stopManagedContainers();

        assertTrue(lifecycleManager.findByName(helperName).isEmpty(),
                "Helper container should be removed, not just stopped");
        assertDoesNotThrow(() -> volumeBlockDeviceManager.stopManagedContainers());

        // The next volume operation recreates the helper against the surviving backing file.
        assertTrue(volumeBlockDeviceManager.resizeVolume(volume.getVolumeId(), 2));
        ContainerExec.Result checkSize = execIn(helperName, "stat -c %s /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkSize.exitCode());
        assertEquals("2147483648", checkSize.stdout().trim());
    }

    /**
     * A killed Floci detaches nothing, and removing its containers and its storage deletes the volumes' files while
     * loop devices are bound to them. The next Floci releases those devices and no others: one whose file is there
     * stays, one of somebody else's deleted file too, and one still open goes when it is closed.
     */
    @Test
    void theNextFlociReleasesTheLoopDevicesOfVolumesDeletedUnderAKilledOne() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);
        String guest = instance.getDockerContainerId();
        String helper = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        String deleted = attachedVolume(instance, "/dev/xvdf");
        String open = attachedVolume(instance, "/dev/xvdg");
        String kept = attachedVolume(instance, "/dev/xvdh");
        String deletedLoop = loopOf(helper, deleted);
        String openLoop = loopOf(helper, open);
        String keptLoop = loopOf(helper, kept);
        String reader = execIn(guest, "sleep 180 </dev/xvdg >/dev/null 2>&1 & echo $!").stdout().trim();
        assertTrue(reader.matches("[0-9]+"), reader);
        String foreignLoop = execIn(helper, "file=/volumes/foreign.img; truncate -s 1M $file; "
                + "loop=$(losetup -f | cut -d' ' -f1); [ -b $loop ] || mknod $loop b 7 ${loop#/dev/loop}; "
                + "losetup $loop $file && rm $file && echo $loop").stdout().trim();
        assertTrue(foreignLoop.matches("/dev/loop[0-9]+"), foreignLoop);
        try {
            assertEquals(0, execIn(helper, "rm /volumes/" + deleted + ".raw /volumes/" + open + ".raw").exitCode());
            dockerClient.removeContainerCmd(helper).withForce(true).exec();

            new Ec2VolumeBlockDeviceManager(dockerClient, containerBuilder, lifecycleManager, containerDetector, config)
                    .prepareHelper();

            assertAll(
                    () -> assertFalse(isBound(helper, deletedLoop), "nothing uses the deleted volume's device"),
                    () -> assertTrue(isBound(helper, keptLoop), "its file is there"),
                    () -> assertTrue(isBound(helper, foreignLoop), "its deleted file was not a volume's"),
                    () -> assertTrue(isBound(helper, openLoop), "the instance still reads it"));
            assertEquals(0, execIn(guest, "kill " + reader).exitCode());
            await().atMost(Duration.ofSeconds(10)).until(() -> !isBound(helper, openLoop));
        } finally {
            for (String loop : List.of(deletedLoop, openLoop, foreignLoop)) {
                execIn(helper, "losetup -d " + loop);
            }
        }
        // In its own order, a deletion leaves no device either.
        ec2Service.detachVolume("us-east-1", kept, instance.getInstanceId(), "/dev/xvdh", false);
        ec2Service.deleteVolume("us-east-1", kept);
        volumesToClean.remove(kept);
        assertFalse(isBound(helper, keptLoop));
    }

    private String attachedVolume(Instance instance, String device) {
        String volumeId = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null)
                .getVolumeId();
        volumesToClean.add(volumeId);
        ec2Service.attachVolume("us-east-1", volumeId, instance.getInstanceId(), device);
        return volumeId;
    }

    private String loopOf(String helper, String volumeId) {
        String loop = execIn(helper, "losetup -j /volumes/" + volumeId + ".raw | cut -d: -f1").stdout().trim();
        assertTrue(loop.matches("/dev/loop[0-9]+"), loop);
        return loop;
    }

    private boolean isBound(String helper, String loop) {
        String device = loop.substring("/dev/".length());
        return execIn(helper, "test -e /sys/block/" + device + "/loop/backing_file").exitCode() == 0;
    }

    @Test
    void clearDeletesBackingFilesAndLeavesNoHelper() {
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());
        Volume unreported = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(unreported.getVolumeId());
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        // Another Floci's volume in the same storage. This one must not write it, as it remembers what it wrote.
        String otherFile = "/volumes/vol-other-" + UUID.randomUUID() + ".raw";
        assertEquals(0, execIn(helperName, "truncate -s 1M " + otherFile).exitCode());

        // EC2 names its volumes before a reset stops the containers.
        volumeBlockDeviceManager.stored(List.of(volume.getVolumeId()), List.of());
        volumeBlockDeviceManager.stopManagedContainers();
        volumeBlockDeviceManager.clear();

        assertTrue(lifecycleManager.findByName(helperName).isEmpty(),
                "A reset should end without a helper container");
        // The next volume operation recreates the helper, which shows the old file is gone.
        Volume next = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(next.getVolumeId());
        ContainerExec.Result wiped = execIn(helperName, "test -e /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(1, wiped.exitCode(), "The reset should have deleted the backing file");
        ContainerExec.Result forgotten = execIn(helperName, "test -e /volumes/" + unreported.getVolumeId() + ".raw");
        assertEquals(1, forgotten.exitCode(), "The reset should have deleted a file this Floci wrote and did not name");
        ContainerExec.Result kept = execIn(helperName, "test -e " + otherFile + " && rm " + otherFile);
        assertEquals(0, kept.exitCode(), "The reset should have left another Floci's file");
    }

    @Test
    void modifyVolumeUnattachedGrowsBackingFile() {
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result checkInitialSize = execIn(helperName, "stat -c %s /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkInitialSize.exitCode());
        assertEquals("1073741824", checkInitialSize.stdout().trim());

        VolumeModification mod = ec2Service.modifyVolume("us-east-1", volume.getVolumeId(), 3, null, null, null, null, false);
        assertNotNull(mod);
        assertEquals("completed", mod.getModificationState());

        ContainerExec.Result checkResizedSize = execIn(helperName, "stat -c %s /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkResizedSize.exitCode());
        assertEquals("3221225472", checkResizedSize.stdout().trim());
    }

    @Test
    void modifyVolumeRejectsSizeDecreaseLeavingBackingFileUntouched() {
        Volume volume = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 5, false, 3000, 125, null, null);
        volumesToClean.add(volume.getVolumeId());

        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result checkInitialSize = execIn(helperName, "stat -c %s /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkInitialSize.exitCode());
        assertEquals("5368709120", checkInitialSize.stdout().trim());

        AwsException ex = assertThrows(AwsException.class, () ->
                ec2Service.modifyVolume("us-east-1", volume.getVolumeId(), 3, null, null, null, null, false));
        assertEquals("InvalidParameterValue", ex.getErrorCode());

        ContainerExec.Result checkAfterSize = execIn(helperName, "stat -c %s /volumes/" + volume.getVolumeId() + ".raw");
        assertEquals(0, checkAfterSize.exitCode());
        assertEquals("5368709120", checkAfterSize.stdout().trim());
    }

    @Test
    void modifyVolumeRootVolumeUpdatesMetadataWithoutCreatingBackingFile() {
        Instance instance = createRunningTestInstance("root-resize");
        String rootVolId = instance.getRootVolumeId();
        assertNotNull(rootVolId);

        VolumeModification mod = ec2Service.modifyVolume("us-east-1", rootVolId, 16, null, null, null, null, false);
        assertNotNull(mod);
        assertEquals("completed", mod.getModificationState());
        assertEquals(16, mod.getTargetSize());

        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result checkFile = execIn(helperName, "test -f /volumes/" + rootVolId + ".raw");
        assertTrue(checkFile.exitCode() != 0);
    }

    @Test
    void modifyVolumeDataVolumeAttachedAtRootDeviceResizesBackingFile() {
        Instance instance = createRunningTestInstance("data-at-root");
        String rootVolId = instance.getRootVolumeId();
        assertNotNull(rootVolId);

        ec2Service.stopInstances("us-east-1", List.of(instance.getInstanceId()));
        await().atMost(Duration.ofSeconds(35)).until(() ->
                "stopped".equals(ec2Service.describeInstances("us-east-1", List.of(instance.getInstanceId()), Map.of())
                        .getFirst().getInstances().getFirst().getState().getName()));
        ec2Service.detachVolume("us-east-1", rootVolId, instance.getInstanceId(), instance.getRootDeviceName(), true);

        // Detached root volume is no longer attached as an instance root volume; resizing it creates
        // and expands its backing raw file so it can be reattached as a data volume.
        VolumeModification rootMod = ec2Service.modifyVolume("us-east-1", rootVolId, 12, null, null, null, null, false);
        assertNotNull(rootMod);
        assertEquals("completed", rootMod.getModificationState());
        assertEquals(12, rootMod.getTargetSize());

        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result checkRootFile = execIn(helperName, "stat -c %s /volumes/" + rootVolId + ".raw");
        assertEquals(0, checkRootFile.exitCode());
        assertEquals("12884901888", checkRootFile.stdout().trim());
        volumesToClean.add(rootVolId);
        syntheticRootVolumesToClean.remove(rootVolId);

        Volume dataVol = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 5, false, 3000, 125, null, null);
        volumesToClean.add(dataVol.getVolumeId());

        ec2Service.attachVolume("us-east-1", dataVol.getVolumeId(), instance.getInstanceId(), instance.getRootDeviceName());

        VolumeModification mod = ec2Service.modifyVolume("us-east-1", dataVol.getVolumeId(), 10, null, null, null, null, false);
        assertNotNull(mod);
        assertEquals("completed", mod.getModificationState());
        assertEquals(10, mod.getTargetSize());

        ContainerExec.Result checkFile = execIn(helperName, "stat -c %s /volumes/" + dataVol.getVolumeId() + ".raw");
        assertEquals(0, checkFile.exitCode());
        assertEquals("10737418240", checkFile.stdout().trim());
    }

    @Test
    void aVolumeMadeFromASnapshotHasTheDataTheVolumeHadWhenTheSnapshotWasTaken() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Instance instance = createRunningTestInstance(suffix);
        String guest = instance.getDockerContainerId();
        Volume source = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToClean.add(source.getVolumeId());
        ec2Service.attachVolume("us-east-1", source.getVolumeId(), instance.getInstanceId(), "/dev/xvdf");
        ContainerExec.Result written = execIn(guest, "mkfs.ext4 -F /dev/xvdf && mkdir -p /mnt/src"
                + " && mount /dev/xvdf /mnt/src && echo 'snapshot-payload' > /mnt/src/data.txt && umount /mnt/src");
        assertEquals(0, written.exitCode(), written.summary());

        String snapshotId = ec2Service.createSnapshot("us-east-1", source.getVolumeId(), null, List.of(), false)
                .getSnapshotId();
        ec2Service.awaitEbsDataCopies();
        assertEquals("completed", snapshot(snapshotId).getState());
        // The volume changes after the snapshot; a volume made from the snapshot keeps what it held.
        ContainerExec.Result changed = execIn(guest, "mount /dev/xvdf /mnt/src"
                + " && echo 'changed-after-snapshot' > /mnt/src/data.txt && umount /mnt/src");
        assertEquals(0, changed.exitCode(), changed.summary());

        Volume restored = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 2, false, 3000, 125,
                snapshotId, null);
        volumesToClean.add(restored.getVolumeId());
        assertEquals("creating", restored.getState());
        ec2Service.awaitEbsDataCopies();
        assertEquals("available", volume(restored.getVolumeId()).getState());
        ec2Service.attachVolume("us-east-1", restored.getVolumeId(), instance.getInstanceId(), "/dev/xvdg");

        ContainerExec.Result size = execIn(guest, "blockdev --getsize64 /dev/xvdg");
        assertEquals("2147483648", size.stdout().trim(), size.summary());
        ContainerExec.Result read = execIn(guest, "mkdir -p /mnt/restored && mount /dev/xvdg /mnt/restored"
                + " && cat /mnt/restored/data.txt && umount /mnt/restored");
        assertEquals(0, read.exitCode(), read.summary());
        assertEquals("snapshot-payload", read.stdout().trim());

        // The snapshot's file is the GiB compressed, and the volume made from it is sparse: its unused space costs
        // nothing in either.
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        String snapshotFile = "/volumes/snapshots/" + snapshotId + ".raw.zst";
        ContainerExec.Result compressed = execIn(helperName, "stat -c %s " + snapshotFile);
        assertEquals(0, compressed.exitCode(), compressed.summary());
        assertTrue(Long.parseLong(compressed.stdout().trim()) < 32L << 20,
                "a 1 GiB file system with one file should compress to far less: " + compressed.stdout());
        ContainerExec.Result allocated = execIn(helperName,
                "echo $(( $(stat -c '%b * %B' /volumes/" + restored.getVolumeId() + ".raw) ))");
        assertEquals(0, allocated.exitCode(), allocated.summary());
        assertTrue(Long.parseLong(allocated.stdout().trim()) < 256L << 20,
                "the restored 2 GiB volume should be sparse: " + allocated.stdout());

        // A copy of the snapshot gives a volume the same data.
        String copyId = ec2Service.copySnapshot("us-east-1", "us-east-1", snapshotId, null, false, List.of(), false)
                .getSnapshotId();
        ec2Service.awaitEbsDataCopies();
        assertEquals("completed", snapshot(copyId).getState());
        Volume fromCopy = ec2Service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 3000, 125,
                copyId, null);
        volumesToClean.add(fromCopy.getVolumeId());
        ec2Service.awaitEbsDataCopies();
        ec2Service.attachVolume("us-east-1", fromCopy.getVolumeId(), instance.getInstanceId(), "/dev/xvdh");
        ContainerExec.Result readCopy = execIn(guest, "mkdir -p /mnt/copy && mount /dev/xvdh /mnt/copy"
                + " && cat /mnt/copy/data.txt && umount /mnt/copy");
        assertEquals(0, readCopy.exitCode(), readCopy.summary());
        assertEquals("snapshot-payload", readCopy.stdout().trim());

        ec2Service.deleteSnapshot("us-east-1", snapshotId, false);
        ec2Service.deleteSnapshot("us-east-1", copyId, false);
        ContainerExec.Result deleted = execIn(helperName, "test ! -e " + snapshotFile
                + " && test ! -e /volumes/snapshots/" + copyId + ".raw.zst");
        assertEquals(0, deleted.exitCode(), "DeleteSnapshot should delete the snapshot's data");
    }

    private Snapshot snapshot(String snapshotId) {
        return ec2Service.describeSnapshots("us-east-1", List.of(snapshotId), List.of(), Map.of()).getFirst();
    }

    private Volume volume(String volumeId) {
        return ec2Service.describeVolumes("us-east-1", List.of(volumeId), Map.of()).getFirst();
    }

    private ContainerExec.Result execIn(String containerIdOrName, String command) {
        try {
            return ContainerExec.runMerged(dockerClient, containerIdOrName, new String[]{"sh", "-c", command}, 30);
        } catch (RuntimeException e) {
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
    }
}
