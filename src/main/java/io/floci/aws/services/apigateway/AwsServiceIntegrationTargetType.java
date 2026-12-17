package io.floci.aws.services.apigateway;

/** Resource or integration target prefixes owned by this service. */
public enum AwsServiceIntegrationTargetType {
    ACTION(ApiGatewayIntegrationResourceType.ACTION.prefix()),
    PATH(ApiGatewayIntegrationResourceType.PATH.prefix());

    private final String prefix;

    AwsServiceIntegrationTargetType(String prefix) {
        this.prefix = prefix;
    }

    public String prefix() {
        return prefix;
    }
}
