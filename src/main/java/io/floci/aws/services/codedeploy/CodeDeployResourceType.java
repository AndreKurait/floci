package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum CodeDeployResourceType implements ArnResourcePrefix {
    APPLICATION("application:"),
    DEPLOYMENT_GROUP("deploymentgroup:"),
    INSTANCE("instance/");

    private final String prefix;

    CodeDeployResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
