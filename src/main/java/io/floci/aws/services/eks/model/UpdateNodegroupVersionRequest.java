package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The body of UpdateNodegroupVersion. {@code force} replaces a node whose pods cannot be drained; Floci replaces and
 * drains no node, so it changes nothing.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UpdateNodegroupVersionRequest(
        String version,
        String releaseVersion,
        Map<String, Object> launchTemplate,
        Boolean force,
        String clientRequestToken
) {}
