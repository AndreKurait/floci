package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The metrics an event source mapping is asked to produce.
 *
 * <p>Wire shape:
 * <pre>{@code
 * "MetricsConfig": { "Metrics": ["EventCount"] }
 * }</pre>
 *
 * <p>Floci stores and returns the setting, and {@code EventCount} makes the mapping publish its AWS/Lambda event
 * count metrics to CloudWatch.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class MetricsConfig {

    private List<String> metrics = new ArrayList<>();

    public MetricsConfig() {
    }

    public MetricsConfig(List<String> metrics) {
        this.metrics = metrics != null ? new ArrayList<>(metrics) : new ArrayList<>();
    }

    public List<String> getMetrics() {
        return metrics;
    }

    public void setMetrics(List<String> metrics) {
        this.metrics = metrics != null ? new ArrayList<>(metrics) : new ArrayList<>();
    }
}
