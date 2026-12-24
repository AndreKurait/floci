package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum ElasticBeanstalkResourceType implements ArnResourcePrefix {
    ENVIRONMENT("environment/"),
    APPLICATION("application/"),
    APPLICATION_VERSION("applicationversion/"),
    CONFIGURATION_TEMPLATE("configurationtemplate/");

    private final String prefix;

    ElasticBeanstalkResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
