package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The settings of a cluster's Kubernetes controller manager: how often it evaluates each HorizontalPodAutoscaler, and
 * how many terminated pods it leaves. In a request a member left out is null; the one a cluster keeps is complete, as
 * {@link #DEFAULT} is.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record KubeControllerManagerConfig(HorizontalPodAutoscalerController horizontalPodAutoscalerControllerConfig,
                                          PodGcController podGcControllerConfig) {

    public static final KubeControllerManagerConfig DEFAULT = settings("15s", 12500);

    public static KubeControllerManagerConfig settings(String syncPeriod, Integer terminatedPodGcThreshold) {
        return new KubeControllerManagerConfig(new HorizontalPodAutoscalerController(syncPeriod),
                new PodGcController(terminatedPodGcThreshold));
    }

    /** The configuration of a cluster that keeps {@code stored}: the defaults when it keeps none. */
    public static KubeControllerManagerConfig of(KubeControllerManagerConfig stored) {
        return stored == null ? DEFAULT : stored;
    }

    /** {@code request}, or null when it names no setting. */
    public static KubeControllerManagerConfig named(KubeControllerManagerConfig request) {
        return request == null || (request.syncPeriod() == null && request.gcThreshold() == null) ? null : request;
    }

    /** This complete configuration with what {@code request} names; what it leaves out keeps its value. */
    public KubeControllerManagerConfig with(KubeControllerManagerConfig request) {
        return request == null ? this : settings(request.syncPeriod() == null ? syncPeriod() : request.syncPeriod(),
                request.gcThreshold() == null ? gcThreshold() : request.gcThreshold());
    }

    /** How often the controller evaluates each HorizontalPodAutoscaler, or null. */
    public String syncPeriod() {
        return horizontalPodAutoscalerControllerConfig == null ? null
                : horizontalPodAutoscalerControllerConfig.horizontalPodAutoscalerSyncPeriod();
    }

    /** How many terminated pods there may be before the oldest are deleted, or null. */
    public Integer gcThreshold() {
        return podGcControllerConfig == null ? null : podGcControllerConfig.terminatedPodGcThreshold();
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HorizontalPodAutoscalerController(String horizontalPodAutoscalerSyncPeriod) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PodGcController(Integer terminatedPodGcThreshold) {
    }
}
