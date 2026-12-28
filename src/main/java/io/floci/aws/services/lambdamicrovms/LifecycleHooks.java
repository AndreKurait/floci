package io.floci.aws.services.lambdamicrovms;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The lifecycle hooks an image's version is built with, in the shape of the API. They are kept and reported; no hook
 * is called.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record LifecycleHooks(Integer port, MicrovmHooks microvmHooks, ImageHooks microvmImageHooks) {

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MicrovmHooks(String run, Integer runTimeoutInSeconds, String resume, Integer resumeTimeoutInSeconds,
                               String suspend, Integer suspendTimeoutInSeconds, String terminate,
                               Integer terminateTimeoutInSeconds) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ImageHooks(String ready, Integer readyTimeoutInSeconds, String validate,
                             Integer validateTimeoutInSeconds) {
    }
}
