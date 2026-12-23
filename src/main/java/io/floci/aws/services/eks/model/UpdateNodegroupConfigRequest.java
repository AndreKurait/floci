package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * The body of UpdateNodegroupConfig. {@code updateConfig}, {@code nodeRepairConfig} and {@code warmPoolConfig} are
 * kept as sent, as a {@link Nodegroup} keeps them.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UpdateNodegroupConfigRequest(
        UpdateLabelsPayload labels,
        UpdateTaintsPayload taints,
        NodegroupScalingConfig scalingConfig,
        Map<String, Object> updateConfig,
        Map<String, Object> nodeRepairConfig,
        Map<String, Object> warmPoolConfig,
        String clientRequestToken
) {

    /** Whether the request names no member but its token. */
    public boolean namesNoSetting() {
        return Stream.of(labels, taints, scalingConfig, updateConfig, nodeRepairConfig, warmPoolConfig)
                .allMatch(Objects::isNull);
    }
}
