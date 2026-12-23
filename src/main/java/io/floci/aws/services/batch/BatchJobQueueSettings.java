package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Request validation for the job queue members that are stored as lists of small records. */
final class BatchJobQueueSettings {
    private static final Set<String> TIME_LIMIT_ACTIONS = Set.of("CANCEL", "TERMINATE");
    private static final String TIME_LIMIT_STATE = "RUNNABLE";
    private static final int MIN_TIME_LIMIT_SECONDS = 600;
    private static final int MAX_TIME_LIMIT_SECONDS = 86400;

    private BatchJobQueueSettings() {
    }

    /** The job state time limit actions of a request, each as action, maxTimeSeconds, reason and state. */
    static List<Map<String, Object>> jobStateTimeLimitActions(JsonNode node) {
        List<Map<String, Object>> actions = new ArrayList<>();
        for (JsonNode item : items(node, "jobStateTimeLimitActions")) {
            String action = text(item, "action");
            if (action == null || !TIME_LIMIT_ACTIONS.contains(action)) {
                throw client("jobStateTimeLimitActions action must be one of CANCEL, TERMINATE.");
            }
            if (!TIME_LIMIT_STATE.equals(text(item, "state"))) {
                throw client("jobStateTimeLimitActions state must be " + TIME_LIMIT_STATE + ".");
            }
            String reason = text(item, "reason");
            if (reason == null || reason.isBlank()) {
                throw client("jobStateTimeLimitActions reason is required.");
            }
            int maxTimeSeconds = JsonNodes.asInt(item.path("maxTimeSeconds"), -1);
            if (maxTimeSeconds < MIN_TIME_LIMIT_SECONDS || maxTimeSeconds > MAX_TIME_LIMIT_SECONDS) {
                throw client("jobStateTimeLimitActions maxTimeSeconds must be between "
                        + MIN_TIME_LIMIT_SECONDS + " and " + MAX_TIME_LIMIT_SECONDS + ".");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("reason", reason);
            entry.put("state", TIME_LIMIT_STATE);
            entry.put("maxTimeSeconds", maxTimeSeconds);
            entry.put("action", action);
            actions.add(entry);
        }
        return actions;
    }

    /** The service environment order of a request, each as order and serviceEnvironment. */
    static List<Map<String, Object>> serviceEnvironmentOrder(JsonNode node) {
        List<Map<String, Object>> orders = new ArrayList<>();
        for (JsonNode item : items(node, "serviceEnvironmentOrder")) {
            String serviceEnvironment = text(item, "serviceEnvironment");
            if (serviceEnvironment == null || serviceEnvironment.isBlank()) {
                throw client("serviceEnvironmentOrder serviceEnvironment is required.");
            }
            int order = JsonNodes.asInt(item.path("order"), Integer.MIN_VALUE);
            if (order == Integer.MIN_VALUE) {
                throw client("serviceEnvironmentOrder order is required.");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("order", order);
            entry.put("serviceEnvironment", serviceEnvironment);
            orders.add(entry);
        }
        return orders;
    }

    private static Iterable<JsonNode> items(JsonNode node, String member) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw client(member + " must be a list.");
        }
        return node;
    }

    private static String text(JsonNode item, String field) {
        return item != null && item.hasNonNull(field) ? JsonNodes.asText(item.path(field)) : null;
    }

    private static AwsException client(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
