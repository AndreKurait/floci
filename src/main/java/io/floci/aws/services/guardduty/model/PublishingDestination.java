package io.floci.aws.services.guardduty.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** A bucket the findings are published to, with the tags it holds; a destination stored before it had tags has none. */
@RegisterForReflection
public record PublishingDestination(String destinationId, String destinationType, String destinationArn,
                                    String kmsKeyArn, String status, String clientToken, Map<String, String> tags) {

    public PublishingDestination {
        tags = tags == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }

    /** This destination with {@code changed} as its tags. */
    public PublishingDestination withTags(Map<String, String> changed) {
        return new PublishingDestination(destinationId, destinationType, destinationArn, kmsKeyArn, status,
                clientToken, changed);
    }
}
