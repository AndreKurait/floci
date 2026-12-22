package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum EventBridgeResourceType implements ArnResourcePrefix {
    REPLAY("replay/"),
    API_DESTINATION("api-destination/"),
    ARCHIVE("archive/"),
    CONNECTION("connection/"),
    EVENT_BUS("event-bus/"),
    RULE("rule/"),
    PARTNER_EVENT_SOURCE("event-source/");

    private final String prefix;

    EventBridgeResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
