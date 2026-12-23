package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Request validation for the compute environment members that CreateComputeEnvironment and
 * UpdateComputeEnvironment take besides the name, type, state, role and compute resources: the
 * context, the unmanaged vCPU count, the ECS settings, the EKS configuration and the update policy.
 */
final class BatchComputeEnvironmentSettings {
    private static final Set<String> CONTAINER_INSIGHTS = Set.of("ENABLED", "ENHANCED", "DISABLED");
    private static final Set<String> ACCESS_ENTRY_STATES = Set.of("ENABLED", "DISABLED", "INHERIT_FROM_CLUSTER");
    private static final long MIN_JOB_TIMEOUT_MINUTES = 1;
    private static final long MAX_JOB_TIMEOUT_MINUTES = 360;

    private BatchComputeEnvironmentSettings() {
    }

    /** The {@code context} of a request, or null when it has none. */
    static String context(JsonNode node) {
        if (absent(node)) {
            return null;
        }
        if (!node.isString()) {
            throw client("context must be a string.");
        }
        return node.stringValue();
    }

    /** The {@code unmanagedvCpus} of a request, or null when it has none. */
    static Integer unmanagedvCpus(JsonNode node) {
        if (absent(node)) {
            return null;
        }
        int count = node.isNumber() || node.isString() ? JsonNodes.asInt(node, -1) : -1;
        if (count < 0) {
            throw client("unmanagedvCpus must be a non-negative integer.");
        }
        return count;
    }

    /** The {@code ecsSettings} of a request, as the object the request carried. */
    static Map<String, Object> ecsSettings(JsonNode node) {
        requireObject(node, "ecsSettings");
        Map<String, Object> settings = new LinkedHashMap<>();
        if (!absent(node.path("containerInsights"))) {
            String insights = JsonNodes.asText(node.path("containerInsights"));
            if (!CONTAINER_INSIGHTS.contains(insights)) {
                throw client("ecsSettings.containerInsights must be one of " + CONTAINER_INSIGHTS + ".");
            }
            settings.put("containerInsights", insights);
        }
        return settings;
    }

    /**
     * The {@code eksConfiguration} of a create request: the cluster and namespace are required,
     * the access entry optional.
     */
    static Map<String, Object> eksConfiguration(JsonNode node) {
        requireObject(node, "eksConfiguration");
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("eksClusterArn", requiredText(node, "eksClusterArn"));
        configuration.put("kubernetesNamespace", requiredText(node, "kubernetesNamespace"));
        Map<String, Object> accessEntry = accessEntry(node);
        if (accessEntry != null) {
            configuration.put("accessEntry", accessEntry);
        }
        return configuration;
    }

    /**
     * The {@code accessEntry} of an {@code eksConfiguration}, or null when it has none: the one
     * member UpdateComputeEnvironment takes of that structure.
     */
    static Map<String, Object> accessEntry(JsonNode eksConfiguration) {
        JsonNode node = eksConfiguration.path("accessEntry");
        if (absent(node)) {
            return null;
        }
        requireObject(node, "eksConfiguration.accessEntry");
        Map<String, Object> entry = new LinkedHashMap<>();
        if (!absent(node.path("desiredState"))) {
            String state = JsonNodes.asText(node.path("desiredState"));
            if (!ACCESS_ENTRY_STATES.contains(state)) {
                throw client("eksConfiguration.accessEntry.desiredState must be one of "
                        + ACCESS_ENTRY_STATES + ".");
            }
            entry.put("desiredState", state);
        }
        return entry;
    }

    /** The {@code eksConfiguration} an update request carries, checked as far as an update reads it. */
    static void requireUpdatableEksConfiguration(JsonNode node) {
        requireObject(node, "eksConfiguration");
        accessEntry(node);
    }

    /** The {@code updatePolicy} of a request, with its flag and timeout normalized. */
    static Map<String, Object> updatePolicy(JsonNode node) {
        requireObject(node, "updatePolicy");
        Map<String, Object> policy = new LinkedHashMap<>();
        JsonNode terminate = node.path("terminateJobsOnUpdate");
        if (!absent(terminate)) {
            policy.put("terminateJobsOnUpdate", flag(terminate));
        }
        JsonNode timeout = node.path("jobExecutionTimeoutMinutes");
        if (!absent(timeout)) {
            long minutes = timeout.isNumber() || timeout.isString()
                    ? JsonNodes.asLong(timeout, Long.MIN_VALUE) : Long.MIN_VALUE;
            if (minutes < MIN_JOB_TIMEOUT_MINUTES || minutes > MAX_JOB_TIMEOUT_MINUTES) {
                throw client("updatePolicy.jobExecutionTimeoutMinutes must be between "
                        + MIN_JOB_TIMEOUT_MINUTES + " and " + MAX_JOB_TIMEOUT_MINUTES + ".");
            }
            policy.put("jobExecutionTimeoutMinutes", minutes);
        }
        return policy;
    }

    private static boolean flag(JsonNode node) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        String text = node.isString() ? node.stringValue().trim() : "";
        if ("true".equals(text) || "false".equals(text)) {
            return Boolean.parseBoolean(text);
        }
        throw client("updatePolicy.terminateJobsOnUpdate must be a boolean.");
    }

    private static String requiredText(JsonNode node, String member) {
        String text = absent(node.path(member)) ? null : JsonNodes.asText(node.path(member));
        if (text == null || text.isBlank()) {
            throw client("eksConfiguration." + member + " is required.");
        }
        return text;
    }

    private static void requireObject(JsonNode node, String member) {
        if (node == null || !node.isObject()) {
            throw client(member + " must be an object.");
        }
    }

    private static boolean absent(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode();
    }

    private static AwsException client(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
