package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * An alarm's {@code ActionConfiguration}, kept as the caller set it. The notifications an alarm sends do not carry
 * its tags whatever this says.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlarmActionConfiguration(@JsonProperty("AlarmTagsPropagation") AlarmTagsPropagation alarmTagsPropagation) {

    /** Whether the alarm's tags go into its notifications and state-change events, and which of them. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AlarmTagsPropagation(
            @JsonProperty("Enabled") Boolean enabled,
            @JsonProperty("ExcludedTagKeys") List<String> excludedTagKeys,
            @JsonProperty("IncludedTagKeys") List<String> includedTagKeys) { }
}
