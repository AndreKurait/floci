package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestConstraintCheck;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.StringNode;

/**
 * Holds the entity names of a WAFv2 request to the constraints vendored in
 * {@code aws/wafv2-request-shapes.json} by {@code tools/aws/regen_wafv2_shapes.py}, answering
 * {@code WAFInvalidParameterException}.
 */
final class WafV2RequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/wafv2-request-shapes.json", "WAFv2 request shapes",
            new RequestConstraintCheck.SmithyMessages() {
                @Override
                protected AwsException refuse(String path, String rule) {
                    int dot = path.indexOf('.');
                    String operation = path.substring(0, dot);
                    return WafV2Service.invalidParameter(resourceType(operation).name(), path.substring(dot + 1), rule);
                }
            });

    private WafV2RequestShapes() {
    }

    /** Checks the request of an operation the vendored file holds; any other passes. */
    static void check(String operation, JsonNode request) {
        if (CHECK.holds(operation)) {
            CHECK.check(operation, request);
        }
    }

    /** Checks a name for a caller that has no request body, as CloudFormation. */
    static void checkName(String operation, String name) {
        CHECK.checkMember(operation, "Name", StringNode.valueOf(name));
    }

    /** The kind of resource {@code operation} names, which is also the {@code Field} of a refusal. */
    static WafV2ResourceType resourceType(String operation) {
        if (operation.endsWith("WebACL")) {
            return WafV2ResourceType.WEB_ACL;
        }
        if (operation.endsWith("IPSet")) {
            return WafV2ResourceType.IP_SET;
        }
        return operation.endsWith("RegexPatternSet") ? WafV2ResourceType.REGEX_PATTERN_SET : WafV2ResourceType.RULE_GROUP;
    }
}
