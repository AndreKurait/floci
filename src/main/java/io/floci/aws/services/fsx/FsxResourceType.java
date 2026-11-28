package io.floci.aws.services.fsx;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by this service. */
public enum FsxResourceType implements ArnResourcePrefix {
    FILE_SYSTEM("file-system/");

    private final String prefix;

    FsxResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
