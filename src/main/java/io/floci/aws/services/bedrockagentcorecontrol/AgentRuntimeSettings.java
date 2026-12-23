package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The settings of an AgentCore runtime that Floci stores and returns without acting on them: the
 * lifecycle timeouts, the request headers a caller may pass through, the filesystems to mount, the
 * platform version and the capacity provider. Each is the API's own shape, kept as the request
 * carried it. A {@code null} member is one the request left out, which an update clears.
 */
public record AgentRuntimeSettings(JsonNode lifecycleConfiguration, JsonNode requestHeaderConfiguration,
                                   JsonNode filesystemConfigurations, String platformVersion,
                                   JsonNode capacityProviderConfiguration) {

    public static final AgentRuntimeSettings NONE = new AgentRuntimeSettings(null, null, null, null, null);

    private static final long MIN_SECONDS = 60;
    private static final long MAX_SECONDS = 1_209_600;
    private static final int MAX_HEADERS = 20;
    private static final int MAX_FILESYSTEMS = 5;
    private static final String HEADER_NAME_REGEX = "^[A-Za-z][A-Za-z0-9_-]{0,255}$";
    private static final Pattern HEADER_NAME = Pattern.compile(HEADER_NAME_REGEX);
    private static final String MOUNT_PATH_REGEX = "^/mnt/[a-zA-Z0-9._-]+/?$";
    private static final Pattern MOUNT_PATH = Pattern.compile(MOUNT_PATH_REGEX);
    private static final int MIN_MOUNT_PATH = 6;
    private static final int MAX_MOUNT_PATH = 200;
    private static final int MAX_PLATFORM_VERSION = 128;
    private static final String PLATFORM_VERSION_REGEX = "[^\\s]+";
    private static final Pattern PLATFORM_VERSION = Pattern.compile(PLATFORM_VERSION_REGEX);
    private static final String CAPACITY_PROVIDER_ARN_REGEX = "^arn:" + AwsArnUtils.PARTITION_REGEX
            + ":bedrock-agentcore:[a-z0-9-]+:[0-9]{12}:capacity-provider/[a-zA-Z][a-zA-Z0-9_]{0,47}-[a-zA-Z0-9]{10}$";
    private static final Pattern CAPACITY_PROVIDER_ARN = Pattern.compile(CAPACITY_PROVIDER_ARN_REGEX);

    /** Rejects a value outside the API's limits with the ValidationException wording of the service. */
    public void validate() {
        List<String> violations = new ArrayList<>();
        checkLifecycle(violations);
        checkRequestHeaders(violations);
        checkFilesystems(violations);
        checkPlatformVersion(violations);
        checkCapacityProvider(violations);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private void checkLifecycle(List<String> violations) {
        if (!present(lifecycleConfiguration)) {
            return;
        }
        for (String member : List.of("idleRuntimeSessionTimeout", "maxLifetime")) {
            JsonNode value = lifecycleConfiguration.path(member);
            if (!present(value)) {
                continue;
            }
            String path = "lifecycleConfiguration." + member;
            if (!value.isIntegralNumber()) {
                violations.add("Value '" + JsonNodes.asText(value) + "' at '" + path
                        + "' failed to satisfy constraint: Member must be an integer");
                continue;
            }
            String violation = SmithyValidationErrors.outOfRange(path, JsonNodes.longValue(value), MIN_SECONDS, MAX_SECONDS);
            if (violation != null) {
                violations.add(violation);
            }
        }
    }

    private void checkRequestHeaders(List<String> violations) {
        if (!present(requestHeaderConfiguration)) {
            return;
        }
        JsonNode allowlist = requestHeaderConfiguration.path("requestHeaderAllowlist");
        if (!present(allowlist)) {
            return;
        }
        String path = "requestHeaderConfiguration.requestHeaderAllowlist";
        if (!allowlist.isArray()) {
            violations.add("Value at '" + path + "' failed to satisfy constraint: Member must be a list");
            return;
        }
        String size = SmithyValidationErrors.sizeOutOfRange(path, allowlist.size(), 1, MAX_HEADERS);
        if (size != null) {
            violations.add(size);
        }
        for (int i = 0; i < allowlist.size(); i++) {
            String header = allowlist.get(i).isString() ? JsonNodes.asText(allowlist.get(i)) : null;
            String itemPath = path + "[" + i + "]";
            if (header == null) {
                violations.add("Value at '" + itemPath + "' failed to satisfy constraint: Member must be a string");
            } else if (!HEADER_NAME.matcher(header).matches()) {
                violations.add(SmithyValidationErrors.pattern(itemPath, header, HEADER_NAME_REGEX));
            }
        }
    }

    private void checkFilesystems(List<String> violations) {
        if (!present(filesystemConfigurations)) {
            return;
        }
        if (!filesystemConfigurations.isArray()) {
            violations.add("Value at 'filesystemConfigurations' failed to satisfy constraint: Member must be a list");
            return;
        }
        String size = SmithyValidationErrors.sizeOutOfRange("filesystemConfigurations",
                filesystemConfigurations.size(), 0, MAX_FILESYSTEMS);
        if (size != null) {
            violations.add(size);
        }
        for (int i = 0; i < filesystemConfigurations.size(); i++) {
            JsonNode filesystem = filesystemConfigurations.get(i);
            if (!filesystem.isObject()) {
                violations.add("Value at 'filesystemConfigurations[" + i
                        + "]' failed to satisfy constraint: Member must be a structure");
                continue;
            }
            for (Map.Entry<String, JsonNode> member : filesystem.properties()) {
                if (member.getValue().isObject()) {
                    checkMountPath(violations,
                            "filesystemConfigurations[" + i + "]." + member.getKey() + ".mountPath",
                            member.getValue().path("mountPath"));
                }
            }
        }
    }

    private void checkPlatformVersion(List<String> violations) {
        if (platformVersion == null) {
            return;
        }
        String length = SmithyValidationErrors.lengthOutOfRange("platformVersion", platformVersion, 1, MAX_PLATFORM_VERSION);
        if (length != null) {
            violations.add(length);
        }
        if (!PLATFORM_VERSION.matcher(platformVersion).matches()) {
            violations.add(SmithyValidationErrors.pattern("platformVersion", platformVersion, PLATFORM_VERSION_REGEX));
        }
    }

    private void checkCapacityProvider(List<String> violations) {
        if (!present(capacityProviderConfiguration)) {
            return;
        }
        if (!capacityProviderConfiguration.isObject()) {
            violations.add("Value at 'capacityProviderConfiguration' failed to satisfy constraint: "
                    + "Member must be a structure");
            return;
        }
        String path = "capacityProviderConfiguration.capacityProviderArn";
        JsonNode arn = capacityProviderConfiguration.path("capacityProviderArn");
        if (!present(arn)) {
            violations.add(SmithyValidationErrors.notNull(path));
        } else if (!arn.isString()) {
            violations.add("Value at '" + path + "' failed to satisfy constraint: Member must be a string");
        } else if (!CAPACITY_PROVIDER_ARN.matcher(JsonNodes.asText(arn)).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, JsonNodes.asText(arn), CAPACITY_PROVIDER_ARN_REGEX));
        }
    }

    private static void checkMountPath(List<String> violations, String path, JsonNode mountPath) {
        if (!present(mountPath)) {
            violations.add(SmithyValidationErrors.notNull(path));
            return;
        }
        String value = JsonNodes.asText(mountPath);
        String length = SmithyValidationErrors.lengthOutOfRange(path, value, MIN_MOUNT_PATH, MAX_MOUNT_PATH);
        if (length != null) {
            violations.add(length);
        }
        if (!MOUNT_PATH.matcher(value).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, value, MOUNT_PATH_REGEX));
        }
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isMissingNode() && !node.isNull();
    }
}
