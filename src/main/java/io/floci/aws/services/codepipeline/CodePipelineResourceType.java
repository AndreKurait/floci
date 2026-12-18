package io.floci.aws.services.codepipeline;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CodePipelineResourceType implements ArnResourcePrefix {
    ACTION_TYPE("actiontype:"),
    WEBHOOK("webhook:");

    private final String prefix;

    CodePipelineResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
