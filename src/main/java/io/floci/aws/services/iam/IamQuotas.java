package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;

/**
 * The size the inline policies of an IAM user, group or role can reach together, the size of a managed policy and
 * whether white space counts in either, as the IAM user guide's character limits give them: "User policy size can't
 * exceed 2,048 characters", "The size of each managed policy can't exceed 6,144 characters", "IAM doesn't count white
 * space when calculating the size of a policy against these limits"; and the default length of a role's trust policy
 * from the General Reference's table of IAM quotas. The table is the vendored
 * {@code aws/iam-quotas.json}, generated from the user guide's page of IAM and AWS STS quotas and the General
 * Reference's page of IAM quotas by {@code tools/aws/fetch_iam_quotas.py}. A missing or malformed file is a build
 * defect, so loading fails rather than leaving a policy unlimited.
 */
public final class IamQuotas {

    static final String RESOURCE_NAME = "aws/iam-quotas.json";

    private static final String TRUST_POLICY_LENGTH = "Role trust policy length";

    private record PolicySizes(Map<String, Integer> inline, int managed, int trust, int trustAtMost,
                               boolean whiteSpaceCounted) {
    }

    private static final class Holder {
        static final PolicySizes POLICY_SIZES = VendoredResources.read(RESOURCE_NAME, "IAM quotas",
                IamQuotas::policySizes);
    }

    private static final class AccountQuotas {
        static final Map<String, Integer> DEFAULTS = VendoredResources.read(RESOURCE_NAME, "IAM account quotas",
                IamQuotas::accountQuotas);
    }

    private IamQuotas() {
    }

    private static PolicySizes policySizes(InputStream input) throws IOException {
        JsonNode table = JacksonConfig.jsonMapper().readTree(input);
        JsonNode inline = table.path("inlinePolicySizes");
        JsonNode managed = table.path("managedPolicySize");
        JsonNode sizes = inline.path("sizes");
        JsonNode counted = inline.path("whiteSpace").path("counted");
        // The guide has one note for the inline policies and one for a managed policy, and they say the same.
        if (!sizes.isObject() || sizes.isEmpty() || !counted.isBoolean()
                || !counted.equals(managed.path("whiteSpace").path("counted"))) {
            throw new IllegalStateException("Malformed IAM quota table: " + inline + ", " + managed);
        }
        Map<String, Integer> byEntity = new HashMap<>();
        for (Map.Entry<String, JsonNode> size : sizes.properties()) {
            byEntity.put(size.getKey(), size(size.getValue()));
        }
        JsonNode trust = null;
        for (JsonNode quota : table.path("accountQuotas")) {
            if (TRUST_POLICY_LENGTH.equals(quota.path("name").asString(null))) {
                trust = quota.path("default");
            }
        }
        return new PolicySizes(Map.copyOf(byEntity), size(managed.path("size")), size(trust),
                trustPolicySizeAtMost(table.path("automaticIncreases")), counted.asBoolean());
    }

    /** What AWS raises the quota to at most, which the guide gives as {@code 8192 characters}. */
    private static int trustPolicySizeAtMost(JsonNode increases) {
        for (JsonNode increase : increases) {
            String maximum = increase.path("maximum").asString("");
            if (TRUST_POLICY_LENGTH.equals(increase.path("resource").asString(null))
                    && maximum.matches("[1-9]\\d{0,8} characters")) {
                return Integer.parseInt(maximum.substring(0, maximum.indexOf(' ')));
            }
        }
        throw new IllegalStateException(
                "Malformed IAM quota table: " + increases + " raises no " + TRUST_POLICY_LENGTH);
    }

    private static int size(JsonNode value) {
        if (value == null || !value.isInt() || value.asInt() <= 0) {
            throw new IllegalStateException("Malformed IAM quota table: " + value + " is no size of a policy");
        }
        return value.asInt();
    }

    private static Map<String, Integer> accountQuotas(InputStream input) throws IOException {
        JsonNode rows = JacksonConfig.jsonMapper().readTree(input).path("accountQuotas");
        if (!rows.isArray() || rows.isEmpty()) {
            throw new IllegalStateException("Malformed IAM quota table: no accountQuotas");
        }
        Map<String, Integer> defaults = new HashMap<>();
        for (JsonNode row : rows) {
            JsonNode value = row.path("default");
            if (!row.path("name").isString() || !value.isInt() || value.asInt() <= 0) {
                throw new IllegalStateException("Malformed IAM quota table: " + row);
            }
            defaults.put(row.path("name").asString(), value.asInt());
        }
        return Map.copyOf(defaults);
    }

    /**
     * The default the General Reference's table of IAM quotas gives the quota it names {@code name}, as it writes the
     * name ({@code "MFA devices per user"}).
     *
     * @throws IllegalStateException when the table has no such row
     */
    public static int accountQuota(String name) {
        Integer value = AccountQuotas.DEFAULTS.get(name);
        if (value == null) {
            throw new IllegalStateException("The IAM quota table has no quota " + name);
        }
        return value;
    }

    /**
     * The size the inline policies of an {@code entity}, the guide's name of it lower-cased ({@code user},
     * {@code group}, {@code role}), can reach together.
     *
     * @throws IllegalStateException when the guide gives no size for the entity
     */
    public static int inlinePolicySize(String entity) {
        Integer size = Holder.POLICY_SIZES.inline().get(entity);
        if (size == null) {
            throw new IllegalStateException("The IAM quota table gives no inline policy size of a " + entity);
        }
        return size;
    }

    /** The size one version of a customer managed policy can have. */
    static int managedPolicySize() {
        return Holder.POLICY_SIZES.managed();
    }

    /**
     * The size a role's trust policy can have: the default of a quota AWS raises on request, or what configuration
     * says it is raised to.
     *
     * @throws IllegalStateException when AWS raises the quota to no such size
     */
    static int trustPolicySize(OptionalInt raised) {
        PolicySizes sizes = Holder.POLICY_SIZES;
        int size = raised.orElse(sizes.trust());
        if (size < sizes.trust() || size > sizes.trustAtMost()) {
            throw new IllegalStateException("floci.services.iam.role-trust-policy-length is " + size
                    + ", and has to be from " + sizes.trust() + " to " + sizes.trustAtMost());
        }
        return size;
    }

    /**
     * The size of a policy document as IAM counts it against these limits, white space left out unless it counts. The
     * guide says so of inline and managed policies; for a trust policy it says nothing, and Floci counts it alike.
     */
    public static int policySize(String document) {
        if (Holder.POLICY_SIZES.whiteSpaceCounted()) {
            return document.length();
        }
        return (int) document.chars().filter(character -> !Character.isWhitespace(character)).count();
    }
}
