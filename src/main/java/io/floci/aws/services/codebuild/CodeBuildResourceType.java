package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CodeBuildResourceType implements ArnResourcePrefix {
    BUILD("build/"),
    TOKEN("token/"),
    PROJECT("project/"),
    REPORT_GROUP("report-group/");

    private final String prefix;

    CodeBuildResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
