package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.ArnResourcePrefix;

/**
 * Resource prefixes of an Amplify Gen 3 ARN: {@code app/<app>}, {@code app/<app>/environment/<environment>} and
 * {@code app/<app>/environment/<environment>/deployment/<deployment>}.
 */
public enum AmplifyGen3ResourceType implements ArnResourcePrefix {
    APP("app/"),
    ENVIRONMENT("/environment/"),
    DEPLOYMENT("/deployment/");

    private final String prefix;

    AmplifyGen3ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
