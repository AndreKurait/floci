package io.floci.aws.services.cloudtrail.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** {@code eventCategories} is null where the request gave none, which stands for management events. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record InsightSelector(
        @JsonProperty("InsightType") String insightType,
        @JsonProperty("EventCategories") List<String> eventCategories) {
}
