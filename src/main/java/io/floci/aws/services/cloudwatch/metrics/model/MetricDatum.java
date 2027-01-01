package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class MetricDatum {

    private String namespace;
    private String metricName;
    private List<Dimension> dimensions = new ArrayList<>();
    private long timestamp;
    private double value;
    private double sampleCount;
    @JsonIgnore
    private boolean sampleCountSet;
    private double sum;
    private double minimum;
    private double maximum;
    private String unit;
    /** The samples of a record that holds several: the value of each, or a statistic set's minimum, and its count. */
    private double[] sampleValues;
    private double[] sampleWeights;
    /** The seconds from {@code timestamp} to each sample. Null when all were taken then. Alone, it is a packed day. */
    private int[] sampleOffsets;
    /** The sum and the maximum of each sample. Null when none is a statistic set: both follow from its value then. */
    private double[] sampleSums;
    private double[] sampleMaxima;

    public MetricDatum() {}

    /**
     * One value as a service publishes it. Only {@code putMetricData} turns a {@code timestamp} of 0
     * into the time it is stored.
     */
    public static MetricDatum of(String metricName, String unit, double value, List<Dimension> dimensions,
                                 long timestamp) {
        MetricDatum datum = new MetricDatum();
        datum.setMetricName(metricName);
        datum.setUnit(unit);
        datum.setValue(value);
        datum.setDimensions(dimensions);
        datum.setTimestamp(timestamp);
        return datum;
    }

    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }

    public String getMetricName() { return metricName; }
    public void setMetricName(String metricName) { this.metricName = metricName; }

    public List<Dimension> getDimensions() { return dimensions; }
    public void setDimensions(List<Dimension> dimensions) { this.dimensions = dimensions; }

    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }

    public double getValue() { return value; }
    public void setValue(double value) { this.value = value; }

    public double getSampleCount() { return sampleCount; }
    public void setSampleCount(double sampleCount) {
        this.sampleCount = sampleCount;
        this.sampleCountSet = true;
    }

    @JsonIgnore
    public boolean hasSampleCount() { return sampleCountSet; }

    public double getSum() { return sum; }
    public void setSum(double sum) { this.sum = sum; }

    public double getMinimum() { return minimum; }
    public void setMinimum(double minimum) { this.minimum = minimum; }

    public double getMaximum() { return maximum; }
    public void setMaximum(double maximum) { this.maximum = maximum; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public double[] getSampleValues() { return sampleValues == null ? null : sampleValues.clone(); }
    public void setSampleValues(double[] values) { sampleValues = values == null ? null : values.clone(); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public double[] getSampleWeights() { return sampleWeights == null ? null : sampleWeights.clone(); }
    public void setSampleWeights(double[] weights) { sampleWeights = weights == null ? null : weights.clone(); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public int[] getSampleOffsets() { return sampleOffsets == null ? null : sampleOffsets.clone(); }
    public void setSampleOffsets(int[] offsets) { sampleOffsets = offsets == null ? null : offsets.clone(); }
    public boolean hasSampleOffsets() { return sampleOffsets != null; }
    /** The first of them, and no more than {@code count}, without a copy of all. */
    public int[] firstSampleOffsets(int count) {
        return sampleOffsets == null ? new int[0] : Arrays.copyOf(sampleOffsets, Math.min(count, sampleOffsets.length));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public double[] getSampleSums() { return sampleSums == null ? null : sampleSums.clone(); }
    public void setSampleSums(double[] sums) { sampleSums = sums == null ? null : sums.clone(); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public double[] getSampleMaxima() { return sampleMaxima == null ? null : sampleMaxima.clone(); }
    public void setSampleMaxima(double[] maxima) { sampleMaxima = maxima == null ? null : maxima.clone(); }

    @JsonIgnore
    public boolean hasPackedSamples() { return sampleValues != null || sampleWeights != null; }
    /** How many samples have a value here, without a copy of them. */
    public int sampleValueCount() { return sampleValues == null ? 0 : sampleValues.length; }

    public String getUnit() { return unit; }
    public void setUnit(String unit) { this.unit = unit; }
}
