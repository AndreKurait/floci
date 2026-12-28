package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes for the API Gateway management API. */
public enum ApiGatewayResourceType implements ArnResourcePrefix {
    REST_API("restapis"),
    API("apis"),
    STAGE("stages"),
    AUTHORIZER("authorizers"),
    ROUTE("routes"),
    API_KEY("apikeys"),
    CLIENT_CERTIFICATE("clientcertificates"),
    USAGE_PLAN("usageplans"),
    DOMAIN_NAME("domainnames"),
    VPC_LINK("vpclinks"),
    TAGS("tags");

    private final String segment;
    private final String prefix;

    ApiGatewayResourceType(String segment) {
        this.segment = segment;
        this.prefix = "/" + segment + "/";
    }

    public String segment() {
        return segment;
    }

    /** Finds a management ARN path segment; unknown segments name no resource category. */
    public static ApiGatewayResourceType forSegment(String segment) {
        for (ApiGatewayResourceType type : values()) {
            if (type.segment.equals(segment)) {
                return type;
            }
        }
        return null;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
