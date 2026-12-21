package io.floci.aws.services.accessanalyzer;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum AccessAnalyzerResourceType implements ArnResourcePrefix {
    ANALYZER("analyzer/");

    private final String prefix;

    AccessAnalyzerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
