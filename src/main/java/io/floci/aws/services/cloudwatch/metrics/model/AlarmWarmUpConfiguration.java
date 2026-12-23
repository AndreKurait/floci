package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * An alarm's {@code WarmUpConfiguration}, kept as the caller set it. The alarm evaluator does not hold an alarm in
 * {@code INSUFFICIENT_DATA} for the warm-up period.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlarmWarmUpConfiguration(
        @JsonProperty("WarmUpPeriodDurationInMinutes") Integer warmUpPeriodDurationInMinutes,
        @JsonProperty("OnlyStartEvaluatingAfterWarmUpPeriodEnds") Boolean onlyStartEvaluatingAfterWarmUpPeriodEnds) { }
