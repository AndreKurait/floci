package io.floci.aws.services.iot.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;

/**
 * A job template. {@code settings} holds the rollout, abort, timeout, retry and similar members as
 * they were sent: Floci stores them but does not apply them to jobs.
 */
@RegisterForReflection
public record IotJobTemplate(String jobTemplateId, String jobTemplateArn, String description, String document,
                             String documentSource, Instant createdAt, JsonNode settings, Map<String, String> tags) {

    public IotJobTemplate {
        tags = tags == null ? Map.of() : tags;
    }

    public IotJobTemplate withTags(Map<String, String> tags) {
        return new IotJobTemplate(jobTemplateId, jobTemplateArn, description, document, documentSource, createdAt,
                settings, tags);
    }
}
