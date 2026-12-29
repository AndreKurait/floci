package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The sentences IAM has of its own for a name or a path that breaks its pattern. They come ahead of the declared
 * constraints and alone, so a role's ARN given for its name is told what a name may contain and not also its length,
 * while a name that is only too long is told the length. The code is {@code ValidationError}, as for a constraint.
 *
 * <p>AWS's evaluation suite records them for a user's, a group's, a role's, an inline policy's and a server
 * certificate's name, for {@code Path}, {@code NewPath} and {@code PathPrefix}. An instance profile's name, a
 * service-specific credential's ID and a delegation request's ID are recorded with the declared constraint, and so
 * stays every other member. A new name is read here as the name it replaces, which is recorded for a path alone.
 */
final class IamNameShapes {

    private static final String NAME = "contain only alphanumeric characters and/or the following: +=,.@_-";
    private static final String PATH =
            "begin and end with / and contain only alphanumeric characters and/or / characters.";
    private static final String PATH_PREFIX =
            "begin with the / character and contain only alphanumeric characters and/or / characters.";

    /** What each member's value must do, in the order a request with several broken ones is told of them. */
    private static final Map<String, String> RULES = new LinkedHashMap<>();

    static {
        RULES.put("UserName", NAME);
        RULES.put("GroupName", NAME);
        RULES.put("RoleName", NAME);
        RULES.put("PolicyName", NAME);
        RULES.put("ServerCertificateName", NAME);
        RULES.put("NewUserName", NAME);
        RULES.put("NewGroupName", NAME);
        RULES.put("NewServerCertificateName", NAME);
        RULES.put("Path", PATH);
        RULES.put("NewPath", PATH);
        RULES.put("PathPrefix", PATH_PREFIX);
    }

    /** Its {@code PathPrefix} is no IAM path: it starts with no slash. */
    private static final String TEMPLATE_OPERATION = "CreateWorkloadIdentityTemplate";

    private IamNameShapes() {
    }

    /** Refuses the first name or path of the request that breaks the pattern {@code action}'s input declares for it. */
    static void check(String action, MultivaluedMap<String, String> params) {
        if (TEMPLATE_OPERATION.equals(action)) {
            return;
        }
        for (String member : RULES.keySet()) {
            String value = params.getFirst(member);
            if (value != null && IamRequestShapes.breaksPattern(action, member, value)) {
                throw refusal(member).orElseThrow();
            }
        }
    }

    /** What IAM answers for a value of {@code member} that breaks its pattern, if it has a sentence of its own. */
    static Optional<AwsException> refusal(String member) {
        String rule = RULES.get(member);
        return rule == null ? Optional.empty() : Optional.of(new AwsException("ValidationError",
                "The specified value for " + Character.toLowerCase(member.charAt(0)) + member.substring(1)
                        + " is invalid. It must " + rule, 400));
    }
}
