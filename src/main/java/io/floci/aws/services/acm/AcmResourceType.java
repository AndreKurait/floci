package io.floci.aws.services.acm;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum AcmResourceType implements ArnResourcePrefix {
    CERTIFICATE("certificate/");

    private final String prefix;

    AcmResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
