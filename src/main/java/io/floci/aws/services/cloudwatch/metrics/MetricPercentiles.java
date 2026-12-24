package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Percentile selection over recoverable, nonnegative samples, including repeated equal values. */
final class MetricPercentiles {
    private static final Pattern PERCENTILE = Pattern.compile("p[0-9]+(?:\\.[0-9]+)?");
    private static final Set<String> STATISTICS = Set.of("SampleCount", "Average", "Sum", "Minimum", "Maximum");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal FIFTY = BigDecimal.valueOf(50);
    /** AWS's numerator 10, scaled by 100 because the percentile here is in percent, not a fraction. */
    private static final BigDecimal TEN_IN_PERCENT_UNITS = BigDecimal.valueOf(1000);

    /** {@code EvaluateLowSampleCountPercentile}: always evaluate, whatever the sample count (the default). */
    static final String EVALUATE = "evaluate";
    /** {@code EvaluateLowSampleCountPercentile}: keep the alarm state while the sample count is too low. */
    static final String IGNORE = "ignore";

    private MetricPercentiles() {
    }

    static double percentile(String statistic) {
        if (statistic == null || !PERCENTILE.matcher(statistic).matches()) {
            throw CloudWatchMetricsException.invalidParameterValue("Unsupported percentile statistic: " + statistic);
        }
        double value = Double.parseDouble(statistic.substring(1));
        if (!Double.isFinite(value) || value < 0 || value > 100) {
            throw CloudWatchMetricsException.invalidParameterValue("Percentile must be between p0 and p100.");
        }
        return value;
    }

    /**
     * The fewest samples a period needs before {@code EvaluateLowSampleCountPercentile=ignore} lets
     * the percentile decide the alarm. AWS documents 10/(1-p) for p from 0.5 (inclusive) to 1.00
     * (exclusive) and 10/p for p between 0 and 0.5 (exclusive), p being the percentile as a
     * fraction. AWS states no rule for p0 and p100, which fall outside both ranges; Floci gives them
     * no floor. A period holding exactly the floor counts as enough (also Floci's reading). Computed
     * in decimal so that p90 needs exactly 100 samples rather than 100.00000000000001.
     */
    static double minimumSamples(String statistic) {
        return minimumSamplesDecimal(statistic).doubleValue();
    }

    static BigDecimal minimumSamplesDecimal(String statistic) {
        percentile(statistic);
        BigDecimal value = new BigDecimal(statistic.substring(1));
        if (value.signum() == 0 || value.compareTo(HUNDRED) == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal denominator = value.compareTo(FIFTY) >= 0 ? HUNDRED.subtract(value) : value;
        return TEN_IN_PERCENT_UNITS.divide(denominator, MathContext.DECIMAL64);
    }

    static List<String> selection(List<String> statistics, List<String> extended) {
        return selection(statistics, extended, false);
    }

    private static List<String> selection(List<String> statistics, List<String> extended, boolean basicAsExtended) {
        if (!statistics.isEmpty() && !extended.isEmpty()) {
            throw CloudWatchMetricsException.invalidParameterCombination(
                    "Specify either Statistics or ExtendedStatistics, not both.");
        }
        if (statistics.isEmpty() && extended.isEmpty()) {
            throw CloudWatchMetricsException.missingParameter("Statistics or ExtendedStatistics");
        }
        if (statistics.size() > 5 || !STATISTICS.containsAll(statistics) || extended.size() > 10) {
            throw CloudWatchMetricsException.invalidParameterValue("Invalid Statistics or ExtendedStatistics.");
        }
        extended.stream().filter(statistic -> !basicAsExtended || !STATISTICS.contains(statistic))
                .forEach(MetricPercentiles::percentile);
        return statistics.isEmpty() ? extended : statistics;
    }

    /**
     * The statistics of a request to the console's API, which may name both kinds at once, and the basic
     * statistics, such as {@code Sum}, in {@code ExtendedStatistics}, too. The current API refuses both.
     */
    static List<String> consoleSelection(List<String> statistics, List<String> extended) {
        if (statistics.isEmpty() || extended.isEmpty()) {
            return selection(statistics, extended, true);
        }
        List<String> selected = new ArrayList<>(selection(statistics, List.of()));
        selected.addAll(selection(List.of(), extended, true));
        return selected;
    }

    static Map<String, Double> calculate(List<MetricDatum> samples, List<String> percentiles) {
        if (percentiles.isEmpty()) {
            return Map.of();
        }
        if (samples.isEmpty() || samples.stream().anyMatch(sample -> !recoverable(sample))) {
            return Map.of();
        }
        List<MetricDatum> ordered = samples.stream()
                .sorted(Comparator.comparingDouble(MetricDatum::getMinimum)).toList();
        BigDecimal count = ordered.stream().map(sample -> BigDecimal.valueOf(sample.getSampleCount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (!Double.isFinite(count.doubleValue())) {
            return Map.of();
        }
        Map<String, Double> values = new LinkedHashMap<>();
        for (String statistic : percentiles) {
            double percentile = percentile(statistic);
            if (percentile == 0) {
                values.put(statistic, ordered.getFirst().getMinimum());
                continue;
            }
            if (percentile == 100) {
                values.put(statistic, ordered.getLast().getMinimum());
                continue;
            }
            if (count.signum() == 0) {
                continue;
            }
            BigDecimal rank = new BigDecimal(statistic.substring(1)).multiply(count).divide(HUNDRED);
            BigDecimal seen = BigDecimal.ZERO;
            double value = ordered.getLast().getMinimum();
            for (MetricDatum sample : ordered) {
                seen = seen.add(BigDecimal.valueOf(sample.getSampleCount()));
                if (seen.compareTo(rank) >= 0) {
                    value = sample.getMinimum();
                    break;
                }
            }
            values.put(statistic, value);
        }
        return values;
    }

    private static boolean recoverable(MetricDatum sample) {
        double value = sample.getMinimum();
        double expectedSum = value * sample.getSampleCount();
        return Double.isFinite(value) && value >= 0 && value == sample.getMaximum()
                && Double.isFinite(sample.getSampleCount()) && sample.getSampleCount() >= 0
                && Double.isFinite(expectedSum) && Double.isFinite(sample.getSum())
                && Math.abs(sample.getSum() - expectedSum) <= 1e-9 * Math.max(Math.abs(sample.getSum()), Math.abs(expectedSum));
    }
}
