package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.PolicyDocument;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * KMS's policy lockout safety check: a key policy is refused when it would keep the principal
 * making the request from a later {@code PutKeyPolicy} on the key, unless the request sets
 * {@code BypassPolicyLockoutSafetyCheck}.
 *
 * <p>The rule is the one the pages state. The key policy developer guide ("Default key policy",
 * "Reduces the risk of the KMS key becoming unmanageable"): "When you create a KMS key or change
 * its key policy, AWS KMS runs a policy lockout safety check. It rejects a key policy that doesn't
 * allow the principal making the request to call PutKeyPolicy on the KMS key later, unless you set
 * the BypassPolicyLockoutSafetyCheck parameter to true." The {@code Policy} member of CreateKey,
 * ReplicateKey and PutKeyPolicy: "The key policy must allow the calling principal to make a
 * subsequent PutKeyPolicy request on the KMS key", and each statement "must contain one or more
 * principals". CreateKey and PutKeyPolicy: a statement missing its {@code Resource} or
 * {@code Action} "has no effect". All three list {@code MalformedPolicyDocumentException} (HTTP 400,
 * "The request was rejected because the specified policy is not syntactically or semantically
 * correct") as their policy error, and none says what the refusal is called or says, so the
 * refusal answers with that code and the sentence above. What the pages leave open is read as
 * allowing: a statement is counted as allowing when it is an {@code Allow} whose principal, action
 * and resource elements name the caller and {@code kms:PutKeyPolicy}, whatever its {@code Condition}
 * says, and a {@code Deny} is not weighed against it. A principal names the caller only as written,
 * as IAM's "AWS JSON policy elements: Principal" page says a principal takes no wildcard but {@code *}.
 */
final class KmsPolicyLockout {

    /** The action a later request must still be able to make. */
    private static final String ACTION = "kms:PutKeyPolicy";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private KmsPolicyLockout() {
    }

    /**
     * Refuses {@code policy} when it does not allow {@code caller} {@code kms:PutKeyPolicy}.
     *
     * @param policy the key policy a request carries; {@code null} stands for the default key
     *               policy, which allows the account, and is never refused
     * @param caller who makes the request; {@code null} when the request is not checked: it sets
     *               {@code BypassPolicyLockoutSafetyCheck}, or Floci makes it for itself
     * @throws AwsException {@code MalformedPolicyDocumentException} when no statement allows the caller
     */
    static void require(String policy, KmsService.GrantCaller caller) {
        if (policy == null || caller == null || allows(policy, caller)) {
            return;
        }
        throw new AwsException("MalformedPolicyDocumentException",
                "The key policy must allow the calling principal to make a subsequent PutKeyPolicy request "
                        + "on the KMS key.", 400);
    }

    /** Whether some statement of the policy allows the caller the action; a non-document policy allows nothing. */
    private static boolean allows(String policy, KmsService.GrantCaller caller) {
        JsonNode document;
        try {
            document = MAPPER.readTree(policy);
        } catch (JacksonException unparseable) {
            // The policy is refused as malformed before this check is made; here it simply allows nothing.
            return false;
        }
        if (document == null) {
            return false;
        }
        for (JsonNode statement : PolicyDocument.statementsOf(document)) {
            if (allows(statement, caller)) {
                return true;
            }
        }
        return false;
    }

    private static boolean allows(JsonNode statement, KmsService.GrantCaller caller) {
        return "Allow".equals(statement.path("Effect").asString())
                && (statement.hasNonNull("Resource") || statement.hasNonNull("NotResource"))
                && namesAction(statement)
                && namesCaller(statement, caller);
    }

    /** Whether the statement's {@code Action} lists the action, or its {@code NotAction} leaves it out. */
    private static boolean namesAction(JsonNode statement) {
        if (statement.hasNonNull("Action")) {
            return matchesAny(strings(statement.path("Action")), ACTION);
        }
        return statement.hasNonNull("NotAction") && !matchesAny(strings(statement.path("NotAction")), ACTION);
    }

    /**
     * Whether the statement's {@code Principal} names the caller, or its {@code NotPrincipal} leaves the
     * caller out. A statement with neither names no one.
     */
    private static boolean namesCaller(JsonNode statement, KmsService.GrantCaller caller) {
        if (statement.hasNonNull("Principal")) {
            List<String> principals = awsPrincipals(statement.path("Principal"));
            return names(principals, caller) || couldNameCaller(principals, caller);
        }
        return statement.hasNonNull("NotPrincipal") && !names(awsPrincipals(statement.path("NotPrincipal")), caller);
    }

    /**
     * Whether any of the principals names the caller: everyone ({@code *}), the caller's own ARN, the role a
     * session assumed, the account's root, or the bare account id, which stands for the account's root as well.
     * A principal is compared as written, letter case included, because the IAM {@code Principal} element
     * page says "You cannot use a wildcard to match part of a principal name or ARN", so {@code *} is the one
     * wildcard and an ARN with a pattern in it names no one.
     */
    private static boolean names(List<String> principals, KmsService.GrantCaller caller) {
        for (String principal : principals) {
            if ("*".equals(principal) || principal.equals(caller.accountId())
                    || caller.principals().contains(principal)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether any of the principals is a user or role of a caller known by its account alone. Floci's default
     * credentials, and an account ID as the access key, are the account's root to it, whoever uses them. On AWS the
     * request comes from the user or role that the policy leaves able to change it, or KMS refuses it there. An ARN
     * with a wildcard names no one, as in {@link #names}.
     */
    private static boolean couldNameCaller(List<String> principals, KmsService.GrantCaller caller) {
        return IamResourceType.ROOT.prefix().equals(AwsArnUtils.parse(caller.arn()).resource())
                && principals.stream().anyMatch(principal -> AwsArnUtils.isArn(principal)
                        && principal.indexOf('*') < 0 && principal.indexOf('?') < 0
                        && caller.accountId().equals(AwsArnUtils.parse(principal).accountId()));
    }

    private static boolean matchesAny(List<String> patterns, String action) {
        return patterns.stream().anyMatch(pattern -> IamPolicyEvaluator.globMatches(pattern, action));
    }

    /** The {@code AWS} principals of a {@code Principal} or {@code NotPrincipal}, which may be a bare string. */
    private static List<String> awsPrincipals(JsonNode principal) {
        return strings(principal.isObject() ? principal.path("AWS") : principal);
    }

    /** The strings of a value that is one string or a list of them; anything else is none. */
    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node.isString()) {
            out.add(node.asString());
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isString()) {
                    out.add(item.asString());
                }
            }
        }
        return out;
    }
}
