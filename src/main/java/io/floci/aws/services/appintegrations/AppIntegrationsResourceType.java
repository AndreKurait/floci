package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by AppIntegrations. */
public enum AppIntegrationsResourceType implements ArnResourcePrefix {
    APPLICATION("application/"),
    DATA_INTEGRATION("data-integration/"),
    DATA_INTEGRATION_ASSOCIATION("data-integration-association/"),
    EVENT_INTEGRATION("event-integration/");

    private final String prefix;

    AppIntegrationsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
