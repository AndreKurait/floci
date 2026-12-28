package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes of an Amplify UI Builder ARN, {@code app/<app>/environment/<environment>/<kind>/<id>}. */
public enum AmplifyUiBuilderResourceType implements ArnResourcePrefix {
    APP("app/"),
    ENVIRONMENT("/environment/");

    private final String prefix;

    AmplifyUiBuilderResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
