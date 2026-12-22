package io.floci.aws.services.codegurureviewer;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CodeGuruReviewerResourceType implements ArnResourcePrefix {
    ASSOCIATION("association:");

    private final String prefix;

    CodeGuruReviewerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
