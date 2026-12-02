package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.ArnResourcePrefix;

import java.util.regex.Pattern;

/** Path prefixes used to build and parse EMR Serverless resource ARNs. */
public enum EmrServerlessResourceType implements ArnResourcePrefix {
    APPLICATION("/applications/"),
    JOB_RUN("/jobruns/"),
    SESSION("/sessions/");

    private static final String IDENTIFIER = "([0-9a-zA-Z]+)";
    static final Pattern RESOURCE = Pattern.compile(Pattern.quote(APPLICATION.prefix()) + IDENTIFIER
            + "(?:(" + Pattern.quote(JOB_RUN.prefix()) + "|" + Pattern.quote(SESSION.prefix()) + ")" + IDENTIFIER + ")?");

    private final String prefix;

    EmrServerlessResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
