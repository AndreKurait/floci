package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * Immutable documentation captured separately from a deployment's API definition.
 *
 * @param createdDate in epoch seconds
 * @param sequence    the snapshot's place among those of its API, which are listed as they were created
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@RegisterForReflection
public record DocumentationVersion(String version, String description, long createdDate, long sequence,
                                   String accountId, String region, String apiId, List<Part> parts) {

    public DocumentationVersion {
        parts = List.copyOf(parts);
    }

    public DocumentationVersion withDescription(String newDescription) {
        return new DocumentationVersion(version, newDescription, createdDate, sequence, accountId, region, apiId, parts);
    }

    @RegisterForReflection
    public record Part(Map<String, String> location, String properties) {
        public Part {
            location = Map.copyOf(location);
        }
    }
}
