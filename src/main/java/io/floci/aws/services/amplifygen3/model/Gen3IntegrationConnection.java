package io.floci.aws.services.amplifygen3.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** An integration an environment is connected to; {@code createdAt} is in seconds since the epoch. */
@JsonIgnoreProperties(ignoreUnknown = true)
@RegisterForReflection
public record Gen3IntegrationConnection(String region, String id, String integrationName, String integrationArn,
                                        String environmentArn, double createdAt) {
}
