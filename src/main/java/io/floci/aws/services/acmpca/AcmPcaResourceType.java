package io.floci.aws.services.acmpca;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum AcmPcaResourceType implements ArnResourcePrefix {
    CERTIFICATE_AUTHORITY("certificate-authority/"),
    TEMPLATE("template/"),
    CERTIFICATE("certificate/");

    private final String prefix;

    AcmPcaResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
