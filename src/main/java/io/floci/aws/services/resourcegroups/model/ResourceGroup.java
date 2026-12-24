package io.floci.aws.services.resourcegroups.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * A stored group. {@code resourceQuery} holds the {@code Type} and {@code Query} of a group defined by a resource
 * query, and is null for a service-configured group, which keeps its membership in {@code members}.
 */
@RegisterForReflection
public record ResourceGroup(String name, String arn, String description, Map<String, String> tags,
                            List<Map<String, Object>> configuration, List<String> members, String generation,
                            Map<String, String> resourceQuery) {
    public ResourceGroup withMembers(List<String> updated) {
        return new ResourceGroup(name, arn, description, tags, configuration, List.copyOf(updated), generation,
                resourceQuery);
    }

    public ResourceGroup withDescription(String updated) {
        return new ResourceGroup(name, arn, updated, tags, configuration, members, generation, resourceQuery);
    }

    public ResourceGroup withResourceQuery(Map<String, String> updated) {
        return new ResourceGroup(name, arn, description, tags, configuration, members, generation, updated);
    }

    public ResourceGroup withConfiguration(List<Map<String, Object>> updated) {
        return new ResourceGroup(name, arn, description, tags, updated, members, generation, resourceQuery);
    }

    public ResourceGroup withTags(Map<String, String> updated) {
        return new ResourceGroup(name, arn, description, updated, configuration, members, generation, resourceQuery);
    }
}
