package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.ArnResourcePath;

/** AppConfig resource paths shared by management, configuration retrieval and IAM. */
public enum AppConfigResourceType {
    APPLICATION(ArnResourcePath.root("application/")),
    ENVIRONMENT(APPLICATION, "/environment/"),
    CONFIGURATION_PROFILE(APPLICATION, "/configurationprofile/"),
    CONFIGURATION(ENVIRONMENT, "/configuration/"),
    DEPLOYMENT(ENVIRONMENT, "/deployment/"),
    DEPLOYMENT_STRATEGY(ArnResourcePath.root("deploymentstrategy/"));

    private final ArnResourcePath path;

    AppConfigResourceType(ArnResourcePath path) {
        this.path = path;
    }

    AppConfigResourceType(AppConfigResourceType parent, String segment) {
        this(parent.path.child(segment));
    }

    public String segment() {
        return path.segment();
    }

    public String resource(String... identifiers) {
        return path.resource(name(), identifiers);
    }
}
