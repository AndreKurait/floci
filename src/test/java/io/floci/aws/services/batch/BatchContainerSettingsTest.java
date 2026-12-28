package io.floci.aws.services.batch;

import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchResourceRequirement;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsEfsVolumes;
import io.floci.aws.services.efs.EfsClientAccess;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.PosixUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class BatchContainerSettingsTest {

    private static final EcsEfsVolumes.Task TASK = new EcsEfsVolumes.Task("000000000000", "us-east-1", null,
            () -> null);

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final BatchContainerProperties container = new BatchContainerProperties();
    private final ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
    private final EfsService efs = mock(EfsService.class);
    private EmulatorConfig.BatchServiceConfig batch;

    @BeforeEach
    void theOperatorAllowsNothingOfTheHost() {
        batch = mock(EmulatorConfig.BatchServiceConfig.class);
        when(batch.hostVolumeRoots()).thenReturn(Optional.empty());
        when(config.services().batch()).thenReturn(batch);
        // What the operator allows ECS tasks says nothing about jobs.
        when(config.services().ecs().allowUnsafeHostVolumes()).thenReturn(true);
        when(config.services().ecs().allowPrivilegedContainers()).thenReturn(true);
    }

    @Test
    void theContainerGetsItsUserLimitsAndLinuxParameters() {
        container.setUser("1000:1000");
        container.setReadonlyRootFilesystem(true);
        container.setUlimits(List.of(Map.of("name", "nofile", "softLimit", 1024, "hardLimit", 4096)));
        container.setLinuxParameters(Map.of("initProcessEnabled", true, "sharedMemorySize", 64, "maxSwap", 256,
                "swappiness", 10, "tmpfs", List.of(Map.of("containerPath", "/scratch", "size", 32,
                        "mountOptions", List.of("noexec")))));

        apply(requirement("MEMORY", "512"), requirement("VCPU", "2"));

        verify(builder).withUser("1000:1000");
        verify(builder).withReadonlyRootfs();
        verify(builder).withUlimit("nofile", 1024, 4096);
        verify(builder).withInit();
        verify(builder).withShmSizeBytes(64L * 1024 * 1024);
        verify(builder).withMemorySwapBytes((512L + 256) * 1024 * 1024);
        verify(builder).withMemorySwappiness(10);
        verify(builder).withTmpfs("/scratch", "noexec,size=32m");
        verify(builder).withMemoryMb(512);
        verify(builder).withCpuShares(2048);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void aContainerWithNoSettingsIsLeftAsItIs() {
        container.setPrivileged(false);
        container.setReadonlyRootFilesystem(false);

        apply();
        settings().apply(builder, "job-1", TASK, null, null);

        verifyNoInteractions(builder);
    }

    @ParameterizedTest
    @CsvSource({"0.25, 256", "1, 1024", "16, 16384", "0.001, 2"})
    void eachVcpuIs1024CpuShares(String vcpus, int shares) {
        apply(requirement("VCPU", vcpus));

        verify(builder).withCpuShares(shares);
    }

    @Test
    void theContainersOwnVcpusAndMemoryCountWhereNoRequirementNamesThem() {
        container.setVcpus(4);
        container.setMemory(1024);

        apply(requirement("GPU", "1"));

        verify(builder).withCpuShares(4096);
        verify(builder).withMemoryMb(1024);
    }

    @Test
    void aRequirementStandsBeforeTheContainersOwnVcpusAndMemory() {
        container.setVcpus(4);
        container.setMemory(1024);

        apply(requirement("VCPU", "1"), requirement("MEMORY", "256"));

        verify(builder).withCpuShares(1024);
        verify(builder).withMemoryMb(256);
    }

    @Test
    void aRequirementThatIsNoNumberSetsNoLimit() {
        apply(requirement("VCPU", "many"), requirement("MEMORY", "lots"));

        verify(builder, never()).withCpuShares(anyInt());
        verify(builder, never()).withMemoryMb(anyInt());
    }

    @Test
    void aPrivilegedContainerNeedsTheOperatorsLeave() {
        container.setPrivileged(true);

        AwsException refused = assertThrows(AwsException.class, this::apply);

        assertTrue(refused.getMessage().contains("FLOCI_SERVICES_BATCH_ALLOW_PRIVILEGED_CONTAINERS"),
                refused.getMessage());
        verify(builder, never()).withPrivileged(true);

        when(batch.allowPrivilegedContainers()).thenReturn(true);
        apply();
        verify(builder).withPrivileged(true);
    }

    @Test
    void capabilitiesAreNoParameterOfAJobAndAreNotGiven() {
        container.setLinuxParameters(Map.of("capabilities", Map.of("add", List.of("SYS_ADMIN"))));

        apply();

        verifyNoInteractions(builder);
    }

    @Test
    void aHostPathOfAVolumeNeedsTheOperatorsLeave() {
        container.setVolumes(List.of(Map.of("name", "data", "host", Map.of("sourcePath", "/srv/jobs/data"))));
        container.setMountPoints(List.of(Map.of("sourceVolume", "data", "containerPath", "/data"),
                Map.of("sourceVolume", "data", "containerPath", "/input", "readOnly", true)));

        AwsException refused = assertThrows(AwsException.class, this::apply);

        assertTrue(refused.getMessage().contains("floci.services.batch.host-volume-roots"
                + " (FLOCI_SERVICES_BATCH_HOST_VOLUME_ROOTS)"), refused.getMessage());
        assertTrue(refused.getMessage().contains("FLOCI_SERVICES_BATCH_ALLOW_UNSAFE_HOST_VOLUMES"),
                refused.getMessage());
        verifyNoInteractions(builder);

        when(batch.hostVolumeRoots()).thenReturn(Optional.of(List.of("/srv/other")));
        assertThrows(AwsException.class, this::apply);

        when(batch.hostVolumeRoots()).thenReturn(Optional.of(List.of("/srv/jobs")));
        apply();
        verify(builder).withBind("/srv/jobs/data", "/data");
        verify(builder).withReadOnlyBind("/srv/jobs/data", "/input");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/srv/../etc", "/var/run/docker.sock", "/var/run", "relative"})
    void somePathsOfTheHostAreNeverMounted(String sourcePath) {
        when(batch.allowUnsafeHostVolumes()).thenReturn(true);
        container.setVolumes(List.of(Map.of("name", "data", "host", Map.of("sourcePath", sourcePath))));
        container.setMountPoints(List.of(Map.of("sourceVolume", "data", "containerPath", "/data")));

        assertThrows(AwsException.class, this::apply);

        verifyNoInteractions(builder);
    }

    @Test
    void aDeviceNeedsTheOperatorsLeaveAsAHostPathDoes() {
        container.setLinuxParameters(Map.of("devices", List.of(Map.of("hostPath", "/dev/fuse"))));

        AwsException refused = assertThrows(AwsException.class, this::apply);

        assertTrue(refused.getMessage().startsWith("linuxParameters.devices[].hostPath is rejected"),
                refused.getMessage());
        verifyNoInteractions(builder);

        when(batch.hostVolumeRoots()).thenReturn(Optional.of(List.of("/dev/fuse")));
        apply();
        verify(builder).withDevice("/dev/fuse", "/dev/fuse", "rwm");
    }

    @Test
    void aVolumeWithoutAHostPathIsDockersOwnAndGoesWithTheContainer() {
        container.setVolumes(List.of(Map.of("name", "scratch"), Map.of("name", "empty", "host", Map.of())));
        container.setMountPoints(List.of(Map.of("sourceVolume", "scratch", "containerPath", "/scratch"),
                Map.of("sourceVolume", "empty", "containerPath", "/empty", "readOnly", true)));

        apply();

        verify(builder).withMount(new Mount().withType(MountType.VOLUME).withTarget("/scratch"));
        verify(builder).withTmpfs("/empty", "ro");
    }

    @Test
    void oneDockerVolumeAtTwoPathsFailsRatherThanBeingTwoVolumes() {
        container.setVolumes(List.of(Map.of("name", "scratch")));
        container.setMountPoints(List.of(Map.of("sourceVolume", "scratch", "containerPath", "/a"),
                Map.of("sourceVolume", "scratch", "containerPath", "/b")));

        AwsException refused = assertThrows(AwsException.class, this::apply);

        assertTrue(refused.getMessage().contains("Volume scratch"), refused.getMessage());
    }

    /** The volume is the one that a task of Amazon ECS gets for the same configuration, so the two share its files. */
    @Test
    void aFileSystemIsMountedAsForATask() {
        AccessPointDescription accessPoint = new AccessPointDescription();
        accessPoint.setAccessPointId("fsap-1");
        accessPoint.setFileSystemId("fs-2");
        PosixUser owner = new PosixUser();
        owner.setUid(1000L);
        owner.setGid(1001L);
        accessPoint.setPosixUser(owner);
        when(efs.describeAccessPoints("us-east-1", null, "fsap-1")).thenReturn(List.of(accessPoint));
        container.setVolumes(List.of(
                Map.of("name", "shared", "efsVolumeConfiguration", Map.of("fileSystemId", "fs-1",
                        "rootDirectory", "/data")),
                Map.of("name", "point", "efsVolumeConfiguration", Map.of("fileSystemId", "fs-2",
                        "transitEncryption", "ENABLED", "authorizationConfig", Map.of("accessPointId", "fsap-1")))));
        container.setMountPoints(List.of(Map.of("sourceVolume", "shared", "containerPath", "/shared"),
                Map.of("sourceVolume", "point", "containerPath", "/point", "readOnly", true)));

        apply();

        verify(builder).withNamedVolume(volumeName("fs-1", null, "/data"), "/shared", false);
        verify(builder).withNamedVolume(volumeName("fs-2", "fsap-1", null), "/point", true);
        verify(builder).withGroupAdd("1001");
        verifyNoMoreInteractions(builder);
    }

    @Test
    void anAccessPointOfAnotherFileSystemFailsTheJob() {
        AccessPointDescription accessPoint = new AccessPointDescription();
        accessPoint.setFileSystemId("fs-other");
        when(efs.describeAccessPoints("us-east-1", null, "fsap-1")).thenReturn(List.of(accessPoint));
        container.setVolumes(List.of(Map.of("name", "point", "efsVolumeConfiguration", Map.of("fileSystemId", "fs-1",
                "authorizationConfig", Map.of("accessPointId", "fsap-1")))));
        container.setMountPoints(List.of(Map.of("sourceVolume", "point", "containerPath", "/point")));

        assertThrows(AwsException.class, this::apply);

        verifyNoInteractions(builder);
    }

    /** With IAM enforcement on, the file system decides about the job, and one that may not write only reads. */
    @Test
    void anEnforcedMountIsDecidedForTheJob() throws Exception {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        EfsClientAccess access = mock(EfsClientAccess.class);
        when(access.require(any(), any(), any())).thenReturn(new EfsClientAccess.Mount(null, false));
        container.setVolumes(List.of(Map.of("name", "shared", "efsVolumeConfiguration", Map.of("fileSystemId", "fs-1",
                "transitEncryption", "ENABLED", "authorizationConfig", Map.of("iam", "ENABLED")))));
        container.setMountPoints(List.of(Map.of("sourceVolume", "shared", "containerPath", "/shared")));
        EcsEfsVolumes.Task task = new EcsEfsVolumes.Task("111122223333", "eu-west-1",
                "arn:aws:iam::111122223333:role/job", () -> "vpc-1");

        new BatchContainerSettings(config, new EcsEfsVolumes(config, containers, efs, access))
                .apply(builder, "job-1", task, container, List.of());

        verify(access).require(new EfsClientAccess.Client("111122223333", "eu-west-1", task.vpcId(), true, true,
                "arn:aws:iam::111122223333:role/job"), "fs-1", null);
        verify(builder).withNamedVolume(volumeName("fs-1", null, null), "/shared", true);
    }

    private String volumeName(String fileSystem, String accessPoint, String root) {
        return ContainerStorageHelper.dockerName(config,
                EcsContainerManager.efsVolumeToken(fileSystem, accessPoint, root));
    }

    @Test
    void aMountOfAnotherKindOrOfNoVolumeIsLeftOut() {
        container.setVolumes(List.of(Map.of("name", "shared", "s3filesVolumeConfiguration",
                Map.of("fileSystemArn", "arn:aws:s3files:us-east-1:000000000000:file-system/fs-1"))));
        container.setMountPoints(List.of(Map.of("sourceVolume", "shared", "containerPath", "/shared"),
                Map.of("sourceVolume", "missing", "containerPath", "/missing"), Map.of("sourceVolume", "shared")));

        apply();

        verify(builder, never()).withMount(any());
        verifyNoInteractions(builder);
    }

    private BatchContainerSettings settings() {
        return new BatchContainerSettings(config, new EcsEfsVolumes(config, containers, efs, null));
    }

    private void apply(BatchResourceRequirement... requirements) {
        settings().apply(builder, "job-1", TASK, container, List.of(requirements));
    }

    private static BatchResourceRequirement requirement(String type, String value) {
        BatchResourceRequirement requirement = new BatchResourceRequirement();
        requirement.setType(type);
        requirement.setValue(value);
        return requirement;
    }
}
