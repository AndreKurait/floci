package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * An anomaly detection model, on either one metric or the result of a metric math expression.
 *
 * @param metric            the metric, or null when the detector watches an expression
 * @param metricDataQueries the queries of the expression, or null when the detector watches a metric
 * @param periodicSpikes    null when the request gave no metric characteristics
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AnomalyDetector(String id, Metric metric, List<AlarmMetricDataQuery> metricDataQueries,
                              Configuration configuration, Boolean periodicSpikes) {

    /**
     * A detector as it is stored. Earlier versions kept the members of the request instead, what it watches in
     * {@code subject} and the metric characteristics in {@code characteristics}.
     */
    @JsonCreator
    static AnomalyDetector stored(@JsonProperty("id") String id, @JsonProperty("metric") Metric metric,
                                  @JsonProperty("metricDataQueries") List<AlarmMetricDataQuery> metricDataQueries,
                                  @JsonProperty("configuration") Configuration configuration,
                                  @JsonProperty("periodicSpikes") Boolean periodicSpikes,
                                  @JsonProperty("subject") Subject subject,
                                  @JsonProperty("characteristics") Characteristics characteristics) {
        if (subject == null) {
            return new AnomalyDetector(id, metric, metricDataQueries, configuration, periodicSpikes);
        }
        return new AnomalyDetector(id, subject.metric(), subject.math() == null ? null : subject.math().queries(),
                configuration, characteristics == null ? null : characteristics.periodicSpikes());
    }

    /** What an earlier version stored of what the detector watches: one of the two, the other being null. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Subject(@JsonProperty("SingleMetricAnomalyDetector") Metric metric,
                   @JsonProperty("MetricMathAnomalyDetector") Math math) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Math(@JsonProperty("MetricDataQueries") List<AlarmMetricDataQuery> queries) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Characteristics(@JsonProperty("PeriodicSpikes") Boolean periodicSpikes) {}

    /** A metric of {@code accountId}, null in what an earlier version stored, and the statistic of it that is watched. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Metric(String accountId, @JsonAlias("Namespace") String namespace,
                         @JsonAlias("MetricName") String metricName,
                         @JsonAlias("Dimensions") List<Dimension> dimensions, @JsonAlias("Stat") String stat) {

        public Metric inAccount(String account) {
            return new Metric(account, namespace, metricName, dimensions, stat);
        }
    }

    /** How the model is trained. A member the request left out is null, and the ranges are then empty. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Configuration(@JsonAlias("ExcludedTimeRanges") List<TimeRange> excludedTimeRanges,
                                @JsonAlias("MetricTimezone") String metricTimezone,
                                @JsonAlias("AdaptationSpeed") String adaptationSpeed,
                                @JsonAlias("OutlierFilteringStrength") String outlierFilteringStrength) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TimeRange(@JsonAlias("StartTime") Instant startTime, @JsonAlias("EndTime") Instant endTime) {}
}
