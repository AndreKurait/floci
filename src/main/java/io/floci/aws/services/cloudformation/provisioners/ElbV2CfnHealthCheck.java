package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetGroup;
import tools.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.stream.Stream;

/**
 * The health check settings of an {@code AWS::ElasticLoadBalancingV2::TargetGroup}, each null where the template does
 * not have it.
 */
record ElbV2CfnHealthCheck(String protocol, String port, Boolean enabled, String path, Integer interval,
                           Integer timeout, Integer healthyThreshold, Integer unhealthyThreshold, String httpCode,
                           String grpcCode) {

    /** The properties of a target group that ModifyTargetGroup writes. */
    static final String[] PROPERTIES = {"HealthCheckEnabled", "HealthCheckIntervalSeconds", "HealthCheckPath",
            "HealthCheckPort", "HealthCheckProtocol", "HealthCheckTimeoutSeconds", "HealthyThresholdCount", "Matcher",
            "UnhealthyThresholdCount"};

    static ElbV2CfnHealthCheck declared(JsonNode props, ProvisionContext ctx) {
        String enabled = ctx.resolveOptional(props, "HealthCheckEnabled");
        JsonNode matcher = props != null && props.hasNonNull("Matcher")
                ? ctx.engine().resolveNode(props.path("Matcher")) : null;
        return new ElbV2CfnHealthCheck(
                ctx.resolveOptional(props, "HealthCheckProtocol"),
                ctx.resolveOptional(props, "HealthCheckPort"),
                enabled == null || enabled.isBlank() ? null : Boolean.valueOf(enabled),
                ctx.resolveOptional(props, "HealthCheckPath"),
                ctx.resolveOptionalInt(props, "HealthCheckIntervalSeconds"),
                ctx.resolveOptionalInt(props, "HealthCheckTimeoutSeconds"),
                ctx.resolveOptionalInt(props, "HealthyThresholdCount"),
                ctx.resolveOptionalInt(props, "UnhealthyThresholdCount"),
                matcher == null ? null : JsonNodes.asText(matcher.path("HttpCode"), null),
                matcher == null ? null : JsonNodes.asText(matcher.path("GrpcCode"), null));
    }

    /**
     * These settings, and the default for each one the previous template had and this one does not. ModifyTargetGroup
     * leaves a setting it does not get as it is. One that neither template has stays null, so a value set outside the
     * stack survives.
     */
    ElbV2CfnHealthCheck withDefaultsForDropped(TargetGroup group, ProvisionContext ctx) {
        boolean protocolDropped = protocol == null && ctx.previouslyDeclared("HealthCheckProtocol");
        String checkProtocol = protocolDropped ? null : protocol != null ? protocol : group.getHealthCheckProtocol();
        TargetGroup defaults = ElbV2Service.defaultHealthCheck(group.getProtocol(), group.getProtocolVersion(),
                group.getTargetType(), checkProtocol);
        boolean matcherDropped = httpCode == null && grpcCode == null && ctx.previouslyDeclared("Matcher");
        return new ElbV2CfnHealthCheck(
                protocolDropped ? defaults.getHealthCheckProtocol() : protocol,
                orDefault(port, "HealthCheckPort", defaults.getHealthCheckPort(), ctx),
                orDefault(enabled, "HealthCheckEnabled", defaults.getHealthCheckEnabled(), ctx),
                orDefault(path, "HealthCheckPath", defaults.getHealthCheckPath(), ctx),
                orDefault(interval, "HealthCheckIntervalSeconds", defaults.getHealthCheckIntervalSeconds(), ctx),
                orDefault(timeout, "HealthCheckTimeoutSeconds", defaults.getHealthCheckTimeoutSeconds(), ctx),
                orDefault(healthyThreshold, "HealthyThresholdCount", defaults.getHealthyThresholdCount(), ctx),
                orDefault(unhealthyThreshold, "UnhealthyThresholdCount", defaults.getUnhealthyThresholdCount(), ctx),
                matcherDropped ? defaults.getMatcher() : httpCode,
                matcherDropped ? defaults.getGrpcMatcher() : grpcCode);
    }

    boolean isEmpty() {
        return Stream.of(protocol, port, enabled, path, interval, timeout, healthyThreshold, unhealthyThreshold,
                httpCode, grpcCode).allMatch(Objects::isNull);
    }

    private static <T> T orDefault(T declared, String property, T byDefault, ProvisionContext ctx) {
        return declared == null && ctx.previouslyDeclared(property) ? byDefault : declared;
    }
}
