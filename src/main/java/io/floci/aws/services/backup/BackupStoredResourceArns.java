package io.floci.aws.services.backup;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Backup of the resources a request names: the tags Backup holds on a backup vault or a backup plan,
 * which an {@code aws:ResourceTag} condition reads, and the ARN of a framework named in a request.
 */
@ApplicationScoped
public class BackupStoredResourceArns implements StoredResourceArns {

    private final BackupService backup;
    private final BackupFrameworkService frameworks;

    @Inject
    public BackupStoredResourceArns(BackupService backup, BackupFrameworkService frameworks) {
        this.backup = backup;
        this.frameworks = frameworks;
    }

    @Override
    public String namespace() {
        return "backup";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return BackupResourceType.FRAMEWORK.stem().equals(type) && names.size() == 1
                ? frameworks.findFrameworkArn(names.getFirst(), region) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return backup.storedTags(arn);
    }
}
