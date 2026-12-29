package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.RequestConstraintCheck.ViolationOrder;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks an ECR request against the constraints vendored in {@code aws/ecr-request-shapes.json} by
 * {@code tools/aws/regen_ecr_shapes.py}. A violation is {@code InvalidParameterException} in ECR's form,
 * {@code Invalid parameter at '<member>' failed to satisfy constraint: '<rule>'}, several joined by {@code "; "}. A
 * repository's name, a registry's ID and an image's tag and digest have words of their own, and the first of them that
 * breaks a rule is answered alone. The words are those AWS's emulator evaluation suite records.
 */
final class EcrRequestShapes {

    static final String IMAGE_TAG_RULE = "must satisfy regular expression '^[a-zA-Z0-9-_.]{1,300}$'";

    private static final String ERROR_CODE = "InvalidParameterException";
    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/ecr-request-shapes.json", "ECR request shapes",
            RequestConstraintCheck.standardMessages(ERROR_CODE), new ViolationOrder(true, false, false), null,
            Violations.WITHOUT_VALUES).withCollectionForm(Violations.WITHOUT_VALUES);
    private static final Pattern VIOLATION = Pattern.compile("Value at '([^']*)' failed to satisfy constraint: (.*)",
            Pattern.DOTALL);
    /** The rule ECR names for each member it words its own way, where that isn't the model's rule itself. */
    private static final Map<String, String> OWN_PATTERNS = Map.of(
            "repositoryName", "must satisfy regular expression "
                    + "'[a-z0-9]+((\\.|_|__|-+)[a-z0-9]+)*(/[a-z0-9]+((\\.|_|__|-+)[a-z0-9]+)*)*'",
            "registryId", "must satisfy regular expression [0-9]{12}",
            "imageTag", IMAGE_TAG_RULE,
            "imageDigest", "must satisfy regular expression '[a-zA-Z0-9-_+.]{1,20}:[a-fA-F0-9]{1,128}'");
    /** The enumerations ECR lists in another order than its API model. */
    private static final Map<String, String> OWN_ORDER = Map.of(
            "[MUTABLE, IMMUTABLE, IMMUTABLE_WITH_EXCLUSION, MUTABLE_WITH_EXCLUSION]",
            "[IMMUTABLE, MUTABLE, MUTABLE_WITH_EXCLUSION, IMMUTABLE_WITH_EXCLUSION]",
            "[TAGGED, UNTAGGED, ANY]", "[UNTAGGED, ANY, TAGGED]");

    private EcrRequestShapes() {
    }

    static void checkFilters(JsonNode filters) {
        refuse(CHECK.violations("CreateRepository", "imageTagMutabilityExclusionFilters", filters));
    }

    /** Refuses a {@code value} that {@code operation}'s top-level {@code member} doesn't take; null is one left out. */
    static void checkMember(String operation, String member, Object value) {
        refuse(CHECK.violations(operation, member, JacksonConfig.jsonMapper().valueToTree(value)));
    }

    static void check(String operation, JsonNode request) {
        for (JsonNode name : request.path("repositoryNames")) {
            if (name.isString()) {
                refuse(CHECK.violations("DeleteRepository", "repositoryName", name));
            }
        }
        refuse(CHECK.violations(operation, request));
    }

    private static void refuse(List<String> violations) {
        if (violations.isEmpty()) {
            return;
        }
        List<String> texts = new ArrayList<>();
        for (String violation : violations) {
            Matcher parts = VIOLATION.matcher(violation);
            if (!parts.matches()) {
                throw new IllegalStateException("Not a violation's text: " + violation);
            }
            String member = parts.group(1);
            String rule = parts.group(2);
            if ("repositoryNames".equals(member) && rule.startsWith("Member must have length")) {
                texts.add(constraint("RepositoryNameList", rule.contains("greater") ? "Must not be empty"
                        : rule.replace("Member must", "Must")));
            } else if (!OWN_PATTERNS.containsKey(member)) {
                texts.add(constraint(member, inOwnOrder(rule)));
            } else if (texts.isEmpty()) {
                texts.add(constraint(member, ownRule(member, rule)));
                break;
            }
        }
        throw new AwsException(ERROR_CODE, String.join("; ", texts), 400);
    }

    static String constraint(String member, String rule) {
        return "Invalid parameter at '" + member + "' failed to satisfy constraint: '" + rule + "'";
    }

    private static String inOwnOrder(String rule) {
        String ordered = rule;
        for (Map.Entry<String, String> order : OWN_ORDER.entrySet()) {
            ordered = ordered.replace(order.getKey(), order.getValue());
        }
        return ordered;
    }

    private static String ownRule(String member, String rule) {
        boolean ofLength = rule.startsWith("Member must have length") && !member.startsWith("image");
        return ofLength || rule.equals("Member must not be null") ? rule.substring("Member ".length())
                : OWN_PATTERNS.get(member);
    }
}
