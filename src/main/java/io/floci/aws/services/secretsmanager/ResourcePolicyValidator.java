package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.PublicAccessConditions;
import io.floci.aws.services.iam.StoredPolicyForm;
import io.floci.aws.services.iam.TrustPolicyPrincipalIds;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Checks a Secrets Manager resource policy: whether it is one the service takes, and whether it would hand the secret
 * to anyone.
 *
 * <p>AWS runs the policy through Zelkova, an automated reasoning engine. Floci has no such engine and finds a wildcard
 * principal alone, under the check name AWS reports it by, so a pass here is weaker than a pass on AWS.
 *
 * @see <a href="https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_ValidateResourcePolicy.html">
 *     AWS Secrets Manager - ValidateResourcePolicy</a>
 */
@ApplicationScoped
public class ResourcePolicyValidator {

    static final String BLOCK_PUBLIC_POLICY_CHECK = "BlockPublicPolicyCheck";
    static final String MALFORMED_CHECK = "MalformedCheck";
    static final String SYNTAX_ERROR = "This resource policy contains a syntax error.";
    static final String UNSUPPORTED_PRINCIPAL = "This resource policy contains an unsupported principal.";
    static final String UNSUPPORTED_ACTION = "The Action element can contain only * or secretsmanager actions.";
    static final String MISSING_ELEMENT = "A required element is missing from the policy.";
    static final String PUBLIC = "You can not attach a resource policy that grants Public access to your secret.";

    /** A single finding: the check that failed and what it found. */
    public record ValidationError(String checkName, String errorMessage) {
    }

    private static final int MAX_LENGTH = 20480;
    private static final String WILDCARD = "*";
    private static final String ACTION_PREFIX = "secretsmanager:";

    private final Predicate<String> principalExists;

    @Inject
    public ResourcePolicyValidator(IamService iam) {
        this(arn -> iam.matchHeldPrincipalArn(arn) == IamService.PrincipalArnMatch.EXACT);
    }

    /** @param principalExists answers for the ARN of a role or a user */
    public ResourcePolicyValidator(Predicate<String> principalExists) {
        this.principalExists = principalExists;
    }

    /**
     * Refuses a policy PutResourcePolicy does not take. {@code blockPublicPolicy} also refuses one that hands the
     * secret to everyone; AWS leaves it off by default, so an unguarded call accepts a wildcard principal.
     */
    public void requirePut(String policy, boolean blockPublicPolicy) {
        if (grantsPublicAccess(wellFormed(policy)) && blockPublicPolicy) {
            throw new AwsException("PublicPolicyException", PUBLIC, 400);
        }
    }

    /** What ValidateResourcePolicy finds in a policy, empty when it passes; one it cannot read is refused. */
    List<ValidationError> findings(String policy) {
        JsonNode document = wellFormed(policy);
        List<ValidationError> errors = new ArrayList<>();
        for (JsonNode statement : PolicyDocument.statementsOf(document)) {
            if (!statement.has("Action") && !statement.has("NotAction")) {
                errors.add(new ValidationError(MALFORMED_CHECK, "Missing required field Action"));
            }
        }
        if (grantsPublicAccess(document)) {
            errors.add(new ValidationError(BLOCK_PUBLIC_POLICY_CHECK, PUBLIC));
        }
        return errors;
    }

    /** The policy as JSON, refused where Secrets Manager refuses it whoever it lets in. */
    private JsonNode wellFormed(String policy) {
        if (policy == null || policy.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Invalid parameter: ResourcePolicy must not be null or empty.", 400);
        }
        if (policy.length() > MAX_LENGTH) {
            throw new AwsException("InvalidParameterException",
                    "ResourcePolicy must be at most " + MAX_LENGTH + " characters.", 400);
        }
        JsonNode document;
        try {
            document = JacksonConfig.jsonMapper().readTree(policy);
        } catch (JacksonException e) {
            throw malformed(SYNTAX_ERROR);
        }
        if (document == null || !document.isObject() || !hasKnownVersion(document)) {
            throw malformed(SYNTAX_ERROR);
        }
        List<JsonNode> statements = PolicyDocument.statementsOf(document);
        if (!statements.stream().allMatch(ResourcePolicyValidator::namesPrincipals)) {
            throw malformed(SYNTAX_ERROR);
        }
        for (JsonNode statement : statements) {
            if (!texts(statement.path("Principal").path("AWS")).stream().allMatch(this::isSupported)) {
                throw malformed(UNSUPPORTED_PRINCIPAL);
            }
            if (!texts(statement.path("Action")).stream().allMatch(ResourcePolicyValidator::isSecretsManagerAction)) {
                throw malformed(UNSUPPORTED_ACTION);
            }
            if (!statement.has("Resource") && !statement.has("NotResource")) {
                throw malformed(MISSING_ELEMENT);
            }
        }
        return document;
    }

    private static boolean hasKnownVersion(JsonNode document) {
        JsonNode version = document.get("Version");
        return version == null || version.isString() && StoredPolicyForm.VERSIONS.contains(version.stringValue());
    }

    /** Whether a statement says whom it is about, each by a whole ARN: a pattern of ARNs is no principal. */
    private static boolean namesPrincipals(JsonNode statement) {
        return (statement.has("Principal") || statement.has("NotPrincipal"))
                && texts(statement.path("Principal").path("AWS")).stream()
                        .noneMatch(principal -> AwsArnUtils.isArn(principal)
                                && PublicAccessConditions.hasWildcard(principal));
    }

    /**
     * Whether an {@code AWS} principal is everyone, an account, the unique ID of a role or a user, or an ARN; one of a
     * role or a user has to exist.
     */
    private boolean isSupported(String principal) {
        return WILDCARD.equals(principal) || AccountResolver.isAccountId(principal)
                || TrustPolicyPrincipalIds.isIdentityId(principal)
                || AwsArnUtils.isArn(principal)
                        && (!StoredPolicyForm.resolvedOnSave(principal) || principalExists.test(principal));
    }

    private static boolean isSecretsManagerAction(String action) {
        return WILDCARD.equals(action) || action.toLowerCase(Locale.ROOT).startsWith(ACTION_PREFIX);
    }

    /** Only an Allow can widen access; a wildcard principal on a Deny refuses everyone. */
    private static boolean grantsPublicAccess(JsonNode document) {
        return PolicyDocument.statementsOf(document).stream()
                .filter(statement -> "Allow".equalsIgnoreCase(JsonNodes.asText(statement.path("Effect"))))
                .anyMatch(statement -> PolicyDocument.namesEveryone(statement.path("Principal")));
    }

    private static List<String> texts(JsonNode value) {
        if (value.isMissingNode()) {
            return List.of();
        }
        List<String> texts = new ArrayList<>();
        for (JsonNode item : value.isArray() ? value : List.of(value)) {
            texts.add(item.isValueNode() && !item.isNull() ? JsonNodes.asText(item) : "");
        }
        return texts;
    }

    private static AwsException malformed(String message) {
        return new AwsException("MalformedPolicyDocumentException", message, 400);
    }
}
