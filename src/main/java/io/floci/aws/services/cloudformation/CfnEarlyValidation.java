package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.ValidationFinding;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The checks CloudFormation runs on a template's resources before it provisions any of them, which fail the stack or
 * the change set as a whole: measured on AWS (us-east-1, 2026-12-16), an {@code AWS::StepFunctions::Activity} whose
 * {@code Name} is 81 characters long fails the create with no event of the resource and no call to Step Functions;
 * the stack is {@code CREATE_FAILED} "Validation failed with 1 error(s). Call DescribeEvents to retrieve the full list
 * of issues with resource and property details, resolve each error, then retry the operation.", then
 * {@code ROLLBACK_IN_PROGRESS} "Validation failure detected. See the operation's FAILED event for details.", and
 * DescribeEvents gives the issue as "#/Name: expected maxLength: 80, actual: 81". ValidateTemplate passes the same
 * template. A name with a space or a {@code <} is not checked here: the service refuses it, and the resource fails
 * with the service's message, as on AWS.
 *
 * <p>Only the property checks measured are made: a value this reads is a literal, or a parameter's, which
 * CloudFormation has before it provisions anything; a value another resource gives is the service's to check.
 *
 * <p>A resource the operation creates must not have a name the account already gave to one of its type
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/validate-stack-deployments.html). All of them are
 * reported at once, and nothing is created, where the resource's handler would refuse the name only once the resources
 * before it are made.
 */
final class CfnEarlyValidation {

    /** The longest name the resource schema gives an activity (its {@code maxLength}), the service's limit too. */
    static final int ACTIVITY_NAME_MAX_LENGTH = 80;

    static final String PROPERTY_VALIDATION = "PROPERTY_VALIDATION";
    static final String NAME_CONFLICT_VALIDATION = "NAME_CONFLICT_VALIDATION";

    private CfnEarlyValidation() {
    }

    /** Finds the resource that already has the name the template gives one the operation creates. */
    interface TakenNames {
        /** Its identifier; empty when there is none, when the name is not known yet, or for a resource not created. */
        Optional<String> of(String logicalId, String resourceType, JsonNode definition);
    }

    /**
     * What is wrong with the resources of the template whose condition holds, as DescribeEvents gives it; empty when
     * there is nothing.
     */
    static List<ValidationFinding> findings(JsonNode resources, Map<String, Boolean> conditions,
                                            Map<String, String> parameters, TakenNames taken, Supplier<Instant> now) {
        List<ValidationFinding> findings = new ArrayList<>();
        if (resources == null || !resources.isObject()) {
            return findings;
        }
        for (Map.Entry<String, JsonNode> resource : resources.properties()) {
            String condition = JsonNodes.asText(resource.getValue().path("Condition"), null);
            if (condition != null && !conditions.getOrDefault(condition, false)) {
                continue;
            }
            String type = JsonNodes.asText(resource.getValue().path("Type"), null);
            if ("AWS::StepFunctions::Activity".equals(type)) {
                String name = known(resource.getValue().path("Properties").path("Name"), parameters);
                int length = name == null ? 0 : name.codePointCount(0, name.length());
                if (length > ACTIVITY_NAME_MAX_LENGTH) {
                    findings.add(ValidationFinding.of(now.get(), resource.getKey(), type, PROPERTY_VALIDATION,
                            "#/Name: expected maxLength: " + ACTIVITY_NAME_MAX_LENGTH + ", actual: " + length,
                            "/Properties/Name"));
                }
            }
            if (type != null) {
                taken.of(resource.getKey(), type, resource.getValue()).ifPresent(identifier ->
                        findings.add(ValidationFinding.of(now.get(), resource.getKey(), type, NAME_CONFLICT_VALIDATION,
                                "Resource of type '" + type + "' with identifier '" + identifier
                                        + "' already exists.", "")));
            }
        }
        return findings;
    }

    /** A change set's reason for having failed with {@code findings}. */
    static String changeSetReason(List<ValidationFinding> findings) {
        String validations = findings.stream()
                .map(finding -> NAME_CONFLICT_VALIDATION.equals(finding.validationName())
                        ? "AWS::EarlyValidation::ResourceExistenceCheck" : "AWS::EarlyValidation::PropertyValidation")
                .distinct().sorted().collect(Collectors.joining(", ", "[", "]"));
        return findings.size() == 1
                ? "The following hook(s)/validation failed: " + validations
                        + ". To troubleshoot Early Validation errors, use the DescribeEvents API for detailed failure"
                        + " information."
                : "Validation failed with " + findings.size()
                        + " error(s). The following validation(s) failed: " + validations
                        + ". Call DescribeEvents for details.";
    }

    /** The stack's reason for failing the operation with {@code count} findings. */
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
