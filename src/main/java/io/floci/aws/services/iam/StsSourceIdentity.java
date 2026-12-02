package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Pattern;

/** The immutable source identity passed into an STS role session. */
public final class StsSourceIdentity {
    private static final Pattern VALUE = Pattern.compile("[\\w+=,.@-]{2,64}");

    private StsSourceIdentity() {
    }

    static boolean isValid(String value) {
        return VALUE.matcher(value).matches() && !value.startsWith("aws:");
    }

    public static String resolve(String requested, String inherited) {
        if (requested != null && !isValid(requested)) {
            throw new AwsException("ValidationError", "SourceIdentity must contain 2 to 64 permitted characters.", 400);
        }
        if (inherited != null && requested != null && !inherited.equals(requested)) {
            throw new AwsException("ValidationError", "The source identity is already set for this assume role session", 400);
        }
        return inherited == null ? requested : inherited;
    }
}
