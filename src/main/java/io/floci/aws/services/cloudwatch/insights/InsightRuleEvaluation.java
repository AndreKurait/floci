package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.insights.model.InsightRule;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsException;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleDefinition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.MissingNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * How Floci counts what a rule selects, for the part of the rule syntax it evaluates: Count rules on JSON log events,
 * with plain JSON paths and StartsWith filters. {@link #of} is empty for the other rules, which are stored and get no
 * report instead of an empty one: rules of the rest of the syntax, of transformed log events, and of the schemas
 * {@code stored-insight-rule-schemas} names.
 */
public record InsightRuleEvaluation(List<String> groups, List<String> keys, List<Filter> filters) {
    private static final String SCHEMA = "CloudWatchLogRule/1";
    private static final ObjectReader JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build().readerFor(JsonNode.class);
    private static final Pattern PATH = Pattern.compile(
            "\\$(?:\\.[A-Za-z][A-Za-z0-9]*(?:\\[[0-9]+\\])*)+");
    private static final Pattern COMPONENT = Pattern.compile("\\.([A-Za-z][A-Za-z0-9]*)|\\[([0-9]+)\\]");

    public record Filter(String path, List<String> prefixes) {}

    /** Refuses a definition that is neither one of the documented syntax nor of a schema in {@code storedSchemas}. */
    static void check(String definition, Collection<String> storedSchemas) {
        if (definition != null && (definition.length() > 8192
                || definition.chars().anyMatch(character -> character > 127))) {
            throw invalid("RuleDefinition must contain 1 to 8192 ASCII characters.");
        }
        if (definition == null || !isOfStoredSchema(definition, storedSchemas)) {
            InsightRuleDefinition.schemaOf(definition);
        }
    }

    private static boolean isOfStoredSchema(String definition, Collection<String> storedSchemas) {
        JsonNode schema = read(definition).path("Schema");
        return schema.path("Version").isIntegralNumber() && !SCHEMA.equals(schemaOf(definition))
                && storedSchemas.contains(JsonNodes.asText(schema.path("Name")));
    }

    /** The schema of a stored definition as DescribeInsightRules gives it: its name and version. */
    public static String schemaOf(String definition) {
        JsonNode schema = read(definition).path("Schema");
        return JsonNodes.asText(schema.path("Name")) + "/" + JsonNodes.asText(schema.path("Version"));
    }

    /** How Floci evaluates {@code rule}, or empty when it only stores it. */
    static Optional<InsightRuleEvaluation> of(InsightRule rule) {
        return rule.applyOnTransformedLogs() ? Optional.empty() : of(rule.definition());
    }

    private static Optional<InsightRuleEvaluation> of(String definition) {
        JsonNode root = read(definition);
        JsonNode contribution = root.path("Contribution");
        if (!SCHEMA.equals(schemaOf(definition)) || !root.path("LogGroupNames").isArray()
                || !"JSON".equals(JsonNodes.asText(root.path("LogFormat")))
                || !"Count".equals(JsonNodes.asText(root.path("AggregateOn")))) {
            return Optional.empty();
        }
        List<String> keys = JsonNodes.asTexts(contribution.path("Keys"));
        List<Filter> filters = new ArrayList<>();
        for (JsonNode filter : contribution.path("Filters")) {
            if (!filter.path("StartsWith").isArray()) {
                return Optional.empty();
            }
            filters.add(new Filter(JsonNodes.asText(filter.path("Match")), JsonNodes.asTexts(filter.path("StartsWith"))));
        }
        return Stream.concat(keys.stream(), filters.stream().map(Filter::path))
                .allMatch(path -> PATH.matcher(path).matches())
                ? Optional.of(new InsightRuleEvaluation(JsonNodes.asTexts(root.path("LogGroupNames")), keys, filters))
                : Optional.empty();
    }

    private static JsonNode read(String definition) {
        try {
            JsonNode root = JSON.readValue(definition);
            return root == null ? MissingNode.getInstance() : root;
        } catch (JacksonException malformed) {
            return MissingNode.getInstance();
        }
    }

    List<String> contribution(String group, String message) {
        if (message == null || groups.stream().noneMatch(pattern -> pattern.endsWith("*")
                ? group.startsWith(pattern.substring(0, pattern.length() - 1)) : group.equals(pattern))) {
            return List.of();
        }
        JsonNode event;
        try {
            event = JSON.readValue(message);
        } catch (JacksonException ignored) {
            // A log message outside the supported JSON grammar does not contribute.
            return List.of();
        }
        if (event == null || !event.isObject()) {
            return List.of();
        }
        for (Filter filter : filters) {
            String value = value(event, filter.path());
            if (value == null || filter.prefixes().stream().noneMatch(value::startsWith)) {
                return List.of();
            }
        }
        List<String> values = new ArrayList<>();
        for (String key : keys) {
            String value = value(event, key);
            if (value == null) {
                return List.of();
            }
            values.add(truncatedKey(value));
        }
        return List.copyOf(values);
    }

    private static String value(JsonNode event, String path) {
        JsonNode value = event;
        Matcher components = COMPONENT.matcher(path);
        while (components.find()) {
            if (value == null) {
                return null;
            }
            if (components.group(1) != null) {
                value = value.isObject() ? value.get(components.group(1)) : null;
            } else {
                try {
                    value = value.isArray() ? value.get(Integer.parseInt(components.group(2))) : null;
                } catch (NumberFormatException ignored) {
                    // An index beyond Java's range cannot name an element of a stored JSON array.
                    return null;
                }
            }
        }
        if (value != null && value.isNumber()
                && value.decimalValue().abs().compareTo(BigDecimal.valueOf(1_000_000_000L)) > 0) {
            return null;
        }
        return value != null && (value.isString() || value.isNumber()) ? JsonNodes.asText(value) : null;
    }

    private static String truncatedKey(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 1024) {
            return value;
        }
        int length = 1024;
        while ((bytes[length] & 0xc0) == 0x80) {
            length--;
        }
        return new String(bytes, 0, length, StandardCharsets.UTF_8);
    }

    static AwsException invalid(String message) {
        return CloudWatchMetricsException.invalidParameterValue(message);
    }

    static AwsException unsupported(String message) {
        return new AwsException("UnsupportedOperation", message, 400);
    }
}
