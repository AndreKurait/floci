package io.floci.aws.services.cloudformation.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.UUID;

/**
 * What the validation before an operation provisions anything finds wrong with one resource of the template.
 *
 * @param path where in the template, {@code /Resources/<logical ID>} and what is wrong below it
 */
@RegisterForReflection
public record ValidationFinding(String eventId, Instant timestamp, String logicalResourceId, String resourceType,
                                String validationName, String reason, String path) {

    public static ValidationFinding of(Instant timestamp, String logicalResourceId, String resourceType,
                                       String validationName, String reason, String pathInResource) {
        return new ValidationFinding(UUID.randomUUID().toString(), timestamp, logicalResourceId, resourceType,
                validationName, reason, "/Resources/" + logicalResourceId + pathInResource);
    }
}
