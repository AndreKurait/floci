package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum EventBridgeV2ResourceType implements ArnResourcePrefix {
    SUBSCRIBER("subscriber/"),
    EVENT_BUS("event-busv2/"),
    EVENT_SOURCE("event-sourcev2/"),
    WEBHOOK_SOURCE("webhook/"),
    AWS_SERVICE_SOURCE("aws.service/"),
    AWS_SDK_TARGET("aws-sdk:");

    private final String prefix;

    EventBridgeV2ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
