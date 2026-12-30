package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A stack policy as a stack update asks it. The CloudFormation User Guide, "Prevent updates to stack resources": "any
 * update not explicitly allowed is denied by default", "a Deny statement always overrides an Allow statement", and the
 * policy is evaluated "against both the logical resource ID and the resource type independently. A default denial
 * blocks an update only when both evaluations result in a denied status."
 *
 * <p>The structure is checked where a policy is submitted. A part this reading knows nothing of, such as a condition
 * operator the guide does not name, never allows an update: a Deny statement applies in spite of it, an Allow statement
 * does not.
 */
final class StackPolicy {

    /** What an update does to a resource the stack already has. */
    enum Action {
        MODIFY("Update:Modify"),
        REPLACE("Update:Replace"),
        DELETE("Update:Delete");

        private final String value;

        Action(String value) {
            this.value = value;
        }
    }

    private static final String LOGICAL_ID = "LogicalResourceId/";
    // The number counts the statements that deny, not those of the policy: a policy whose second statement is the one
    // that denies is answered with it too.
    private static final String DENIED = "Action denied by stack policy: Statement [#1] does not allow [%s] for "
            + "resource [%s];";
    private static final String NOT_ALLOWED = "Action not allowed by stack policy";
    private static final String UNKNOWN_LOGICAL_ID = "Unknown logical id '%s' in statement {} - stack policies can "
            + "only be applied to logical ids referenced in the template";

    private final List<JsonNode> statements;

    /** The policy a stack or a request holds, whose structure was checked when it was submitted. */
    StackPolicy(JsonNode policy) {
        JsonNode statement = policy.path("Statement");
        statements = statement.isArray() ? List.copyOf(statement.valueStream().toList())
                : statement.isObject() ? List.of(statement) : List.of();
    }

    /** Why the policy does not let an update do {@code action} to the resource, in AWS's words, or empty if it does. */
    Optional<String> refusal(Action action, String logicalId, String type) {
        String resource = LOGICAL_ID + logicalId;
        boolean allowed = false;
        for (JsonNode statement : statements) {
            boolean deny = "Deny".equalsIgnoreCase(JsonNodes.asText(statement.path("Effect")));
            if (!coversAction(statement, action, deny) || !conditionHolds(statement.path("Condition"), type, deny)) {
                continue;
            }
            if (deny && coversLogicalId(statement, resource, true)) {
                return Optional.of(DENIED.formatted(written(statement, "Action", action.value),
                        written(statement, "Resource", resource)));
            }
            allowed |= !deny && (coversLogicalId(statement, resource, false) || coversEveryType(statement));
        }
        return allowed ? Optional.empty() : Optional.of(NOT_ALLOWED);
    }

    /**
     * What AWS says of a policy naming a logical ID that {@code resources}, the template's, does not have, or empty.
     * One with a wild card names none.
     */
    Optional<String> unknownLogicalId(JsonNode resources) {
        for (JsonNode statement : statements) {
            for (String resource : texts(statement.path("Resource"))) {
                if (resource.startsWith(LOGICAL_ID) && resource.indexOf('*') < 0 && resource.indexOf('?') < 0
                        && !resources.has(resource.substring(LOGICAL_ID.length()))) {
                    return Optional.of(UNKNOWN_LOGICAL_ID.formatted(resource));
                }
            }
        }
        return Optional.empty();
    }

    private static boolean coversAction(JsonNode statement, Action action, boolean unknown) {
        if (statement.has("NotAction")) {
            return texts(statement.path("NotAction")).stream()
                    .noneMatch(pattern -> IamPolicyEvaluator.globMatches(pattern, action.value));
        }
        return statement.has("Action") ? texts(statement.path("Action")).stream()
                .anyMatch(pattern -> IamPolicyEvaluator.globMatches(pattern, action.value)) : unknown;
    }

    private static boolean coversLogicalId(JsonNode statement, String resource, boolean unknown) {
        if (statement.has("NotResource")) {
            return texts(statement.path("NotResource")).stream()
                    .noneMatch(pattern -> IamPolicyEvaluator.caseSensitiveGlobMatches(pattern, resource));
        }
        return statement.has("Resource") ? texts(statement.path("Resource")).stream()
                .anyMatch(pattern -> IamPolicyEvaluator.caseSensitiveGlobMatches(pattern, resource)) : unknown;
    }

    /**
     * Whether the statement's resource takes in every type, which is all it can say of one: its {@code Resource} is the
     * wild card, or its {@code NotResource} leaves out logical IDs alone ("the resource type remains implicitly
     * allowed").
     */
    private static boolean coversEveryType(JsonNode statement) {
        return statement.has("NotResource") ? !texts(statement.path("NotResource")).contains("*")
                : texts(statement.path("Resource")).contains("*");
    }

    /** Whether the condition holds for a resource of {@code type}; one that asks anything else is {@code unknown}. */
    private static boolean conditionHolds(JsonNode condition, String type, boolean unknown) {
        if (condition.isMissingNode()) {
            return true;
        }
        if (!condition.isObject()) {
            return unknown;
        }
        for (Map.Entry<String, JsonNode> operator : condition.properties()) {
            if (!operator.getValue().isObject() && !unknown) {
                return false;
            }
            boolean like = "StringLike".equalsIgnoreCase(operator.getKey());
            for (Map.Entry<String, JsonNode> key : operator.getValue().properties()) {
                boolean known = (like || "StringEquals".equalsIgnoreCase(operator.getKey()))
                        && "ResourceType".equalsIgnoreCase(key.getKey());
                boolean holds = known ? texts(key.getValue()).stream().anyMatch(value ->
                        like ? IamPolicyEvaluator.caseSensitiveGlobMatches(value, type) : value.equals(type)) : unknown;
                if (!holds) {
                    return false;
                }
            }
        }
        return true;
    }

    /** The statement's element as the policy writes it, or, where it has none, what the update asked for. */
    private static String written(JsonNode statement, String element, String asked) {
        return statement.has(element) ? String.join(", ", texts(statement.path(element))) : asked;
    }

    private static List<String> texts(JsonNode value) {
        return value.isArray() ? JsonNodes.asTexts(value) : List.of(JsonNodes.asText(value));
    }
}
