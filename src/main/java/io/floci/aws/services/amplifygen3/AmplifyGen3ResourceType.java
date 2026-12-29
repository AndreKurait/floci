package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.ArnResourcePrefix;

/**
 * Resource prefixes of an Amplify Gen 3 ARN: {@code app/<app>}, {@code app/<app>/domain/<domain>},
 * {@code app/<app>/environment/<environment>}, and that followed by {@code /alias/<alias>} or
 * {@code /deployment/<deployment>}.
 */
public enum AmplifyGen3ResourceType implements ArnResourcePrefix {
    APP("app/"),
    DOMAIN("/domain/"),
    ENVIRONMENT("/environment/"),
    DEPLOYMENT("/deployment/"),
    ALIAS("/alias/");

    private final String prefix;

    AmplifyGen3ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
