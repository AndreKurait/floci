package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.ReplaceRootVolumeTask;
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
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CreateImage, root volume replacement and stop on a guest VM, as on EC2. The capture is taken with the guest's file
 * systems frozen through its agent and thawed after, and an instance launched from the AMI boots the captured disk under
 * its own identity, cloud-init having rerun its per-instance modules. A replaced root is the AMI's fresh disk under the
 * same instance. A stop lets the guest power down: its emulator exits by itself rather than being killed. Every guest
 * command runs in the guest through its agent.
 */
@QuarkusTest
@TestProfile(EksRealWorkerProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Its profile needs the private worker harness's properties, which only that harness sets: without them the class is
// skipped, never failed, so the hosted nightly selection stays green.
@EnabledIfSystemProperty(named = "eks.worker.integration.namespace", matches = ".+")
class Ec2GuestVmCaptureAndRootReplacementDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String IMAGE_PROPERTY = "eks.worker.integration.guest-vm-image";
    private static final String DEFAULT_IMAGE = "ami-0f10c1e0a12023364";
    private static final String MARKER = "/var/lib/floci-capture-marker";
    private static final String HOST_KEY = "cut -d' ' -f2 /etc/ssh/ssh_host_ed25519_key.pub";
    private static final String CLOUD_INIT_INSTANCE = "cloud-init query instance_id";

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
    private String amiId;
    private String vpc;
    private String subnet;

    @BeforeEach
    void requireRealBackends() {
        assertTrue(DockerAvailability.answers(dockerClient), "The guest VM check requires its owned Docker proxy");
        assertFalse(config.services().ec2().mock());
    }

    @AfterEach
    void removeOwnedResources() {
        assertAll("guest VM cleanup",
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (!instances.isEmpty()) {
                        ec2.terminateInstances(REGION, instances);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (amiId != null) {
                        ec2.deregisterImage(REGION, amiId, true);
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
    void aGuestVmIsCapturedFrozenReplacedFreshAndStoppedByItsOwnPowerDown() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            vpc = ec2.createVpc(REGION, "10.205.0.0/16", false).getVpcId();
            subnet = ec2.createSubnet(REGION, vpc, "10.205.1.0/24", "us-east-1a").getSubnetId();
        });
        String source = launch(System.getProperty(IMAGE_PROPERTY, DEFAULT_IMAGE));
        awaitGuest(source);
        String token = UUID.randomUUID().toString();
        // Written without a sync: the freeze is what flushes it into the captured disk.
        guest(source, "printf '%s' '" + token + "' > " + MARKER);
        String sourceHostKey = guest(source, HOST_KEY);

        // CreateImage without NoReboot: the source keeps running, thawed.
        Image image = RequestScopes.callAs(ACCOUNT, REGION,
                () -> ec2.createImage(REGION, source, "guest-vm-capture-" + token, "G4b", false));
        amiId = image.getImageId();
        await("the AMI is available").atMost(Duration.ofMinutes(10)).until(() -> "available".equals(
                RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.describeImages(REGION, List.of(amiId), null))
                        .getFirst().getState()));
        assertEquals("running", current(source).getState().getName());
        assertEquals("thawed", emulator(source, GuestAgentExec.CLIENT, "--fsfreeze", "status"));
        guest(source, "touch /var/tmp/floci-written-after-capture");

        // An instance from the AMI boots the captured disk under its own identity.
        String copy = launch(amiId);
        awaitGuest(copy);
        assertEquals(token, guest(copy, "cat " + MARKER));
        assertEquals(copy, guest(copy, CLOUD_INIT_INSTANCE));
        assertNotEquals(sourceHostKey, guest(copy, HOST_KEY), "cloud-init made the new instance its own host keys");

        // A replaced root is the source AMI's fresh disk, under the same instance, interface and address.
        Instance before = current(source);
        ReplaceRootVolumeTask task = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.createReplaceRootVolumeTask(
                REGION, source, null, null, false, null, List.of(), false));
        await("the root volume is replaced").atMost(Duration.ofMinutes(5)).until(() -> "succeeded".equals(
                RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.describeReplaceRootVolumeTasks(REGION,
                        List.of(task.getReplaceRootVolumeTaskId()), null, null, null)).items().getFirst()
                        .getTaskState()));
        awaitGuest(source);
        Instance after = current(source);
        assertNotEquals(before.getDockerContainerId(), after.getDockerContainerId());
        assertEquals(before.getPrivateIpAddress(), after.getPrivateIpAddress());
        assertEquals(before.getNetworkInterfaces().getFirst().getNetworkInterfaceId(),
                after.getNetworkInterfaces().getFirst().getNetworkInterfaceId());
        assertEquals("absent", guest(source, "[ -e " + MARKER + " ] && echo present || echo absent"));
        assertEquals(source, guest(source, CLOUD_INIT_INSTANCE));

        // A stop lets the guest power down: its emulator exits 0 by itself, never killed at the stop budget.
        String container = after.getDockerContainerId();
        RequestScopes.runAs(ACCOUNT, REGION, () -> ec2.stopInstances(REGION, List.of(source)));
        await("the guest VM stops").atMost(Duration.ofMinutes(3))
                .until(() -> "stopped".equals(current(source).getState().getName()));
        InspectContainerResponse.ContainerState state = dockerClient.inspectContainerCmd(container).exec().getState();
        assertFalse(Boolean.TRUE.equals(state.getRunning()));
        assertEquals(0L, state.getExitCodeLong(), "the emulator exited after the guest powered down");
        assertFalse(Boolean.TRUE.equals(state.getOOMKilled()));
    }

    private String launch(String image) {
        String id = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.runInstances(REGION, image, "t3.small", 1, 1,
                null, null, subnet, null, List.of(), null, null).getInstances().getFirst().getInstanceId());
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

    /** A command of the guest's emulator container itself: here, its guest-agent client. */
    private String emulator(String instanceId, String... command) {
        String container = current(instanceId).getDockerContainerId();
        ContainerExec.Result result = ContainerExec.run(dockerClient, container, command, 40)
                .throwIfTimedOut(container);
        assertEquals(0, result.exitCode(), result::summary);
        return result.stdout().trim();
    }
}
