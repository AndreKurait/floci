package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ecs.model.EfsVolumeConfiguration;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.EfsVolumeMount;
import io.floci.aws.services.efs.model.AccessPointDescription;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Mounts the EFS volumes of ECS tasks, and of the Batch jobs that AWS runs as such tasks, so that both share the files
 * of a file system.
 */
public final class EcsEfsVolumes {

    private static final Logger LOG = Logger.getLogger(EcsEfsVolumes.class);

    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycleManager;
    /** Null only where a test has no EFS; an access point has no metadata then. */
    private final EfsService efsService;

    public EcsEfsVolumes(EmulatorConfig config, ContainerLifecycleManager lifecycleManager, EfsService efsService) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
        this.efsService = efsService;
    }

    /**
     * Materialises an EFS-configured volume as a shared local Docker named volume scoped to
     * both the file system and the mount's effective root (see {@link EcsContainerManager#efsVolumeToken}), then
     * initialises the volume root's POSIX ownership to emulate the EFS access point's
     * RootDirectory.CreationInfo and PosixUser. Missing access point metadata falls back to
     * {@code floci.storage.efs}. Identity is emulated by changing the container's user and groups.
     */
    public void mount(ContainerBuilder.Builder specBuilder, EfsVolumeConfiguration efs, String containerPath,
                      boolean readOnly, String region) {
        String efsVolumeName = volumeName(efs.fileSystemId(), efs.accessPointId(), efs.rootDirectory());
        EfsVolumeMount.attach(specBuilder, lifecycleManager, config.storage().efs(), accessPoint(efs, region),
                efsVolumeName, containerPath, readOnly);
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
