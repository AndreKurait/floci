package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource kinds used by API Gateway integration invocation ARNs. */
public enum ApiGatewayIntegrationResourceType implements ArnResourcePrefix {
    PATH("path/"),
    ACTION("action/");

    private final String prefix;

    ApiGatewayIntegrationResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
