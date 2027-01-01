package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.TargetGroup;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Which attributes a load balancer, a listener or a target group can have, by its type or protocol, as the API
 * reference lists them, and the values and combinations AWS refuses, in AWS's words. A request is refused as a whole.
 *
 * @see <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_LoadBalancerAttribute.html">
 *     LoadBalancerAttribute</a>
 * @see <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_TargetGroupAttribute.html">
 *     TargetGroupAttribute</a>
 * @see <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_ListenerAttribute.html">
 *     ListenerAttribute</a>
 */
final class ElbV2AttributeRules {

    private static final String CROSS_ZONE = "load_balancing.cross_zone.enabled";
    private static final String IDLE_TIMEOUT = "idle_timeout.timeout_seconds";
    private static final String STICKINESS = "stickiness.enabled";
    private static final String STICKINESS_TYPE = "stickiness.type";
    private static final String ALGORITHM = "load_balancing.algorithm.type";
    private static final String SLOW_START = "slow_start.duration_seconds";
    private static final String DEREGISTRATION_DELAY = ElbV2DefaultAttributes.DEREGISTRATION_DELAY;
    private static final String MULTI_VALUE_HEADERS = ElbV2DataPlane.LAMBDA_MULTI_VALUE_HEADERS_ATTRIBUTE;

    private static final Set<String> APPLICATION_LOAD_BALANCER_ONLY = Set.of(IDLE_TIMEOUT,
            "client_keep_alive.seconds",
            "connection_logs.s3.enabled", "connection_logs.s3.bucket", "connection_logs.s3.prefix",
            "health_check_logs.s3.enabled", "health_check_logs.s3.bucket", "health_check_logs.s3.prefix",
            "routing.http.desync_mitigation_mode", "routing.http.drop_invalid_header_fields.enabled",
            "routing.http.preserve_host_header.enabled", "routing.http.x_amzn_tls_version_and_cipher_suite.enabled",
            "routing.http.x_amzn_tls_kx.enabled", ElbV2ForwardedHeaders.XFF_CLIENT_PORT_ATTRIBUTE,
            ElbV2ForwardedHeaders.XFF_MODE_ATTRIBUTE, "routing.http2.enabled", "waf.fail_open.enabled");
    private static final Set<String> NETWORK_LOAD_BALANCER_ONLY = Set.of("dns_record.client_routing_policy",
            "secondary_ips.auto_assigned.per_subnet");
    /** The attributes of a load balancer that are true or false. */
    private static final Set<String> SWITCHES = Set.of(ElbV2DefaultAttributes.DELETION_PROTECTION, CROSS_ZONE,
            ElbV2AccessLogs.ENABLED_ATTRIBUTE, "ipv6.deny_all_igw_traffic", "zonal_shift.config.enabled",
            "connection_logs.s3.enabled", "health_check_logs.s3.enabled",
            "routing.http.drop_invalid_header_fields.enabled", "routing.http.preserve_host_header.enabled",
            "routing.http.x_amzn_tls_version_and_cipher_suite.enabled", "routing.http.x_amzn_tls_kx.enabled",
            ElbV2ForwardedHeaders.XFF_CLIENT_PORT_ATTRIBUTE, "routing.http2.enabled", "waf.fail_open.enabled");

    private static final Set<String> ANY_TARGET_GROUP = Set.of(DEREGISTRATION_DELAY, STICKINESS, STICKINESS_TYPE,
            CROSS_ZONE,
            "target_group_health.dns_failover.minimum_healthy_targets.count",
            "target_group_health.dns_failover.minimum_healthy_targets.percentage",
            "target_group_health.unhealthy_state_routing.minimum_healthy_targets.count",
            "target_group_health.unhealthy_state_routing.minimum_healthy_targets.percentage");
    private static final Set<String> APPLICATION_TARGET_GROUP = Set.of(ALGORITHM,
            "load_balancing.algorithm.anomaly_mitigation", SLOW_START, "stickiness.app_cookie.cookie_name",
            "stickiness.app_cookie.duration_seconds", "stickiness.lb_cookie.duration_seconds",
            "waf.http2.traffic_inspection_behavior", "routing.http2.rst_stream_error_forwarding.enabled");
    private static final Set<String> NETWORK_TARGET_GROUP = Set.of(ElbV2DefaultAttributes.PRESERVE_CLIENT_IP,
            ElbV2DefaultAttributes.CONNECTION_TERMINATION, "proxy_protocol_v2.enabled",
            "target_health_state.unhealthy.connection_termination.enabled",
            "target_health_state.unhealthy.draining_interval_seconds");
    private static final Set<String> GATEWAY_TARGET_GROUP = Set.of("target_failover.on_deregistration",
            "target_failover.on_unhealthy", "send_tcp_reset.on_unhealthy.enabled",
            "send_tcp_reset.on_deregistration.enabled");

    private static final Set<String> HTTP_PROTOCOLS = Set.of("HTTP", "HTTPS");
    private static final String GATEWAY_PROTOCOL = "GENEVE";
    private static final List<String> STICKINESS_TYPES = List.of("app_cookie", "lb_cookie", "source_ip");
    private static final List<String> ALGORITHMS = List.of("round_robin", "weighted_random",
            "least_outstanding_requests");
    /** The attributes of a listener that an Application Load Balancer's can't have. */
    private static final Set<String> TCP_LISTENER = Set.of(ElbV2DataPlane.TCP_IDLE_TIMEOUT_ATTRIBUTE,
            "send_tcp_reset.on_idle_timeout.enabled");
    private static final Set<String> APPLICATION_LISTENER = Set.of(
            "routing.http.request.x_amzn_mtls_clientcert_serial_number.header_name",
            "routing.http.request.x_amzn_mtls_clientcert_issuer.header_name",
            "routing.http.request.x_amzn_mtls_clientcert_subject.header_name",
            "routing.http.request.x_amzn_mtls_clientcert_validity.header_name",
            "routing.http.request.x_amzn_mtls_clientcert_leaf.header_name",
            "routing.http.request.x_amzn_mtls_clientcert.header_name",
            "routing.http.request.x_amzn_tls_version.header_name",
            "routing.http.request.x_amzn_tls_cipher_suite.header_name",
            "routing.http.response.server.enabled",
            "routing.http.response.strict_transport_security.header_value",
            "routing.http.response.access_control_allow_origin.header_value",
            "routing.http.response.access_control_allow_methods.header_value",
            "routing.http.response.access_control_allow_headers.header_value",
            "routing.http.response.access_control_allow_credentials.header_value",
            "routing.http.response.access_control_expose_headers.header_value",
            "routing.http.response.access_control_max_age.header_value",
            "routing.http.response.content_security_policy.header_value",
            "routing.http.response.x_content_type_options.header_value",
            "routing.http.response.x_frame_options.header_value");

    private ElbV2AttributeRules() { }

    static void requireForLoadBalancer(LoadBalancer lb, Map<String, String> changes) {
        String type = lb.getType() == null ? "application" : lb.getType();
        changes.forEach((key, value) -> {
            // AWS answers the two types differently.
            if ("application".equals(type) && NETWORK_LOAD_BALANCER_ONLY.contains(key)) {
                throw unsupported("Load balancer attribute key '" + key
                        + "' is not supported on load balancers with type 'application'");
            }
            if ("network".equals(type) && APPLICATION_LOAD_BALANCER_ONLY.contains(key)) {
                throw invalid("Load balancer attribute key '" + key + "' is not recognized");
            }
            if (SWITCHES.contains(key)) {
                requireSwitch(key, value);
            }
            if ("application".equals(type) && CROSS_ZONE.equals(key) && !"true".equals(value)) {
                throw invalid("The value for '" + key + "' must always be 'true' for an Application Load Balancer");
            }
            if (IDLE_TIMEOUT.equals(key) && "0".equals(value)) {
                throw invalid("The value of '" + key + "' cannot be less than 1 characters");
            }
        });
    }

    /** What AWS says of an Application Load Balancer's attribute on another's listener isn't known. */
    static void requireForListenerOf(LoadBalancer lb, Map<String, String> changes) {
        for (String key : changes.keySet()) {
            if (!TCP_LISTENER.contains(key) && !APPLICATION_LISTENER.contains(key)) {
                throw invalid("Listener attribute key '" + key + "' is not recognized");
            }
        }
        if ((lb.getType() == null || "application".equals(lb.getType()))
                && changes.keySet().stream().anyMatch(TCP_LISTENER::contains)) {
            throw unsupported("The provided listener attribute is not supported");
        }
    }

    /**
     * What AWS says of a function's target group, or of a Gateway Load Balancer's, about another kind's attribute isn't
     * known, so only an unknown key is refused there.
     */
    static void requireForTargetGroup(TargetGroup group, Map<String, String> changes) {
        for (String key : changes.keySet()) {
            if (!ANY_TARGET_GROUP.contains(key) && !APPLICATION_TARGET_GROUP.contains(key)
                    && !NETWORK_TARGET_GROUP.contains(key) && !GATEWAY_TARGET_GROUP.contains(key)
                    && !MULTI_VALUE_HEADERS.equals(key)) {
                throw invalid("Target group attribute key '" + key + "' is not recognized");
            }
        }
        // Any group's targets drain by these two, so their values hold for every kind.
        if (changes.containsKey(DEREGISTRATION_DELAY)) {
            requireDeregistrationDelay(changes.get(DEREGISTRATION_DELAY));
        }
        requireSwitch(ElbV2DefaultAttributes.CONNECTION_TERMINATION,
                changes.get(ElbV2DefaultAttributes.CONNECTION_TERMINATION));
        String protocol = group.getProtocol() == null ? "" : group.getProtocol().toUpperCase(Locale.ROOT);
        if (protocol.isEmpty() || GATEWAY_PROTOCOL.equals(protocol)
                || "lambda".equalsIgnoreCase(group.getTargetType())) {
            requireSwitch(MULTI_VALUE_HEADERS, changes.get(MULTI_VALUE_HEADERS));
            return;
        }
        boolean http = HTTP_PROTOCOLS.contains(protocol);
        changes.forEach((key, value) -> requireForProtocol(protocol, http, key, value));
        if (http) {
            requireCombination(group, changes);
        }
    }

    private static void requireForProtocol(String protocol, boolean http, String key, String value) {
        if (!ANY_TARGET_GROUP.contains(key)
                && !(http ? APPLICATION_TARGET_GROUP : NETWORK_TARGET_GROUP).contains(key)) {
            // AWS's message has another name for the attribute of a function's target group.
            throw unsupported("A target group with " + protocol + " protocol does not support the attribute "
                    + (MULTI_VALUE_HEADERS.equals(key) ? "lambda.headers.multiple_values.enabled" : key));
        }
        if (STICKINESS_TYPE.equals(key)) {
            requireOneOf("Stickiness type", STICKINESS_TYPES, value);
            if (http == "source_ip".equals(value)) {
                throw unsupported("Stickiness type '" + value + "' is not supported for target groups with the "
                        + protocol + " protocol");
            }
        }
        if (ALGORITHM.equals(key)) {
            requireOneOf("Load balancer algorithm", ALGORITHMS, value);
        }
    }

    private static void requireDeregistrationDelay(String value) {
        if (value == null || !value.matches("[0-9]{1,9}") || Integer.parseInt(value) > 3600) {
            throw invalid("'" + DEREGISTRATION_DELAY + "' value '" + value + "' must be between '0-3600' inclusive");
        }
    }

    /** Asked of the attributes as they would be, if the request changes one of the two. */
    private static void requireCombination(TargetGroup group, Map<String, String> changes) {
        Map<String, String> after = ElbV2DefaultAttributes.merge(ElbV2DefaultAttributes.forTargetGroup(group),
                group.getAttributes());
        after.putAll(changes);
        String algorithm = after.get(ALGORITHM);
        if ((changes.containsKey(ALGORITHM) || changes.containsKey(SLOW_START))
                && "least_outstanding_requests".equals(algorithm) && !"0".equals(after.get(SLOW_START))) {
            throw unsupported("You cannot enable both slow start and least outstanding requests algorithm on a "
                    + "target group");
        }
        if ((changes.containsKey(ALGORITHM) || changes.containsKey(STICKINESS))
                && "weighted_random".equals(algorithm) && "true".equals(after.get(STICKINESS))) {
            throw unsupported("You cannot have both stickiness and weighted random algorithm enabled on the same "
                    + "target group.");
        }
    }

    private static void requireSwitch(String key, String value) {
        if (value != null && !"true".equals(value) && !"false".equals(value)) {
            throw invalid("The value of '" + key + "' must be 'true' or 'false', but was '" + value + "'");
        }
    }

    private static void requireOneOf(String name, List<String> allowed, String value) {
        if (!allowed.contains(value)) {
            throw invalid("'" + name + "' must be one of [" + String.join(", ", allowed) + "]");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private static AwsException unsupported(String message) {
        return new AwsException("InvalidConfigurationRequest", message, 400);
    }
}
