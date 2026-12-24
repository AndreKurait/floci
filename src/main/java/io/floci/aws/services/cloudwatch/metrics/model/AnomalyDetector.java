package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/**
 * An anomaly detection model as its owner defined it. The members are the API's, normalized so that two requests for
 * one model compare as equal.
 *
 * @param subject         the {@code SingleMetricAnomalyDetector} or the {@code MetricMathAnomalyDetector}, by that name
 * @param configuration   how to train it
 * @param characteristics what its owner says of the metric, or null
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AnomalyDetector(String id, JsonNode subject, JsonNode configuration, JsonNode characteristics) {
}
