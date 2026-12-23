package io.floci.aws.services.datasync;

import io.floci.aws.core.common.ArnResourcePrefix;

/** FSx ARN resource prefixes used to interpret DataSync locations. */
enum FsxResourceType implements ArnResourcePrefix {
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
