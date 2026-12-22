package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/**
 * A data volume a launch creates is a raw block device in a privileged instance container, which the operator
 * allows with {@code floci.services.ec2.allow-privileged-instances}. An unprivileged guest gets raw volumes as
 * metadata only, so this case runs under the privileged raw-device profile rather than the shared one of
 * {@link Ec2VolumeBlockDeviceDockerNightlyIntegrationTest}.
 */
@QuarkusTest
@TestProfile(Ec2RetainedVolumeDockerIntegrationTest.RawDeviceProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class Ec2RawLaunchVolumeDockerNightlyIntegrationTest {

    @Inject
    Ec2Service ec2Service;

    @Inject
    DockerClient dockerClient;

    @InjectMock
    AmiImageResolver images;

    @BeforeEach
    void checkPrerequisites() {
        Assumptions.assumeTrue(isDockerAvailable(),
                "Docker daemon must be available for EC2 volume block device tests");
    }

    private boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception e) {
            return false;
        }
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

    private ContainerExec.Result execIn(String containerIdOrName, String command) {
        try {
            return ContainerExec.runMerged(dockerClient, containerIdOrName, new String[]{"sh", "-c", command}, 30);
        } catch (RuntimeException e) {
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
    }
}
