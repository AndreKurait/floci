package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.util.List;
import java.util.Set;

/**
 * What SetRepositoryPolicy and PutRegistryPolicy refuse: a text that is no resource-based policy, a repository policy
 * that names a resource or an IAM role or user that does not exist, and a registry policy that names no resource. The
 * refusals are those AWS's emulator evaluation suite records of ECR; what makes a policy is the grammar of the IAM User
 * Guide. A policy that is stored already is not read again.
 */
@ApplicationScoped
public class EcrPolicies {

    private static final ObjectReader ONE_DOCUMENT =
            JacksonConfig.jsonMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> DOCUMENT_ELEMENTS = Set.of("Version", "Id", "Statement");
    private static final Set<String> VERSIONS = Set.of("2008-10-17", "2012-10-17");
    private static final Set<String> STATEMENT_ELEMENTS = Set.of("Sid", "Effect", "Principal", "NotPrincipal", "Action",
            "NotAction", "Resource", "NotResource", "Condition");

    private final IamService iam;

    @Inject
    public EcrPolicies(IamService iam) {
        this.iam = iam;
    }

    /** Refuses a {@code policy} that ECR does not take for a repository. */
    void requireOfRepository(String policy) {
        List<JsonNode> statements = statements(policy);
        if (statements == null || !statements.stream().allMatch(statement -> isStatement(statement)
                && !statement.has("Resource") && !statement.has("NotResource"))) {
            throw refused("Invalid repository policy provided");
        }
        if (!statements.stream().allMatch(this::principalsExist)) {
            throw refused("Principal not found");
        }
    }

    /** Refuses a {@code policy} that ECR does not take for a registry. */
    static void requireOfRegistry(String policy) {
        List<JsonNode> statements = statements(policy);
        if (statements == null || !statements.stream().allMatch(statement -> isStatement(statement)
                && isOneOf(statement, "Resource", "NotResource", EcrPolicies::isTextOrTexts))) {
            throw refused("Invalid registry policy provided");
        }
    }

    /** The statements of {@code policy}, or null when it is no policy document. */
    private static List<JsonNode> statements(String policy) {
        JsonNode document;
        try {
            document = policy == null ? null : ONE_DOCUMENT.readTree(policy);
        } catch (JacksonException e) {
            return null;
        }
        if (document == null || !document.isObject() || !DOCUMENT_ELEMENTS.containsAll(document.propertyNames())) {
            return null;
        }
        JsonNode version = document.path("Version");
        if (!version.isMissingNode() && !(version.isString() && VERSIONS.contains(version.stringValue()))) {
            return null;
        }
        JsonNode statement = document.path("Statement");
        if (statement.isObject()) {
            return List.of(statement);
        }
        return statement.isArray() && !statement.isEmpty() ? statement.valueStream().toList() : null;
    }

    private static boolean isStatement(JsonNode statement) {
        JsonNode effect = statement.path("Effect");
        return statement.isObject() && STATEMENT_ELEMENTS.containsAll(statement.propertyNames())
                && effect.isString() && Set.of("Allow", "Deny").contains(effect.stringValue())
                && isOneOf(statement, "Principal", "NotPrincipal", EcrPolicies::isPrincipal)
                && isOneOf(statement, "Action", "NotAction", EcrPolicies::isTextOrTexts)
                && (!statement.has("Condition") || isCondition(statement.get("Condition")));
    }

    private static boolean isOneOf(JsonNode statement, String element, String negated, Form form) {
        return statement.has(element) != statement.has(negated)
                && form.isOf(statement.has(element) ? statement.get(element) : statement.get(negated));
    }

    @FunctionalInterface
    private interface Form {
        boolean isOf(JsonNode value);
    }

    private static boolean isPrincipal(JsonNode principal) {
        return principal.isString() ? "*".equals(principal.stringValue())
                : principal.isObject() && !principal.isEmpty()
                        && principal.valueStream().allMatch(EcrPolicies::isTextOrTexts);
    }

    private static boolean isTextOrTexts(JsonNode value) {
        return value.isString() ? !value.stringValue().isEmpty()
                : value.isArray() && !value.isEmpty()
                        && value.valueStream().allMatch(text -> text.isString() && !text.stringValue().isEmpty());
    }

    private static boolean isCondition(JsonNode condition) {
        return condition.isObject() && condition.valueStream().allMatch(JsonNode::isObject);
    }

    private boolean principalsExist(JsonNode statement) {
        JsonNode aws = statement.path(statement.has("Principal") ? "Principal" : "NotPrincipal").path("AWS");
        return (aws.isArray() ? aws.valueStream() : List.of(aws).stream())
                .map(principal -> principal.stringValue(null))
                .noneMatch(principal -> isRoleOrUser(principal)
                        && iam.matchHeldPrincipalArn(principal) != IamService.PrincipalArnMatch.EXACT);
    }

    private static boolean isRoleOrUser(String principal) {
        return AwsArnUtils.isArnFor(principal, "iam", IamResourceType.ROLE.stem())
                || AwsArnUtils.isArnFor(principal, "iam", IamResourceType.USER.stem());
    }

    private static AwsException refused(String constraint) {
        return new AwsException("InvalidParameterException",
                "Invalid parameter at 'PolicyText' failed to satisfy constraint: '" + constraint + "'", 400);
    }
}
