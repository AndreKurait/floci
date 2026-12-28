package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes of an Amplify Gen 3 ARN, {@code app/<app>} and {@code app/<app>/environment/<environment>}. */
public enum AmplifyGen3ResourceType implements ArnResourcePrefix {
    APP("app/"),
    ENVIRONMENT("/environment/");

    private final String prefix;

    AmplifyGen3ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
