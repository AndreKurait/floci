package io.floci.aws.services.signer;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SignerResourceType implements ArnResourcePrefix {
    PROFILE("/signing-profiles/"),
    JOB("/signing-jobs/");

    private final String prefix;

    SignerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
