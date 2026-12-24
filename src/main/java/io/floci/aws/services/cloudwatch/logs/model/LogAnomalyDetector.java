package io.floci.aws.services.cloudwatch.logs.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** A log anomaly detector; what its request left out and has no default is null. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LogAnomalyDetector(String anomalyDetectorArn, String detectorName, List<String> logGroupArnList,
                                 String evaluationFrequency, String filterPattern, String kmsKeyId,
                                 long anomalyVisibilityTime, boolean enabled, long creationTimeStamp,
                                 long lastModifiedTimeStamp, Map<String, String> tags) {

    public LogAnomalyDetector {
        logGroupArnList = logGroupArnList == null ? List.of() : List.copyOf(logGroupArnList);
        tags = tags == null ? Map.of() : Map.copyOf(tags);
    }

    /** Floci trains no model, so a detector stays in training unless it is paused. */
    public String status() {
        return enabled ? "TRAINING" : "PAUSED";
    }

    public LogAnomalyDetector withTags(Map<String, String> changed) {
        return new LogAnomalyDetector(anomalyDetectorArn, detectorName, logGroupArnList, evaluationFrequency,
                filterPattern, kmsKeyId, anomalyVisibilityTime, enabled, creationTimeStamp, lastModifiedTimeStamp,
                changed);
    }
}
