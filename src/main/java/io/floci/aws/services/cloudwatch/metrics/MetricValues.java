package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Preserve weighted samples without expanding their counts; services choose packed or per-value storage. */
final class MetricValues {
    static final int MAX_VALUES = 150;
    /** More through the console's API, whose clients send all samples of a minute in one datum. */
    static final int MAX_CONSOLE_VALUES = 5_000;
    private static final double MAX_VALUE = Math.scalb(1.0, 360);

    private MetricValues() {
    }

    static List<MetricDatum> fromJson(JsonNode input, MetricDatum datum) {
        return fromJson(input, "MetricData.member.1", datum, MAX_VALUES);
    }

    static List<MetricDatum> fromJson(JsonNode input, String memberPath, MetricDatum datum, int maxValues) {
        List<Double> values = jsonNumbers(input.get("Values"), "Values", maxValues);
        List<Double> counts = jsonNumbers(input.get("Counts"), "Counts", maxValues);
        return normalize(datum, memberPath + ".", values, counts,
                input.hasNonNull("Value"));
    }

    /** Parse fields indexed for one datum, so a batch never rescans the entire request per sample. */
    static List<MetricDatum> fromQuery(Map<String, List<String>> input, String prefix, MetricDatum datum) {
        List<Double> values = queryNumbers(input, prefix + "Values");
        List<Double> counts = queryNumbers(input, prefix + "Counts");
        boolean otherFormat = input.containsKey(prefix + "Value");
        return normalize(datum, prefix, values, counts, otherFormat);
    }

    private static List<Double> jsonNumbers(JsonNode input, String field, int maxValues) {
        if (input == null || input.isNull()) {
            return null;
        }
        if (!input.isArray() || input.isEmpty() || input.size() > maxValues) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    field + " must contain 1 to " + maxValues + " numbers.");
        }
        List<Double> numbers = new ArrayList<>(input.size());
        for (JsonNode value : input) {
            if (!value.isNumber()) {
                throw CloudWatchMetricsException.invalidParameterValue(field + " must contain numbers.");
            }
            numbers.add(JsonNodes.doubleValue(value));
        }
        return numbers;
    }

    private static List<Double> queryNumbers(Map<String, List<String>> input, String field) {
        TreeMap<Integer, Double> numbers = new TreeMap<>();
        for (Map.Entry<String, List<String>> entry : input.entrySet()) {
            String key = entry.getKey();
            if (!key.equals(field) && !key.startsWith(field + ".")) {
                continue;
            }
            String prefix = field + ".member.";
            try {
                if (!key.startsWith(prefix) || entry.getValue().size() != 1) {
                    throw new IllegalArgumentException();
                }
                int index = Integer.parseInt(key.substring(prefix.length()));
                if (index < 1 || index > MAX_VALUES) {
                    throw new IllegalArgumentException();
                }
                double value = Double.parseDouble(entry.getValue().getFirst());
                Double previous = numbers.putIfAbsent(index, value);
                if (previous != null) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException error) {
                throw CloudWatchMetricsException.invalidParameterValue(
                        field + " must contain 1 to 150 consecutively indexed numbers.");
            }
        }
        if (numbers.isEmpty()) {
            return null;
        }
        if (numbers.lastKey() != numbers.size()) {
            throw CloudWatchMetricsException.invalidParameterValue(field + " has a missing member.");
        }
        return new ArrayList<>(numbers.values());
    }

    /**
     * StatisticValues accompanying Values summarizes the same distribution. Keep the weighted samples
     * without counting that summary again; scalar Value and Values remain alternative forms.
     */
    static List<MetricDatum> normalize(MetricDatum template, String memberPrefix, List<Double> values,
                                       List<Double> counts, boolean otherFormat) {
        if (values == null) {
            if (counts != null) {
                throw CloudWatchMetricsException.invalidParameterCombination("Counts requires Values.");
            }
            return List.of(template);
        }
        if (otherFormat) {
            throw CloudWatchMetricsException.invalidParameterCombination("Values cannot be combined with Value.");
        }
        if (counts != null && counts.size() != values.size()) {
            throw CloudWatchMetricsException.invalidParameterValue("The parameters " + memberPrefix
                    + "Values and " + memberPrefix + "Counts must be of the same size.");
        }
        double[] packedValues = new double[values.size()];
        double[] packedWeights = new double[values.size()];
        double[] sums = new double[values.size()];
        for (int i = 0; i < values.size(); i++) {
            double value = MetricNumberValidation.finite(values.get(i), "Values.member." + (i + 1));
            double count = counts == null ? 1 : counts.get(i);
            if (!Double.isFinite(value) || Math.abs(value) > MAX_VALUE) {
                throw CloudWatchMetricsException.invalidParameterValue(
                        "Values must be finite numbers between -2^360 and 2^360.");
            }
            if (!Double.isFinite(count) || count < 0 || !Double.isFinite(value * count)) {
                throw CloudWatchMetricsException.invalidParameterValue(
                        "Counts must be nonnegative finite numbers with a finite weighted sum.");
            }
            packedValues[i] = value;
            packedWeights[i] = count;
            sums[i] = value * count;
        }
        if (values.size() == 1) {
            return List.of(sample(template, packedValues[0], packedWeights[0]));
        }
        MetricDatum packed = MetricDatum.of(template.getMetricName(), template.getUnit(), 0,
                List.copyOf(template.getDimensions()), template.getTimestamp());
        packed.setSampleValues(packedValues);
        packed.setSampleWeights(packedWeights);
        packed.setSampleCount(Arrays.stream(packedWeights).sum());
        packed.setSum(Arrays.stream(sums).sum());
        packed.setMinimum(Arrays.stream(packedValues).min().orElseThrow());
        packed.setMaximum(Arrays.stream(packedValues).max().orElseThrow());
        return List.of(packed);
    }

    static Stream<MetricDatum> expand(MetricDatum stored) {
        return expand(stored, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /** The samples of {@code stored} from the second {@code from} until before {@code to}, a record for each. */
    static Stream<MetricDatum> expand(MetricDatum stored, long from, long to) {
        long start = stored.getTimestamp();
        double[] values = stored.getSampleValues();
        double[] weights = stored.getSampleWeights();
        if (values == null && weights == null) {
            return start >= from && start < to ? Stream.of(stored) : Stream.empty();
        }
        if (values == null || weights == null || values.length != weights.length || values.length == 0) {
            throw new IllegalStateException("Stored weighted metric has inconsistent values and weights");
        }
        int[] offsets = stored.getSampleOffsets();
        double[] sums = stored.getSampleSums();
        double[] maxima = stored.getSampleMaxima();
        IntToLongFunction second = index -> offsets == null ? start : start + offsets[index];
        return IntStream.range(0, values.length)
                .filter(index -> second.applyAsLong(index) >= from && second.applyAsLong(index) < to)
                .mapToObj(index -> {
                    MetricDatum sample = sample(stored, values[index], weights[index]);
                    sample.setTimestamp(second.applyAsLong(index));
                    if (sums != null) {
                        sample.setSum(sums[index]);
                        sample.setMaximum(maxima[index]);
                    }
                    return sample;
                });
    }

    /**
     * One record for all samples of {@code datums}, which are of one metric and unit and lie within an hour or so. Each
     * sample keeps its second and its statistics, so that {@link #expand} gives back the same ones.
     */
    static MetricDatum joined(Collection<MetricDatum> datums) {
        int size = datums.stream()
                .mapToInt(datum -> datum.hasPackedSamples() ? datum.getSampleValues().length : 1).sum();
        int[] offsets = new int[size];
        double[] values = new double[size];
        double[] weights = new double[size];
        double[] sums = new double[size];
        double[] maxima = new double[size];
        long start = datums.stream().mapToLong(MetricDatum::getTimestamp).min().orElseThrow();
        boolean statisticSets = false;
        int at = 0;
        for (MetricDatum datum : datums) {
            for (MetricDatum sample : (Iterable<MetricDatum>) expand(datum)::iterator) {
                offsets[at] = Math.toIntExact(sample.getTimestamp() - start);
                values[at] = sample.getMinimum();
                weights[at] = sample.getSampleCount();
                sums[at] = sample.getSum();
                maxima[at] = sample.getMaximum();
                statisticSets |= maxima[at] != values[at] || sums[at] != values[at] * weights[at];
                at++;
            }
        }
        MetricDatum template = datums.iterator().next();
        MetricDatum joined = MetricDatum.of(template.getMetricName(), template.getUnit(), 0,
                List.copyOf(template.getDimensions()), start);
        joined.setNamespace(template.getNamespace());
        joined.setSampleOffsets(offsets);
        joined.setSampleValues(values);
        joined.setSampleWeights(weights);
        if (statisticSets) {
            joined.setSampleSums(sums);
            joined.setSampleMaxima(maxima);
        }
        joined.setSampleCount(Arrays.stream(weights).sum());
        joined.setSum(Arrays.stream(sums).sum());
        joined.setMinimum(Arrays.stream(values).min().orElseThrow());
        joined.setMaximum(Arrays.stream(maxima).max().orElseThrow());
        return joined;
    }

    private static MetricDatum sample(MetricDatum template, double value, double weight) {
        MetricDatum sample = MetricDatum.of(template.getMetricName(), template.getUnit(), value,
                List.copyOf(template.getDimensions()), template.getTimestamp());
        sample.setNamespace(template.getNamespace());
        sample.setSampleCount(weight);
        sample.setSum(value * weight);
        sample.setMinimum(value);
        sample.setMaximum(value);
        return sample;
    }
}
