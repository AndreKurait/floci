package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a role's trust policy has to compare of a token whose provider many organizations share, such as Amazon Cognito
 * or GitHub Actions, where the issuer alone does not tell whose token it is. The IAM User Guide calls these
 * identity-provider controls: "For recognized shared OpenID Connect (OIDC) identity providers (IdPs), IAM requires
 * explicit evaluation of specific claims in role trust policies." They are asked when a role is created and when its
 * trust policy is updated, and "will not be evaluated by IAM for existing OIDC role trust policies".
 */
final class IdentityProviderControls {

    /** The operators AWS's refusal names, by which a claim is compared with what the role is for. */
    private static final Set<String> OPERATORS = Set.of("StringEquals", "StringLike", "StringEqualsIgnoreCase");

    /** The operator that reads {@code *} as any value. */
    private static final String LIKE = "StringLike";

    private static final String CONTROLS = "identityProviderControls";

    /**
     * The condition keys a trust policy has to compare one of, for each shared provider as an OIDC provider's ARN names
     * it, read once from {@code aws/iam-principal-types.json}, which {@code tools/aws/regen_iam_principal_types.py}
     * generates from the table of the guide's page.
     */
    private static final class Shared {
        static final Map<String, List<String>> KEYS = VendoredResources.read(StoredPolicyForm.PRINCIPAL_TYPES_RESOURCE,
                "shared OpenID Connect providers", in -> keys(JacksonConfig.jsonMapper().readTree(in)));
    }

    private IdentityProviderControls() {
    }

    /**
     * What AWS refuses a trust policy with for {@code statement}, which lets {@code principals} assume the role with a
     * web identity: the first of them that is a shared provider whose required claims the statement does not compare.
     * Recorded for Amazon Cognito; where the guide lists more than one key for a provider, any of them is enough.
     *
     * <p>A comparison with a set qualifier or {@code IfExists} counts, since neither the guide nor a recording tells
     * what AWS makes of one.
     */
    static Optional<String> refusal(JsonNode statement, List<String> principals) {
        for (String principal : principals) {
            List<String> keys = Shared.KEYS.get(provider(principal));
            if (keys != null && !compares(statement.path("Condition"), keys)) {
                return Optional.of("Trust policy with trusted principal " + principal + " must evaluate, using "
                        + "StringEquals, StringLike or StringEqualsIgnoreCase, " + String.join(" or ", keys)
                        + " which is not scoped to all.");
            }
        }
        return Optional.empty();
    }

    /** The provider a federated principal is, its host and path: one of an account by its ARN, or one by its name. */
    private static String provider(String principal) {
        String type = IamResourceType.OIDC_PROVIDER.prefix();
        return AwsArnUtils.resourceIfArnFor(principal, "iam").filter(resource -> resource.startsWith(type))
                .map(resource -> resource.substring(type.length())).orElse(principal).toLowerCase(Locale.ROOT);
    }

    private static boolean compares(JsonNode condition, List<String> keys) {
        for (Map.Entry<String, JsonNode> comparison : condition.properties()) {
            String operator = IamPolicyEvaluator.baseOperator(comparison.getKey());
            if (OPERATORS.contains(operator) && comparison.getValue().properties().stream().anyMatch(compared ->
                    keys.stream().anyMatch(compared.getKey()::equalsIgnoreCase)
                            && !(LIKE.equals(operator) && takesAll(compared.getValue())))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether every value is nothing but {@code *}, which leaves the comparison open to every organization. One beside
     * another value counts, as neither the guide nor a recording tells what AWS makes of the two.
     */
    private static boolean takesAll(JsonNode values) {
        for (JsonNode value : values.isArray() ? values : List.of(values)) {
            String text = JsonNodes.asText(value, "");
            if (text.isEmpty() || text.chars().anyMatch(character -> character != '*')) {
                return false;
            }
        }
        return !values.isArray() || !values.isEmpty();
    }

    static Map<String, List<String>> keys(JsonNode file) {
        Map<String, List<String>> keys = new HashMap<>();
        for (JsonNode shared : file.path(CONTROLS)) {
            List<String> required = new ArrayList<>();
            for (JsonNode key : shared.path("keys")) {
                required.add(JsonNodes.asText(key, ""));
            }
            String provider = JsonNodes.asText(shared.path("provider"), "");
            if (provider.isEmpty() || required.isEmpty() || required.contains("")) {
                throw new IllegalStateException(StoredPolicyForm.PRINCIPAL_TYPES_RESOURCE
                        + " gives a shared OpenID Connect provider without its name or its condition keys: " + shared);
            }
            keys.put(provider.toLowerCase(Locale.ROOT), List.copyOf(required));
        }
        if (keys.isEmpty()) {
            throw new IllegalStateException(StoredPolicyForm.PRINCIPAL_TYPES_RESOURCE
                    + " lists no shared OpenID Connect provider");
        }
        return Map.copyOf(keys);
    }
}
