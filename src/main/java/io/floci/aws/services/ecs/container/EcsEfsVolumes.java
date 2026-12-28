package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ecs.model.EfsVolumeConfiguration;
import io.floci.aws.services.efs.EfsClientAccess;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.EfsVolumeMount;
import io.floci.aws.services.efs.model.AccessPointDescription;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Mounts the EFS volumes of ECS tasks, and of the Batch jobs that AWS runs as such tasks, so that both share the files
 * of a file system.
 */
public final class EcsEfsVolumes {

    private static final Logger LOG = Logger.getLogger(EcsEfsVolumes.class);
    private static final String ENABLED = "ENABLED";

    /**
     * The task a volume is mounted for.
     *
     * @param account the task's account
     * @param region  the task's Region, whose file systems its volumes name
     * @param roleArn the task role, which a volume with IAM authorization is mounted as; null for none
     * @param vpcId   finds the VPC the task is in, null in none
     */
    public record Task(String account, String region, String roleArn, Supplier<String> vpcId) {
    }

    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycleManager;
    /** Null only where a test has no EFS; an access point has no metadata then. */
    private final EfsService efsService;
    /** Null only where a test has no IAM; with enforcement on, nothing is mounted then. */
    private final EfsClientAccess access;

    public EcsEfsVolumes(EmulatorConfig config, ContainerLifecycleManager lifecycleManager, EfsService efsService,
                         EfsClientAccess access) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
        this.efsService = efsService;
        this.access = access;
    }

    /**
     * Materialises an EFS-configured volume as a shared local Docker named volume scoped to
     * both the file system and the mount's effective root (see {@link EcsContainerManager#efsVolumeToken}), then
     * initialises the volume root's POSIX ownership to emulate the EFS access point's
     * RootDirectory.CreationInfo and PosixUser. Missing access point metadata falls back to
     * {@code floci.storage.efs}. Identity is emulated by changing the container's user and groups.
     *
     * <p>With IAM enforcement on, the file system decides whether the task may mount it, and mounts it read-only for
     * one that may not write.
     *
     * @throws AwsException {@code ResourceInitializationError}, the reason the task stops for, when it may not mount it
     */
    public void mount(ContainerBuilder.Builder specBuilder, EfsVolumeConfiguration efs, String containerPath,
                      boolean readOnly, Task task) {
        EfsClientAccess.Mount mount = config.services().iam().enforcementEnabled() ? decide(efs, task)
                : new EfsClientAccess.Mount(accessPoint(efs, task.region()), true);
        String efsVolumeName = volumeName(efs.fileSystemId(), efs.accessPointId(), efs.rootDirectory());
        EfsVolumeMount.attach(specBuilder, lifecycleManager, config.storage().efs(), mount.accessPoint(),
                efsVolumeName, containerPath, readOnly || !mount.writable());
    }

    private EfsClientAccess.Mount decide(EfsVolumeConfiguration efs, Task task) {
        EfsClientAccess authorizer = Objects.requireNonNull(access, "The authorizer of EFS clients is unavailable");
        String accessPointId = efs.accessPointId() == null || efs.accessPointId().isBlank() ? null
                : efs.accessPointId();
        try {
            return authorizer.require(new EfsClientAccess.Client(task.account(), task.region(), task.vpcId(),
                    ENABLED.equals(efs.transitEncryption()), ENABLED.equals(efs.iam()), task.roleArn()),
                    efs.fileSystemId(), accessPointId);
        } catch (EfsClientAccess.MountRefusedException e) {
            throw new AwsException("ResourceInitializationError", "ResourceInitializationError: failed to invoke EFS "
                    + "utils commands to set up EFS volumes: " + e.getMessage(), 400);
        }
    }

    private AccessPointDescription accessPoint(EfsVolumeConfiguration efs, String region) {
        if (efs.accessPointId() == null || efs.accessPointId().isBlank()) {
            return null;
        }
        List<AccessPointDescription> accessPoints = efsService != null
                ? efsService.describeAccessPoints(region, null, efs.accessPointId()) : List.of();
        if (accessPoints.isEmpty()) {
            LOG.warnv("EFS access point {0} metadata unavailable in region {1}; using floci.storage.efs fallback",
                    efs.accessPointId(), region);
            return null;
        }
        AccessPointDescription accessPoint = accessPoints.getFirst();
        if (!efs.fileSystemId().equals(accessPoint.getFileSystemId())) {
            throw new AwsException("ClientException",
                    "EFS access point " + efs.accessPointId() + " does not belong to file system " + efs.fileSystemId(),
                    400);
        }
        return accessPoint;
    }

    /**
     * The volume name for {@link EcsContainerManager#efsVolumeToken}. EFS volumes hold user data but carry no
     * persisted-name record, so probe: one created before the {@code floci-aws-} migration keeps
     * its legacy name, and its data, forever. Only when no legacy volume exists is the current
     * name used. The probe stays indefinitely; it is what makes upgrades across several versions
     * safe.
     */
    private String volumeName(String fileSystemId, String accessPointId, String rootDirectory) {
        String token = EcsContainerManager.efsVolumeToken(fileSystemId, accessPointId, rootDirectory);
        String legacyName = ContainerStorageHelper.legacyDockerName(config, token);
        if (lifecycleManager.volumeExists(legacyName)) {
            return legacyName;
        }
        return ContainerStorageHelper.dockerName(config, token);
    }
}
