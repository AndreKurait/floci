package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The CloudWatch embedded metric format: a log event that names which of its own members are metrics. AWS specifies it
 * with the declarations in a member {@code _aws}. The older form, {@code "Version": "0"}, has them at the root, as the
 * performance log events of Container Insights do.
 *
 * @see <a href="https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch_Embedded_Metric_Format_Specification.html">
 *     Specification: Embedded metric format</a>
 */
public final class EmbeddedMetricFormat {

    /** The metrics that a log event declares for one namespace, each with its value. */
    public record Declared(String namespace, List<MetricDatum> datums) {
    }

    private static final ObjectReader WHOLE_DOCUMENT =
            JacksonConfig.jsonMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String DIRECTIVES = "CloudWatchMetrics";
    private static final int MAX_METRICS = 100;
    private static final int MAX_VALUES = 100;
    private static final int MAX_NAME_LENGTH = 255;
    private static final int MAX_DIMENSIONS = 30;
    private static final int MAX_DIMENSION_NAME_LENGTH = 250;
    private static final int MAX_DIMENSION_VALUE_LENGTH = 1024;
    private static final Duration MAX_PAST = Duration.ofDays(14);
    private static final Duration MAX_FUTURE = Duration.ofHours(2);
    private static final Pattern PRINTABLE_AND_NOT_BLANK = Pattern.compile("[ -~]*[!-~][ -~]*");

    private EmbeddedMetricFormat() {
    }

    /**
     * What {@code message} declares, as CloudWatch extracts it: nothing from an event that is not a JSON document of
     * this form, has a timestamp out of range or exceeds a limit that AWS sets for the whole event. A namespace, set
     * of dimensions or metric that breaks a rule of its own is left out alone.
     */
    public static List<Declared> read(String message, Instant now) {
        // Most log events are no such document, and each one passes here.
        if (message == null || !message.contains("\"" + DIRECTIVES + "\"")) {
            return List.of();
        }
        JsonNode event;
        try {
            event = WHOLE_DOCUMENT.readTree(message);
        } catch (JacksonException notJson) {
            return List.of();
        }
        JsonNode metadata = event.path("_aws");
        if (!metadata.isObject() && "0".equals(JsonNodes.asText(event.path("Version")))) {
            metadata = event;
        }
        JsonNode directives = metadata.path(DIRECTIVES);
        Long timestamp = timestamp(metadata.path("Timestamp"), now);
        if (!directives.isArray() || timestamp == null || exceedsALimit(directives, event)) {
            return List.of();
        }
        List<Declared> declared = new ArrayList<>();
        for (JsonNode directive : directives) {
            String namespace = text(directive.path("Namespace"), MAX_NAME_LENGTH);
            List<MetricDatum> datums = namespace == null ? List.of() : datums(directive, event, timestamp);
            if (!datums.isEmpty()) {
                declared.add(new Declared(namespace, datums));
            }
        }
        return declared;
    }

    /** In seconds, or null out of the range that AWS takes. Version 0 writes it as a string, too. */
    private static Long timestamp(JsonNode milliseconds, Instant now) {
        try {
            Instant time = Instant.ofEpochMilli(Long.parseLong(JsonNodes.asText(milliseconds)));
            return time.isBefore(now.minus(MAX_PAST)) || time.isAfter(now.plus(MAX_FUTURE)) ? null
                    : time.getEpochSecond();
        } catch (NumberFormatException missingOrNoNumber) {
            return null;
        }
    }

    private static boolean exceedsALimit(JsonNode directives, JsonNode event) {
        int metrics = 0;
        for (JsonNode directive : directives) {
            for (JsonNode metric : directive.path("Metrics")) {
                JsonNode value = event.path(JsonNodes.asText(metric.path("Name")));
                if (++metrics > MAX_METRICS || value.isArray() && value.size() > MAX_VALUES) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Each metric of the directive once for each of its sets of dimensions. */
    private static List<MetricDatum> datums(JsonNode directive, JsonNode event, long timestamp) {
        List<MetricDatum> datums = new ArrayList<>();
        for (JsonNode names : directive.path("Dimensions")) {
            List<Dimension> dimensions = dimensions(names, event);
            if (dimensions == null) {
                continue;
            }
            for (JsonNode metric : directive.path("Metrics")) {
                String name = text(metric.path("Name"), MAX_NAME_LENGTH);
                String unit = JsonNodes.asText(metric.path("Unit"));
                if (name != null) {
                    datums.addAll(values(event.path(name), MetricDatum.of(name,
                            CloudWatchUnits.ALL.contains(unit) ? unit : "None", 0, dimensions, timestamp)));
                }
            }
        }
        return datums;
    }

    /** The dimensions with the values that the event has for them, or null when one of them breaks a rule. */
    private static List<Dimension> dimensions(JsonNode names, JsonNode event) {
        if (!names.isArray() || names.size() > MAX_DIMENSIONS) {
            return null;
        }
        List<Dimension> dimensions = new ArrayList<>();
        for (JsonNode each : names) {
            String name = text(each, MAX_DIMENSION_NAME_LENGTH);
            String value = name == null || name.startsWith(":") ? null
                    : text(event.path(name), MAX_DIMENSION_VALUE_LENGTH);
            if (value == null) {
                return null;
            }
            dimensions.add(new Dimension(name, value));
        }
        return dimensions;
    }

    /**
     * A number, an array of numbers, or the statistics of several samples: {@code Min}, {@code Max}, {@code Sum} and
     * {@code Count}, perhaps with {@code Values} and {@code Counts}. The specification names only the number and the
     * array, but the OpenTelemetry Collector's exporter writes histograms and summaries that way.
     */
    private static List<MetricDatum> values(JsonNode value, MetricDatum datum) {
        if (value.isArray()) {
            return weighted(JacksonConfig.jsonMapper().createObjectNode().set("Values", value), datum);
        }
        if (value.has("Values")) {
            return weighted(value, datum);
        }
        if (MetricNumberValidation.isValid(value)) {
            datum.setValue(value.doubleValue());
            return List.of(datum);
        }
        for (String statistic : List.of("Min", "Max", "Sum", "Count")) {
            if (!MetricNumberValidation.isValid(value.path(statistic))) {
                return List.of();
            }
        }
        if (value.path("Count").doubleValue() <= 0) {
            return List.of();
        }
        datum.setSampleCount(value.path("Count").doubleValue());
        datum.setSum(value.path("Sum").doubleValue());
        datum.setMinimum(value.path("Min").doubleValue());
        datum.setMaximum(value.path("Max").doubleValue());
        return List.of(datum);
    }

    private static List<MetricDatum> weighted(JsonNode valuesAndCounts, MetricDatum datum) {
        try {
            return MetricValues.fromJson(valuesAndCounts, datum);
        } catch (AwsException notNumbers) {
            return List.of();
        }
    }

    /** A string of printable ASCII characters that is not blank, or null. */
    private static String text(JsonNode node, int maxLength) {
        String text = node.isString() ? node.stringValue() : null;
        return text != null && text.length() <= maxLength && PRINTABLE_AND_NOT_BLANK.matcher(text).matches() ? text
                : null;
    }
}
