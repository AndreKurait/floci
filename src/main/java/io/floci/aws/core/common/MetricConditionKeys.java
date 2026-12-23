package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The condition keys that say which metric a CloudWatch request is about, under a prefix the operator chooses
 * ({@code floci.services.cloudwatchmetrics.metric-condition-key-prefix}), for policies that hold a workload to metrics of
 * its own: {@code <prefix>:namespace}, {@code <prefix>:metricname}, {@code <prefix>:dimensions}, the names of its
 * dimensions, and {@code <prefix>:dimension/<Name>}, the value of one of them. AWS documents
 * {@code cloudwatch:namespace} alone, which the request condition key table reads.
 */
final class MetricConditionKeys {

    private static final String PUT = "cloudwatch:PutMetricData";
    private static final String STATISTICS = "cloudwatch:GetMetricStatistics";
    private static final Pattern DATUM =
            Pattern.compile("(?:EntityMetricData\\.member\\.\\d+\\.)?MetricData\\.member\\.\\d+\\.");

    private MetricConditionKeys() {}

    static boolean has(String action) {
        return PUT.equals(action) || STATISTICS.equals(action);
    }

    /**
     * One set of keys for each metric a Query request names: those a PutMetricData publishes, every member it numbers,
     * whatever position it gives it.
     */
    static List<Map<String, List<String>>> ofForm(String prefix, String action, Map<String, String> form) {
        Map<String, Map<String, String>> metrics = new TreeMap<>();
        form.forEach((name, value) -> {
            Matcher datum = DATUM.matcher(name);
            String metric = PUT.equals(action) && datum.lookingAt() ? datum.group() : "";
            metrics.computeIfAbsent(metric, ignored -> new LinkedHashMap<>())
                    .put(name.substring(metric.length()), value);
        });
        if (PUT.equals(action)) {
            metrics.remove("");
        }
        return metrics.values().stream().map(fields -> {
            Map<String, List<String>> dimensions = new LinkedHashMap<>();
            for (AwsQueryLists.IndexedMember member : AwsQueryLists.members(fields.keySet(), "Dimensions", null)) {
                add(dimensions, fields.get(member.prefix() + ".Name"), fields.get(member.prefix() + ".Value"));
            }
            return keys(prefix, form.get("Namespace"), fields.get("MetricName"), dimensions);
        }).toList();
    }

    /** {@link #ofForm} for a request with a JSON or CBOR body. */
    static List<Map<String, List<String>>> ofBody(String prefix, String action, JsonNode body) {
        if (body == null || !body.isObject()) {
            return List.of();
        }
        List<JsonNode> metrics = new ArrayList<>();
        if (PUT.equals(action)) {
            body.path("MetricData").forEach(metrics::add);
            body.path("EntityMetricData").forEach(entity -> entity.path("MetricData").forEach(metrics::add));
        } else {
            metrics.add(body);
        }
        return metrics.stream().map(metric -> {
            Map<String, List<String>> dimensions = new LinkedHashMap<>();
            for (JsonNode dimension : metric.path("Dimensions")) {
                add(dimensions, JsonNodes.asText(dimension.path("Name"), null),
                        JsonNodes.asText(dimension.path("Value"), null));
            }
            return keys(prefix, JsonNodes.asText(body.path("Namespace"), null),
                    JsonNodes.asText(metric.path("MetricName"), null), dimensions);
        }).toList();
    }

    private static void add(Map<String, List<String>> dimensions, String name, String value) {
        if (name != null) {
            List<String> values = dimensions.computeIfAbsent(name, ignored -> new ArrayList<>());
            if (value != null) {
                values.add(value);
            }
        }
    }

    /** A metric without dimensions gives none of their keys, which every condition operator reads as an empty set. */
    private static Map<String, List<String>> keys(String prefix, String namespace, String metric,
                                                  Map<String, List<String>> dimensions) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        if (namespace != null) {
            keys.put(prefix + ":namespace", List.of(namespace));
        }
        if (metric != null) {
            keys.put(prefix + ":metricname", List.of(metric));
        }
        if (!dimensions.isEmpty()) {
            keys.put(prefix + ":dimensions", List.copyOf(dimensions.keySet()));
        }
        dimensions.forEach((name, values) -> {
            if (!values.isEmpty()) {
                keys.put(prefix + ":dimension/" + name, List.copyOf(values));
            }
        });
        return keys;
    }
}
