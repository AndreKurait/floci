package io.floci.aws.services.cognito.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The classic hosted UI's branding of a user pool or an app client; {@code css} is null when only a logo was given. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UiCustomization(String css, String cssVersion, long creationDate, long lastModifiedDate) {
}
