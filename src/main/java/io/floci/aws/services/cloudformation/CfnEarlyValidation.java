package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The property checks CloudFormation runs on a template's resources before it provisions any of them, which fail the
 * stack as a whole: measured on AWS (us-east-1, 2026-12-16), an {@code AWS::StepFunctions::Activity} whose
 * {@code Name} is 81 characters long fails the create with no event of the resource and no call to Step Functions;
 * the stack is {@code CREATE_FAILED} "Validation failed with 1 error(s). Call DescribeEvents to retrieve the full list
 * of issues with resource and property details, resolve each error, then retry the operation.", then
 * {@code ROLLBACK_IN_PROGRESS} "Validation failure detected. See the operation's FAILED event for details.", and
 * DescribeEvents gives the issue as "#/Name: expected maxLength: 80, actual: 81". ValidateTemplate passes the same
 * template. A name with a space or a {@code <} is not checked here: the service refuses it, and the resource fails
 * with the service's message, as on AWS.
 *
 * <p>Only the checks measured are made: a value this reads is a literal, or a parameter's, which CloudFormation has
 * before it provisions anything; a value another resource gives is the service's to check.
 */
final class CfnEarlyValidation {

    /** The longest name the resource schema gives an activity (its {@code maxLength}), the service's limit too. */
    static final int ACTIVITY_NAME_MAX_LENGTH = 80;

    private CfnEarlyValidation() {
    }

    /**
     * The issues of the resources a create provisions, those whose condition holds, each as DescribeEvents gives it
     * ("#/Name: expected maxLength: 80, actual: 81"); empty when there are none.
     */
    static List<String> issues(JsonNode resources, Map<String, Boolean> conditions, Map<String, String> parameters) {
        List<String> issues = new ArrayList<>();
        if (resources == null || !resources.isObject()) {
            return issues;
        }
        for (Map.Entry<String, JsonNode> resource : resources.properties()) {
            String condition = JsonNodes.asText(resource.getValue().path("Condition"), null);
            if (condition != null && !conditions.getOrDefault(condition, false)) {
                continue;
            }
            if ("AWS::StepFunctions::Activity".equals(JsonNodes.asText(resource.getValue().path("Type"), null))) {
                String name = known(resource.getValue().path("Properties").path("Name"), parameters);
                int length = name == null ? 0 : name.codePointCount(0, name.length());
                if (length > ACTIVITY_NAME_MAX_LENGTH) {
                    issues.add("#/Name: expected maxLength: " + ACTIVITY_NAME_MAX_LENGTH + ", actual: " + length);
                }
            }
        }
        return issues;
    }

    /** The stack's reason for failing the create with {@code count} issues. */
    static String failedReason(int count) {
        return "Validation failed with " + count + " error(s). Call DescribeEvents to retrieve the full list of issues"
                + " with resource and property details, resolve each error, then retry the operation.";
    }

    /** The stack's reason for the rollback such a failure starts. */
    static final String ROLLBACK_REASON = "Validation failure detected. See the operation's FAILED event for details.";

    /** A property's value as CloudFormation knows it before provisioning: a literal, or a parameter's; else null. */
    private static String known(JsonNode value, Map<String, String> parameters) {
        if (value.isString()) {
            return JsonNodes.asText(value);
        }
        if (value.isObject() && value.size() == 1 && value.path("Ref").isString()) {
            return parameters.get(JsonNodes.asText(value.path("Ref")));
        }
        return null;
    }
}
