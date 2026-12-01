package io.floci.aws.services.rekognition;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum RekognitionResourceType implements ArnResourcePrefix {
    COLLECTION("collection/"),
    STREAM_PROCESSOR("streamprocessor/");

    private final String prefix;

    RekognitionResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
