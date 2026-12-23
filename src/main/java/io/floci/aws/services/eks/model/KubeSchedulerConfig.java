package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The settings of a cluster's Kubernetes scheduler: how it scores the nodes a pod fits on. In a request a member left
 * out is null. The one a cluster keeps names its strategy, and its resources only when a request named them:
 * without any the scheduler scores cpu and memory alike.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record KubeSchedulerConfig(NodeResourcesFit nodeResourcesFit) {

    public static final String LEAST_ALLOCATED = "LeastAllocated";
    public static final String MOST_ALLOCATED = "MostAllocated";
    public static final KubeSchedulerConfig DEFAULT = scoring(LEAST_ALLOCATED, null);

    public static KubeSchedulerConfig scoring(String type, List<ResourceWeight> resources) {
        return new KubeSchedulerConfig(new NodeResourcesFit(new ScoringStrategy(type, resources)));
    }

    /** The configuration of a cluster that keeps {@code stored}: the defaults when it keeps none. */
    public static KubeSchedulerConfig of(KubeSchedulerConfig stored) {
        return stored == null ? DEFAULT : stored;
    }

    /** {@code request}, or null when it names no setting. */
    public static KubeSchedulerConfig named(KubeSchedulerConfig request) {
        ScoringStrategy strategy = strategyOf(request);
        return strategy == null || (strategy.type() == null && strategy.resources() == null) ? null : request;
    }

    /** This configuration with what {@code request} names; what it leaves out keeps its value. */
    public KubeSchedulerConfig with(KubeSchedulerConfig request) {
        ScoringStrategy strategy = strategyOf(request);
        ScoringStrategy kept = strategyOf(this);
        return strategy == null ? this : scoring(strategy.type() == null ? kept.type() : strategy.type(),
                strategy.resources() == null ? kept.resources() : strategy.resources());
    }

    /** The scoring strategy {@code config} holds, or null. */
    public static ScoringStrategy strategyOf(KubeSchedulerConfig config) {
        return config == null || config.nodeResourcesFit() == null ? null : config.nodeResourcesFit().scoringStrategy();
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NodeResourcesFit(ScoringStrategy scoringStrategy) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScoringStrategy(String type, List<ResourceWeight> resources) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResourceWeight(String name, Integer weight) {
    }
}
