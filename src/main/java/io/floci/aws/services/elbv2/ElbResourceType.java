package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ElbResourceType implements ArnResourcePrefix {
    LISTENER_RULE("listener-rule/"),
    LISTENER("listener/"),
    LOAD_BALANCER("loadbalancer/");

    private final String prefix;

    ElbResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
