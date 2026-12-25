package io.floci.aws.services.cloudtrail.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record AggregationConfiguration(
        @JsonProperty("EventCategory") String eventCategory,
        @JsonProperty("Templates") List<String> templates) {
}
