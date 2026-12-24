package io.floci.aws.services.cognito.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * What SetRiskConfiguration gave a user pool or an app client: the members of its {@code RiskConfigurationType} but the
 * ids and the date.
 */
@RegisterForReflection
public record RiskConfiguration(Map<String, Object> settings, long lastModifiedDate) {
}
