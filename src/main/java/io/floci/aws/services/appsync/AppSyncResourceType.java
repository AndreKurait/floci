package io.floci.aws.services.appsync;

import io.floci.aws.core.common.ArnResourcePath;

/** AppSync resource paths shared by management and GraphQL authorization. */
public enum AppSyncResourceType {
    DOMAIN_NAME(ArnResourcePath.root("domainnames/")),
    GRAPHQL_ENDPOINT(ArnResourcePath.root("endpoints/graphql-api/")),
    API(ArnResourcePath.root("apis/")),
    API_KEY(API, "/apikeys/"),
    DATA_SOURCE(API, "/datasources/"),
    FUNCTION(API, "/functions/"),
    TYPE(API, "/types/"),
    RESOLVER(TYPE, "/resolvers/"),
    FIELD(TYPE, "/fields/"),
    API_RESOURCES(API.path.suffix("/*")),
    CHANNEL_NAMESPACE(API, "/channelNamespace/"),
    SOURCE_API_ASSOCIATION(API, "/sourceApiAssociations/");

    private final ArnResourcePath path;

    AppSyncResourceType(ArnResourcePath path) {
        this.path = path;
    }

    AppSyncResourceType(AppSyncResourceType parent, String segment) {
        this(parent.path.child(segment));
    }

    public String segment() {
        return path.segment();
    }

    public String resource(String... identifiers) {
        return path.resource(name(), identifiers);
    }
}
