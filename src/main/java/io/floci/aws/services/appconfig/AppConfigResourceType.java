package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.ArnResourcePath;

/** AppConfig resource paths shared by management, configuration retrieval and IAM. */
public enum AppConfigResourceType {
    APPLICATION(ArnResourcePath.root("application/")),
    ENVIRONMENT(APPLICATION, "/environment/"),
    CONFIGURATION_PROFILE(APPLICATION, "/configurationprofile/"),
    HOSTED_CONFIGURATION_VERSION(CONFIGURATION_PROFILE, "/hostedconfigurationversion/"),
    CONFIGURATION(ENVIRONMENT, "/configuration/"),
    DEPLOYMENT(ENVIRONMENT, "/deployment/"),
    DEPLOYMENT_STRATEGY(ArnResourcePath.root("deploymentstrategy/")),
    EXTENSION(ArnResourcePath.root("extension/")),
    EXTENSION_ASSOCIATION(ArnResourcePath.root("extensionassociation/"));

    private final ArnResourcePath path;
    private final String kind;

    AppConfigResourceType(ArnResourcePath path) {
        this.path = path;
        String segment = path.segment();
        int start = segment.startsWith("/") ? 1 : 0;
        int end = segment.endsWith("/") ? segment.length() - 1 : segment.length();
        this.kind = segment.substring(start, end);
    }

    AppConfigResourceType(AppConfigResourceType parent, String segment) {
        this(parent.path.child(segment));
    }

    public String segment() {
        return path.segment();
    }

    public String kind() {
        return kind;
    }

    public static AppConfigResourceType forKind(String kind) {
        for (AppConfigResourceType type : values()) {
            if (kind.equals(type.kind)) {
                return type;
            }
        }
        return null;
    }

    public String resource(String... identifiers) {
        return path.resource(name(), identifiers);
    }
}
