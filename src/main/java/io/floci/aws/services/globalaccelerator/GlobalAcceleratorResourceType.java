package io.floci.aws.services.globalaccelerator;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum GlobalAcceleratorResourceType implements ArnResourcePrefix {
    ACCELERATOR("accelerator/"),
    LISTENER("/listener/"),
    ENDPOINT_GROUP("/endpoint-group/"),
    ATTACHMENT("attachment/");

    private final String prefix;

    GlobalAcceleratorResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
