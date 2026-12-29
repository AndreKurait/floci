package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;

import java.util.List;

/** The immutable source identity passed into an STS role session. */
public final class StsSourceIdentity {
    private StsSourceIdentity() {
    }

    /**
     * The source identity a session assumed with {@code requested} carries: the calling session's own where it has
     * one, which a request can name again and cannot change. Refused where {@code requested} is outside botocore's
     * {@code sourceIdentityType}, whose characters leave no room for the {@code aws:} prefix AWS reserves.
     */
    public static String resolve(String requested, String inherited) {
        List<String> violations = requested == null ? List.of()
                : StsRequestShapes.valueViolations("AssumeRole", "SourceIdentity", requested);
        if (!violations.isEmpty()) {
            throw new AwsException("ValidationError", SmithyValidationErrors.message(violations), 400);
        }
        if (inherited != null && requested != null && !inherited.equals(requested)) {
            throw new AwsException("ValidationError", "The source identity is already set for this assume role session", 400);
        }
        return inherited == null ? requested : inherited;
    }
}
