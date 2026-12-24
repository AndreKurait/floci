package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/**
 * A data volume a launch creates is a raw block device in a privileged instance container, which the operator
 * allows with {@code floci.services.ec2.allow-privileged-instances}. An unprivileged guest gets raw volumes as
 * metadata only, so these cases run under the privileged raw-device profile rather than the shared one of
 * {@link Ec2VolumeBlockDeviceDockerNightlyIntegrationTest}. That holds for a volume a launch makes from a
 * snapshot as for an empty one: its data is in the block device by the time the instance runs.
 */
@QuarkusTest
@TestProfile(Ec2RetainedVolumeDockerIntegrationTest.RawDeviceProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class Ec2RawLaunchVolumeDockerNightlyIntegrationTest {

    @Inject
    Ec2Service ec2Service;

    @Inject
    DockerClient dockerClient;

    @Inject
    EmulatorConfig config;

    @InjectMock
    AmiImageResolver images;

    private static final Logger LOG = Logger.getLogger(Ec2RawLaunchVolumeDockerNightlyIntegrationTest.class);

    private static final String REGION = "us-east-1";

    private final List<String> volumesToDelete = new ArrayList<>();
    private final List<String> instancesToTerminate = new ArrayList<>();
    private final List<String> snapshotsToDelete = new ArrayList<>();

    @BeforeEach
    void checkPrerequisites() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for EC2 volume block device tests");
    }

    @AfterEach
    void cleanup() {
        for (String volumeId : volumesToDelete) {
            try {
                for (VolumeAttachment attachment : ec2Service.describeVolumes(REGION, List.of(volumeId), Map.of())
                        .getFirst().getAttachments()) {
                    ec2Service.detachVolume(REGION, volumeId, attachment.getInstanceId(), attachment.getDevice(), true);
                }
                ec2Service.deleteVolume(REGION, volumeId);
            } catch (RuntimeException e) {
                LOG.debugv("Ignoring volume error during test cleanup: {0}", e.getMessage());
            }
        }
        volumesToDelete.clear();
        for (String instanceId : instancesToTerminate) {
            try {
                ec2Service.terminateInstances(REGION, List.of(instanceId));
            } catch (RuntimeException e) {
                LOG.debugv("Ignoring terminate instance error during test cleanup: {0}", e.getMessage());
            }
        }
        instancesToTerminate.clear();
        for (String snapshotId : snapshotsToDelete) {
            try {
                ec2Service.deleteSnapshot(REGION, snapshotId, false);
            } catch (RuntimeException e) {
                LOG.debugv("Ignoring snapshot error during test cleanup: {0}", e.getMessage());
            }
        }
        snapshotsToDelete.clear();
    }

    @Test
    void volumeALaunchCreatesIsABlockDeviceByTheTimeTheInstanceRuns() {
        when(images.resolveImage("ami-alpine")).thenReturn(ResolvedAmiImage.minimal("alpine:3.21"));
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeSize(1);
        ebs.setDeleteOnTermination(true);
        LaunchTemplateData.BlockDeviceMapping data = new LaunchTemplateData.BlockDeviceMapping();
        data.setDeviceName("/dev/sdf");
        data.setEbs(ebs);
        Instance instance = ec2Service.runInstances("us-east-1", "ami-alpine", "t3.micro", 1, 1, null, List.of(),
                null, null, List.of(), null, null, null, null, 0, null, null, null, null, false, null, null,
                List.of(data), false, null, null).getInstances().getFirst();
        try {
            ec2Service.awaitContainerLaunch(instance);

            ContainerExec.Result checkDev = execIn(instance.getDockerContainerId(), "test -b /dev/sdf || test -L /dev/sdf");
            assertEquals(0, checkDev.exitCode(), "Block device should exist once the instance runs: " + checkDev.summary());
        } finally {
            ec2Service.terminateInstances("us-east-1", List.of(instance.getInstanceId()));
        }
    }

    @Test
    void aVolumeALaunchMakesFromASnapshotHasItsDataByTheTimeTheInstanceRuns() throws Exception {
        when(images.resolveImage("ami-alpine")).thenReturn(ResolvedAmiImage.minimal("alpine:3.21"));
        Volume source = ec2Service.createVolume(REGION, "us-east-1a", "gp3", 1, false, 3000, 125, null, null);
        volumesToDelete.add(source.getVolumeId());
        // Raw, into the volume's backing file, which a snapshot copies: the launched instance may not mount.
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        ContainerExec.Result written = execIn(helperName, "printf launch-payload | dd of=/volumes/"
                + source.getVolumeId() + ".raw bs=1 seek=1048576 conv=notrunc 2>/dev/null");
        assertEquals(0, written.exitCode(), written.summary());
        String snapshotId = ec2Service.createSnapshot(REGION, source.getVolumeId(), null, List.of(), false)
                .getSnapshotId();
        snapshotsToDelete.add(snapshotId);
        ec2Service.awaitEbsDataCopies();

        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setSnapshotId(snapshotId);
        ebs.setDeleteOnTermination(true);
        LaunchTemplateData.BlockDeviceMapping data = new LaunchTemplateData.BlockDeviceMapping();
        data.setDeviceName("/dev/sdf");
        data.setEbs(ebs);
        Instance instance = ec2Service.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1, null, List.of(),
                null, null, List.of(), null, null, null, null, 0, null, null, null, null, false, null, null,
                List.of(data), false, null, null).getInstances().getFirst();
        instancesToTerminate.add(instance.getInstanceId());
        ec2Service.awaitContainerLaunch(instance);

        ContainerExec.Result device = execIn(instance.getDockerContainerId(), "test -b /dev/sdf || test -L /dev/sdf");
        assertEquals(0, device.exitCode(), "Block device should exist once the instance runs: " + device.summary());
        // Read from the backing file the device is bound to: the instance's own user may not open the device.
        String launched = ec2Service.describeVolumes(REGION, null, Map.of()).stream()
                .filter(volume -> volume.getAttachments().stream().anyMatch(attachment ->
                        instance.getInstanceId().equals(attachment.getInstanceId())
                                && "/dev/sdf".equals(attachment.getDevice())))
                .map(Volume::getVolumeId).findFirst().orElseThrow();
        ContainerExec.Result read = execIn(helperName,
                "dd if=/volumes/" + launched + ".raw bs=1 skip=1048576 count=14 2>/dev/null");
        assertEquals(0, read.exitCode(), read.summary());
        assertEquals("launch-payload", read.stdout().trim());
    }

    private ContainerExec.Result execIn(String containerIdOrName, String command) {
        try {
            return ContainerExec.runMerged(dockerClient, containerIdOrName, new String[]{"sh", "-c", command}, 30);
        } catch (RuntimeException e) {
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
    }
}
