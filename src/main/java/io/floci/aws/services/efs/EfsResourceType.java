package io.floci.aws.services.efs;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum EfsResourceType implements ArnResourcePrefix {
    ACCESS_POINT("access-point/"),
    FILE_SYSTEM("file-system/");

    private final String prefix;

    EfsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
