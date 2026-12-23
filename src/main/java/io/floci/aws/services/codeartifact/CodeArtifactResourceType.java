package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CodeArtifactResourceType implements ArnResourcePrefix {
    PACKAGE_GROUP("package-group/"),
    DOMAIN("domain/"),
    REPOSITORY("repository/"),
    PACKAGE("package/");

    private final String prefix;

    CodeArtifactResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
