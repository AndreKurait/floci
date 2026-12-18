package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksRealWorkerProfile;
import io.floci.aws.testing.GuestAgentExec;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An EBS volume in guest VMs, as on EC2: attached to a running guest it appears there as a disk with the volume's ID,
 * holds a file system the guest makes, disappears on detach, and carries its data to another guest. It is served by an
 * NBD helper with no capability on the instance's own loopback, which is gone once the volume is detached. Every guest
 * command runs in the guest through its agent.
 */
@QuarkusTest
@TestProfile(EksRealWorkerProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Its profile needs the private worker harness's properties, which only that harness sets: without them the class is
// skipped, never failed, so the hosted nightly selection stays green.
@EnabledIfSystemProperty(named = "eks.worker.integration.namespace", matches = ".+")
class Ec2GuestVmEbsVolumeDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String IMAGE_PROPERTY = "eks.worker.integration.guest-vm-image";
    private static final String DEFAULT_IMAGE = "ami-0f10c1e0a12023364";

    /**
     * Ready once systemd finished booting, running or degraded: a guest launched without EKS user data has nodeadm's
     * units failed (no NodeConfig to read), as an EKS AMI does on EC2, which leaves it degraded, not unready.
     */
    private static final String GUEST_BOOTED = "state=$(systemctl is-system-running --wait 2>/dev/null || true);"
            + " case \"$state\" in running|degraded) echo ready;; *) echo \"$state\";; esac";

    @Inject DockerClient dockerClient;
    @Inject Ec2Service ec2;
    @Inject EmulatorConfig config;

    private final List<String> instances = new ArrayList<>();
    private String volumeId;
    private String vpc;
    private String subnet;

    @BeforeEach
    void requireRealBackends() {
        assertTrue(DockerAvailability.answers(dockerClient), "The guest VM check requires its owned Docker proxy");
        assertFalse(config.services().ec2().mock());
        assertTrue(ContainerStorageHelper.isNamedVolumeMode(config), "Guest VM volumes live in named volumes");
    }

    @AfterEach
    void removeOwnedResources() {
        assertAll("guest VM volume cleanup",
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (!instances.isEmpty()) {
                        ec2.terminateInstances(REGION, instances);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (volumeId != null) {
                        await("the volume is released").atMost(Duration.ofMinutes(3)).ignoreExceptions()
                                .until(() -> {
                                    ec2.deleteVolume(REGION, volumeId);
                                    return true;
                                });
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (subnet != null) {
                        await("the guest VMs release their subnet").atMost(Duration.ofMinutes(3)).ignoreExceptions()
                                .until(() -> {
                                    ec2.deleteSubnet(REGION, subnet);
                                    return true;
                                });
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (vpc != null) {
                        ec2.deleteVpc(REGION, vpc);
                    }
                }));
    }

    @Test
    void aVolumeIsAGuestsDiskByItsIdKeepsItsDataAndMovesToAnotherGuest() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            vpc = ec2.createVpc(REGION, "10.206.0.0/16", false).getVpcId();
            subnet = ec2.createSubnet(REGION, vpc, "10.206.1.0/24", "us-east-1a").getSubnetId();
        });
        String first = launch();
        String second = launch();
        awaitGuest(first);
        awaitGuest(second);
        volumeId = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.createVolume(REGION, "us-east-1a", "gp3", 1, false,
                0, null, null, List.of())).getVolumeId();
        String disk = "/dev/disk/by-id/virtio-" + volumeId.replace("-", "");
        String token = UUID.randomUUID().toString();

        attach(first);
        await("the guest sees the volume by its ID").atMost(Duration.ofMinutes(1)).ignoreExceptions()
                .until(() -> guest(first, "test -b " + disk + " && echo present").equals("present"));
        assertNbdHelperIsUnprivilegedOnTheGuestsLoopback(first);
        guest(first, "mkfs.ext4 -q " + disk + " && mkdir -p /mnt/v && mount " + disk + " /mnt/v && printf '%s' '"
                + token + "' > /mnt/v/marker && umount /mnt/v");
        detach();
        await("the disk leaves the guest").atMost(Duration.ofMinutes(1))
                .until(() -> guest(first, "test -e " + disk + " && echo present || echo gone").equals("gone"));
        assertThrows(NotFoundException.class, () -> dockerClient.inspectContainerCmd(nbdHelperName()).exec(),
                "the detached volume's NBD helper is gone");

        attach(second);
        await("the second guest sees the volume").atMost(Duration.ofMinutes(1)).ignoreExceptions()
                .until(() -> guest(second, "test -b " + disk + " && echo present").equals("present"));
        assertEquals(token, guest(second, "mkdir -p /mnt/v && mount " + disk + " /mnt/v && cat /mnt/v/marker; umount /mnt/v"));
        detach();
        assertThrows(NotFoundException.class, () -> dockerClient.inspectContainerCmd(nbdHelperName()).exec());

        // A volume a launch maps beyond the root is the guest's disk once it runs (G4c-2).
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeSize(1);
        ebs.setDeleteOnTermination(true);
        LaunchTemplateData.BlockDeviceMapping data = new LaunchTemplateData.BlockDeviceMapping();
        data.setDeviceName("/dev/sdg");
        data.setEbs(ebs);
        String third = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.runInstances(REGION,
                System.getProperty(IMAGE_PROPERTY, DEFAULT_IMAGE), "t3.small", 1, 1, null, List.of(), subnet, null,
                List.of(), null, null, null, null, 0, null, null, null, null, false, null, null, List.of(data), false,
                null, null).getInstances().getFirst().getInstanceId());
        instances.add(third);
        awaitGuest(third);
        String launched = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.describeVolumes(REGION, List.of(), Map.of()))
                .stream().filter(volume -> volume.getAttachments().stream().anyMatch(attachment ->
                        third.equals(attachment.getInstanceId()) && "/dev/sdg".equals(attachment.getDevice())))
                .findFirst().orElseThrow().getVolumeId();
        await("the launched guest sees its data volume").atMost(Duration.ofMinutes(1)).ignoreExceptions()
                .until(() -> guest(third, "test -b /dev/disk/by-id/virtio-" + launched.replace("-", "")
                        + " && echo present").equals("present"));
    }

    private void assertNbdHelperIsUnprivilegedOnTheGuestsLoopback(String instanceId) {
        InspectContainerResponse helper = dockerClient.inspectContainerCmd(nbdHelperName()).exec();
        InspectContainerResponse guest = dockerClient.inspectContainerCmd(current(instanceId).getDockerContainerId())
                .exec();
        assertEquals(guest.getHostConfig().getNetworkMode(), helper.getHostConfig().getNetworkMode());
        assertEquals("65534:65534", helper.getConfig().getUser());
        assertTrue(Arrays.stream(helper.getHostConfig().getCapDrop()).anyMatch(cap -> "ALL".equals(cap.name())));
        assertTrue(helper.getHostConfig().getCapAdd() == null || helper.getHostConfig().getCapAdd().length == 0);
        assertFalse(Boolean.TRUE.equals(helper.getHostConfig().getPrivileged()));
        assertTrue(helper.getHostConfig().getDevices() == null || helper.getHostConfig().getDevices().length == 0);
        assertTrue(helper.getHostConfig().getPortBindings() == null
                || helper.getHostConfig().getPortBindings().getBindings().isEmpty());
        assertTrue(helper.getHostConfig().getSecurityOpts().contains("no-new-privileges:true"));
        assertTrue(helper.getMounts().stream().allMatch(mount -> mount.getName() != null),
                "only named volumes are mounted");
    }

    private String nbdHelperName() {
        return ContainerStorageHelper.resourceName(config, "ec2", null, volumeId + "-nbd");
    }

    private void attach(String instanceId) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> ec2.attachVolume(REGION, volumeId, instanceId, "/dev/sdf"));
    }

    private void detach() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> ec2.detachVolume(REGION, volumeId, null, null, false));
    }

    private String launch() {
        String id = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.runInstances(REGION,
                System.getProperty(IMAGE_PROPERTY, DEFAULT_IMAGE), "t3.small", 1, 1, null, null, subnet, null,
                List.of(), null, null).getInstances().getFirst().getInstanceId());
        instances.add(id);
        return id;
    }

    private void awaitGuest(String instanceId) {
        await("the guest VM runs").atMost(Duration.ofMinutes(2))
                .until(() -> "running".equals(current(instanceId).getState().getName()));
        await("the guest's agent answers").atMost(Duration.ofMinutes(5)).ignoreExceptions()
                .until(() -> "ready".equals(guest(instanceId,
                        GUEST_BOOTED)));
        assertTrue(GuestAgentExec.addressesGuest(dockerClient, current(instanceId).getDockerContainerId()));
    }

    private Instance current(String instanceId) {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> ec2.findInstanceForAccount(ACCOUNT, REGION, instanceId).orElseThrow());
    }

    private String guest(String instanceId, String script) {
        String container = current(instanceId).getDockerContainerId();
        ContainerExec.Result result = ContainerExec.run(dockerClient, container,
                GuestAgentExec.inGuest(new String[]{"sh", "-ec", script}, 60), 70).throwIfTimedOut(container);
        assertEquals(0, result.exitCode(), result::summary);
        return result.stdout().trim();
    }
}
