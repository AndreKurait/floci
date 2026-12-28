package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.ecs.model.EfsVolumeConfiguration;

import java.util.Map;

/**
 * The {@code efsVolumeConfiguration} of a job definition's volumes, which Batch hands to Amazon ECS.
 *
 * @see <a href="https://docs.aws.amazon.com/batch/latest/APIReference/API_EFSVolumeConfiguration.html">AWS's page</a>
 */
final class BatchEfsVolumes {

    private static final String ENABLED = "ENABLED";

    private BatchEfsVolumes() {
    }

    /** Refuses what the page says that a volume must have, or must leave out, beside what it has. */
    static void require(BatchContainerProperties container) {
        for (Map<String, Object> volume : container.getVolumes()) {
            Object configuration = volume.get("efsVolumeConfiguration");
            if (configuration == null) {
                continue;
            }
            if (!(configuration instanceof Map<?, ?> values)) {
                throw refused("efsVolumeConfiguration must be an object.");
            }
            EfsVolumeConfiguration efs = configuration(values);
            if (efs.fileSystemId() == null) {
                throw refused("efsVolumeConfiguration requires a fileSystemId.");
            }
            boolean iam = ENABLED.equals(efs.iam());
            if ((iam || efs.accessPointId() != null) && !ENABLED.equals(efs.transitEncryption())) {
                throw refused("transitEncryption must be ENABLED for a volume with an EFS access point or with IAM "
                        + "authorization.");
            }
            if (efs.accessPointId() != null && efs.rootDirectory() != null && !"/".equals(efs.rootDirectory())) {
                throw refused("rootDirectory must either be omitted or set to / for a volume with an EFS access "
                        + "point.");
            }
            if (iam && (container.getJobRoleArn() == null || container.getJobRoleArn().isBlank())) {
                throw refused("A volume with IAM authorization requires a jobRoleArn.");
            }
        }
    }

    static EfsVolumeConfiguration configuration(Map<?, ?> values) {
        Map<?, ?> authorization = values.get("authorizationConfig") instanceof Map<?, ?> given ? given : Map.of();
        return new EfsVolumeConfiguration(text(values, "fileSystemId"), text(values, "rootDirectory"),
                text(values, "transitEncryption"),
                values.get("transitEncryptionPort") instanceof Number port ? port.intValue() : null,
                text(authorization, "accessPointId"), text(authorization, "iam"));
    }

    private static String text(Map<?, ?> values, String member) {
        return values.get(member) instanceof String text && !text.isBlank() ? text : null;
    }

    private static AwsException refused(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
