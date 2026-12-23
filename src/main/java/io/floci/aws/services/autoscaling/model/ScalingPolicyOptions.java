package io.floci.aws.services.autoscaling.model;

import java.util.List;

/**
 * The PutScalingPolicy members that are stored and described without driving a scaling decision:
 * the step policy's steps, its aggregation type and minimum magnitude, and the predictive policy's
 * configuration. Every member is optional.
 */
public record ScalingPolicyOptions(
        String metricAggregationType,
        Integer minAdjustmentMagnitude,
        List<ScalingPolicy.StepAdjustment> stepAdjustments,
        ScalingPolicy.PredictiveScalingConfiguration predictiveScalingConfiguration) {

    private static final ScalingPolicyOptions NONE = new ScalingPolicyOptions(null, null, List.of(), null);

    /** No member set. */
    public static ScalingPolicyOptions none() {
        return NONE;
    }
}
