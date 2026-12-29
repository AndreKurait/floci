package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** Checks the modeled part of Security Hub's requests. */
final class SecurityHubRequestShapes {

    private static final JsonNode MODEL =
            VendoredResources.read("aws/securityhub-request-shapes.json", "Security Hub request shapes", input -> {
                JsonNode model = JacksonConfig.jsonMapper().readTree(input);
                ObjectNode nonEmptyString = (ObjectNode) model.path("shapes").path("NonEmptyString");
                // Java's dot excludes line breaks, but Security Hub accepts multiline non-blank text.
                nonEmptyString.put("pattern", "(?s:" + JsonNodes.asText(nonEmptyString.path("pattern")) + ")");
                return model;
            });
    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.of(MODEL,
            new RequestConstraintCheck.Messages() {
                @Override
                public AwsException type(String path, String type) {
                    return invalid(path + " must be a " + type + ".");
                }

                @Override
                public AwsException bounds(String path, String type, Long min, Long max, Number size) {
                    if ("BatchImportFindings.Findings".equals(path)) {
                        return invalid("Findings must contain between " + min + " and " + max + " findings.");
                    }
                    if (path.endsWith(".MaxResults")) {
                        return invalid("Invalid parameter 'MaxResults'. '" + size + "' is "
                                + (size.longValue() > max ? "greater than maximum value: " + max + "."
                                : "less than minimum value: '" + min + "'."));
                    }
                    return invalid(path + " must be between " + min + " and " + max + ".");
                }

                @Override
                public AwsException pattern(String path, String pattern) {
                    return invalid(path + " does not match the modeled pattern.");
                }

                @Override
                public AwsException enumValue(String path, List<String> values) {
                    return invalid(path + " must be one of " + values + ".");
                }

                @Override
                public AwsException required(String path) {
                    return invalid(path + " is required.");
                }
            });

    private SecurityHubRequestShapes() {
    }

    static void checkFindingsSize(int size) {
        CHECK.checkListSize("BatchImportFindings", "Findings", size);
    }

    static void checkFinding(JsonNode finding) {
        JsonNode modeled = finding.deepCopy();
        if (modeled instanceof ObjectNode object) {
            object.remove("VerificationState");
        }
        CHECK.checkShape("AwsSecurityFinding", modeled);
    }

    static void checkInitialVerificationState(JsonNode value) {
        CHECK.checkShape("VerificationState", value);
    }

    static void check(String operation, JsonNode request) {
        CHECK.check(operation, request);
    }

    /** The request with the member its path gives, which the model lists with those of the body. */
    static JsonNode withPathMember(JsonNode body, String member, String value) {
        return body instanceof ObjectNode object ? object.deepCopy().put(member, value) : body;
    }

    /** The shape of a finding attribute's filters, {@code StringFilterList} for one, null for no attribute. */
    static String filterKind(String attribute) {
        return JsonNodes.asText(MODEL.path("shapes").path("AwsSecurityFindingFilters").path("members")
                .path(attribute), null);
    }

    /** Whether an automation rule may look at the attribute. */
    static boolean isCriterion(String attribute) {
        return MODEL.path("shapes").path("AutomationRulesFindingFilters").path("members").has(attribute);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }
}
