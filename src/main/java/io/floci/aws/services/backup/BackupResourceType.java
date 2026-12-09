package io.floci.aws.services.backup;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum BackupResourceType implements ArnResourcePrefix {
    BACKUP_VAULT("backup-vault:"),
    RECOVERY_POINT("recovery-point:"),
    BACKUP_PLAN("backup-plan:"),
    FRAMEWORK("framework:");

    private final String prefix;

    BackupResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
