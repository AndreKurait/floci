package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The samples of one metric between two ticks of a {@link MinuteMetricsPublisher}. They become one datum that has each
 * value and how often it came, as {@code Values} and {@code Counts} of PutMetricData, and not their statistics alone:
 * CloudWatch gives no percentile of a statistic set.
 */
public final class MetricSamples {

    private static final MathContext TWO_DIGITS = new MathContext(2);

    /** How many different values are held as they came. With publishing off nobody takes them, so they need an end. */
    private static final int MAX_HELD = 1_000;

    private Map<Double, Long> counts = new TreeMap<>();

    public void add(double value) {
        counts.merge(value, 1L, Long::sum);
        if (counts.size() > MAX_HELD) {
            counts = grouped().counts;
        }
    }

    public long count() {
        return counts.values().stream().mapToLong(Long::longValue).sum();
    }

    public double sum() {
        return counts.entrySet().stream().mapToDouble(each -> each.getKey() * each.getValue()).sum();
    }

    /** All samples as one datum. There must be one. */
    public MetricDatum datum(String metricName, String unit, List<Dimension> dimensions, long timestampSeconds) {
        Map<Double, Long> held = counts.size() <= MetricValues.MAX_VALUES ? counts : grouped().counts;
        return MetricValues.normalize(MetricDatum.of(metricName, unit, 0, dimensions, timestampSeconds), "",
                List.copyOf(held.keySet()), held.values().stream().map(Long::doubleValue).toList(), false).getFirst();
    }

    /**
     * Values with the same first two digits as one, their mean. Under load nearly every latency differs, and each datum
     * stays in memory. Count, sum and average stay the same.
     */
    private MetricSamples grouped() {
        Map<Double, MetricSamples> groups = new TreeMap<>();
        counts.forEach((value, count) -> groups.computeIfAbsent(new BigDecimal(value, TWO_DIGITS).doubleValue(),
                ignored -> new MetricSamples()).counts.put(value, count));
        MetricSamples means = new MetricSamples();
        groups.values().forEach(group -> means.counts.merge(group.sum() / group.count(), group.count(), Long::sum));
        return means;
    }
}
