package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The settings of a cluster's Kubernetes API server: how long it keeps an event, and the ports it gives Services.
 * In a request a member left out is null; the one a cluster keeps is complete, as {@link #DEFAULT} is.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record KubeApiServerConfig(String eventTtl, ServiceNodePortRange serviceNodePortRange) {

    public static final KubeApiServerConfig DEFAULT =
            new KubeApiServerConfig("60m", new ServiceNodePortRange(30000, 32767));

    /** The configuration of a cluster that keeps {@code stored}: the defaults when it keeps none. */
    public static KubeApiServerConfig of(KubeApiServerConfig stored) {
        return stored == null ? DEFAULT : stored;
    }

    /** {@code request}, or null when it names no setting. */
    public static KubeApiServerConfig named(KubeApiServerConfig request) {
        ServiceNodePortRange range = request == null ? null : request.serviceNodePortRange();
        return request == null || (request.eventTtl() == null
                && (range == null || (range.minPort() == null && range.maxPort() == null))) ? null : request;
    }

    /** This complete configuration with what {@code request} names; what it leaves out keeps its value. */
    public KubeApiServerConfig with(KubeApiServerConfig request) {
        if (request == null) {
            return this;
        }
        ServiceNodePortRange range = request.serviceNodePortRange();
        return new KubeApiServerConfig(request.eventTtl() == null ? eventTtl : request.eventTtl(),
                range == null ? serviceNodePortRange : new ServiceNodePortRange(
                        range.minPort() == null ? serviceNodePortRange.minPort() : range.minPort(),
                        range.maxPort() == null ? serviceNodePortRange.maxPort() : range.maxPort()));
    }

    /** The ports Services of type NodePort and LoadBalancer get, both ends included. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ServiceNodePortRange(Integer minPort, Integer maxPort) {
    }
}
