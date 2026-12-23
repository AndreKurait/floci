package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * An alarm's {@code EvaluationWindow}, a union of a sliding window, which has no members, and a wall clock window,
 * kept as the caller set it. The alarm evaluator reads neither: every alarm is evaluated over a sliding window.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlarmEvaluationWindow(
        @JsonProperty("SlidingWindow") SlidingWindow slidingWindow,
        @JsonProperty("WallClockWindow") WallClockWindow wallClockWindow) {

    /** The default window; it has no members. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SlidingWindow() { }

    /** A window aligned to clock boundaries in {@code timezone}, UTC when the caller named none. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WallClockWindow(@JsonProperty("Timezone") String timezone) { }
}
