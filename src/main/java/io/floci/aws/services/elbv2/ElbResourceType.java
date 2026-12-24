package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ElbResourceType implements ArnResourcePrefix {
    LISTENER_RULE("listener-rule/"),
    LISTENER("listener/"),
    TARGET_GROUP("targetgroup/"),
    TRUST_STORE("truststore/"),
    LOAD_BALANCER("loadbalancer/"),
    APPLICATION_LOAD_BALANCER(LOAD_BALANCER.prefix() + "app/"),
    NETWORK_LOAD_BALANCER(LOAD_BALANCER.prefix() + "net/"),
    GATEWAY_LOAD_BALANCER(LOAD_BALANCER.prefix() + "gwy/"),
    APPLICATION_LISTENER(LISTENER.prefix() + "app/"),
    NETWORK_LISTENER(LISTENER.prefix() + "net/");

    private final String prefix;

    ElbResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
