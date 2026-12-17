package io.floci.aws.services.lightsail;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum LightsailResourceType implements ArnResourcePrefix {
    INSTANCE("Instance/"),
    DISK("Disk/"),
    STATIC_IP("StaticIp/"),
    KEY_PAIR("KeyPair/");

    private final String prefix;

    LightsailResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }

    public String typeName() {
        return prefix.substring(0, prefix.length() - 1);
    }
}
