package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The body of UpdateClusterVersion. An update in Floci is complete at once, so {@code rollbackConfig} is checked and
 * has nothing to time out.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UpdateClusterVersionRequest(
        String version,
        String clientRequestToken,
        Boolean force,
        RollbackConfig rollbackConfig
) {}
