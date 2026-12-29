package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsArnUtils;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/** Shared canonical identity for the handler, primary IAM action and tagged create. */
public final class MemoryDbParameterGroupTarget {
    private static final Set<String> GROUP_ACTIONS = Set.of(
            "memorydb:CreateParameterGroup", "memorydb:DeleteParameterGroup",
            "memorydb:DescribeParameterGroups", "memorydb:DescribeParameters",
            "memorydb:UpdateParameterGroup", "memorydb:ResetParameterGroup");
    private static final Set<String> TAG_ACTIONS = Set.of(
            "memorydb:ListTags", "memorydb:TagResource", "memorydb:UntagResource");
    private static final String PREFIX = MemoryDbResourceType.PARAMETER_GROUP.prefix();

    private MemoryDbParameterGroupTarget() {}

    public static boolean claims(String operation, JsonNode body) {
        return operation != null && (GROUP_ACTIONS.contains(operation)
                || TAG_ACTIONS.contains(operation) && isGroupArn(text(body, "ResourceArn")));
    }

    public static boolean isGroupArn(String value) {
        if (!AwsArnUtils.isArn(value)) {
            return false;
        }
        try {
            return AwsArnUtils.parse(value).resource().startsWith(PREFIX);
        } catch (IllegalArgumentException failure) {
            return false;
        }
    }

    private static String text(JsonNode body, String name) {
        JsonNode value = body == null ? null : body.get(name);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
