package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum BcmDataExportsResourceType implements ArnResourcePrefix {
    EXPORT("export/"),
    TABLE("table/");

    private final String prefix;

    BcmDataExportsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
