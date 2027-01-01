package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.allowPublications;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The messages are recorded from AWS:
 * https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_load_balancer_attribute_legality_by_type_rejected.py
 * https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_target_group_attribute_legality_by_protocol_rejected.py
 * https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_modify_listener_attributes_invalid_config_fails.py
 */
class ElbV2AttributeRulesTest {

    private static final String REGION = ElbV2ServiceTest.REGION;

    private final ElbV2Service service = new ElbV2Service();

    @BeforeEach
    void setUp() {
        service.dataPlane = mock(ElbV2DataPlane.class);
        allowPublications(service.dataPlane);
        service.healthChecker = mock(ElbV2HealthChecker.class);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.ec2Service = mock(Ec2Service.class);
        ElbV2ServiceTest.stubAlbSubnets(service.ec2Service);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "application|dns_record.client_routing_policy|availability_zone_affinity|InvalidConfigurationRequest|"
                + "Load balancer attribute key 'dns_record.client_routing_policy' is not supported on load balancers "
                + "with type 'application'",
        "application|load_balancing.cross_zone.enabled|false|ValidationError|The value for "
                + "'load_balancing.cross_zone.enabled' must always be 'true' for an Application Load Balancer",
        "application|idle_timeout.timeout_seconds|0|ValidationError|"
                + "The value of 'idle_timeout.timeout_seconds' cannot be less than 1 characters",
        "application|routing.http2.enabled|maybe|ValidationError|"
                + "The value of 'routing.http2.enabled' must be 'true' or 'false', but was 'maybe'",
        "network|idle_timeout.timeout_seconds|120|ValidationError|"
                + "Load balancer attribute key 'idle_timeout.timeout_seconds' is not recognized",
        "network|routing.http2.enabled|false|ValidationError|"
                + "Load balancer attribute key 'routing.http2.enabled' is not recognized"})
    void aLoadBalancerRefusesWhatItsTypeCannotHaveAndKeepsItsAttributes(String type, String key, String value,
                                                                        String code, String message) {
        LoadBalancer lb = loadBalancer(type);
        Map<String, String> changes = new LinkedHashMap<>(Map.of("deletion_protection.enabled", "true"));
        changes.put(key, value);

        assertRefused(code, message,
                () -> service.modifyLoadBalancerAttributes(REGION, lb.getLoadBalancerArn(), changes));

        assertEquals(Map.of(), lb.getAttributes());
    }

    @Test
    void aLoadBalancerTakesWhatItsTypeCanHave() {
        LoadBalancer alb = loadBalancer("application");
        LoadBalancer nlb = loadBalancer("network");
        Map<String, String> ofAlb = Map.of("idle_timeout.timeout_seconds", "120", "routing.http2.enabled", "false",
                "load_balancing.cross_zone.enabled", "true", "deletion_protection.enabled", "false");
        Map<String, String> ofNlb = Map.of("load_balancing.cross_zone.enabled", "true",
                "dns_record.client_routing_policy", "availability_zone_affinity");

        service.modifyLoadBalancerAttributes(REGION, alb.getLoadBalancerArn(), ofAlb);
        service.modifyLoadBalancerAttributes(REGION, nlb.getLoadBalancerArn(), ofNlb);

        assertEquals(ofAlb, alb.getAttributes());
        assertEquals(ofNlb, nlb.getAttributes());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "HTTP|stickiness.type|source_ip|InvalidConfigurationRequest|"
                + "Stickiness type 'source_ip' is not supported for target groups with the HTTP protocol",
        "HTTP|preserve_client_ip.enabled|true|InvalidConfigurationRequest|"
                + "A target group with HTTP protocol does not support the attribute preserve_client_ip.enabled",
        "HTTP|proxy_protocol_v2.enabled|true|InvalidConfigurationRequest|"
                + "A target group with HTTP protocol does not support the attribute proxy_protocol_v2.enabled",
        "HTTP|lambda.multi_value_headers.enabled|true|InvalidConfigurationRequest|"
                + "A target group with HTTP protocol does not support the attribute "
                + "lambda.headers.multiple_values.enabled",
        "TCP|stickiness.type|lb_cookie|InvalidConfigurationRequest|"
                + "Stickiness type 'lb_cookie' is not supported for target groups with the TCP protocol",
        "TCP|slow_start.duration_seconds|60|InvalidConfigurationRequest|"
                + "A target group with TCP protocol does not support the attribute slow_start.duration_seconds",
        "TCP|load_balancing.algorithm.type|least_outstanding_requests|InvalidConfigurationRequest|"
                + "A target group with TCP protocol does not support the attribute load_balancing.algorithm.type",
        "HTTP|stickiness.type|other|ValidationError|"
                + "'Stickiness type' must be one of [app_cookie, lb_cookie, source_ip]",
        "HTTP|load_balancing.algorithm.type|other|ValidationError|'Load balancer algorithm' must be one of "
                + "[round_robin, weighted_random, least_outstanding_requests]",
        "HTTP|deregistration_delay.timeout_seconds|99999|ValidationError|"
                + "'deregistration_delay.timeout_seconds' value '99999' must be between '0-3600' inclusive",
        "TCP|deregistration_delay.timeout_seconds|+30|ValidationError|"
                + "'deregistration_delay.timeout_seconds' value '+30' must be between '0-3600' inclusive",
        "GENEVE|deregistration_delay.timeout_seconds|soon|ValidationError|"
                + "'deregistration_delay.timeout_seconds' value 'soon' must be between '0-3600' inclusive",
        "UDP|deregistration_delay.connection_termination.enabled|yes|ValidationError|The value of "
                + "'deregistration_delay.connection_termination.enabled' must be 'true' or 'false', but was 'yes'",
        "HTTP|not.a.real.attribute|1|ValidationError|"
                + "Target group attribute key 'not.a.real.attribute' is not recognized"})
    void aTargetGroupRefusesWhatItsProtocolCannotHaveAndKeepsItsAttributes(String protocol, String key, String value,
                                                                           String code, String message) {
        TargetGroup group = targetGroup(protocol, "ip");
        Map<String, String> changes = new LinkedHashMap<>(Map.of("stickiness.enabled", "true"));
        changes.put(key, value);

        assertRefused(code, message,
                () -> service.modifyTargetGroupAttributes(REGION, group.getTargetGroupArn(), changes));

        assertEquals(Map.of(), group.getAttributes());
    }

    @Test
    void slowStartAndLeastOutstandingRequestsExcludeEachOther() {
        String message = "You cannot enable both slow start and least outstanding requests algorithm on a target group";
        String arn = targetGroup("HTTP", "ip").getTargetGroupArn();
        service.modifyTargetGroupAttributes(REGION, arn, Map.of("slow_start.duration_seconds", "60"));
        assertRefused("InvalidConfigurationRequest", message, () -> service.modifyTargetGroupAttributes(REGION, arn,
                Map.of("load_balancing.algorithm.type", "least_outstanding_requests")));

        service.modifyTargetGroupAttributes(REGION, arn, Map.of("slow_start.duration_seconds", "0"));
        service.modifyTargetGroupAttributes(REGION, arn,
                Map.of("load_balancing.algorithm.type", "least_outstanding_requests"));
        assertRefused("InvalidConfigurationRequest", message, () -> service.modifyTargetGroupAttributes(REGION, arn,
                Map.of("slow_start.duration_seconds", "60")));

        // One request can turn one off and the other on.
        service.modifyTargetGroupAttributes(REGION, arn, Map.of("slow_start.duration_seconds", "60",
                "load_balancing.algorithm.type", "round_robin"));
    }

    @Test
    void stickinessAndWeightedRandomExcludeEachOther() {
        TargetGroup group = targetGroup("HTTP", "ip");
        String arn = group.getTargetGroupArn();
        service.modifyTargetGroupAttributes(REGION, arn, Map.of("stickiness.enabled", "true"));
        assertRefused("InvalidConfigurationRequest", "You cannot have both stickiness and weighted random algorithm "
                + "enabled on the same target group.", () -> service.modifyTargetGroupAttributes(REGION, arn,
                Map.of("load_balancing.algorithm.type", "weighted_random")));

        // A group that an earlier version gave both still takes other changes.
        group.getAttributes().put("load_balancing.algorithm.type", "weighted_random");
        service.modifyTargetGroupAttributes(REGION, arn, Map.of("deregistration_delay.timeout_seconds", "5"));
        service.modifyTargetGroupAttributes(REGION, arn, Map.of("stickiness.enabled", "false"));
    }

    @ParameterizedTest
    @CsvSource({"TCP,ip,preserve_client_ip.enabled,false", "TLS,instance,proxy_protocol_v2.enabled,true",
        "UDP,ip,stickiness.type,source_ip", "HTTPS,ip,stickiness.type,app_cookie",
        "HTTP,instance,load_balancing.cross_zone.enabled,use_load_balancer_configuration",
        "GENEVE,ip,stickiness.type,source_ip_dest_ip", "GENEVE,ip,target_failover.on_unhealthy,rebalance"})
    void aTargetGroupTakesWhatItsProtocolCanHave(String protocol, String targetType, String key, String value) {
        TargetGroup group = targetGroup(protocol, targetType);

        service.modifyTargetGroupAttributes(REGION, group.getTargetGroupArn(), Map.of(key, value));

        assertEquals(Map.of(key, value), group.getAttributes());
    }

    @Test
    void aFunctionsTargetGroupTakesItsAttribute() {
        TargetGroup group = service.createTargetGroup(REGION, "function", null, null, null, null, "lambda", null, null,
                null, null, null, null, null, null, null, null, Map.of());
        assertDoesNotThrow(() -> service.modifyTargetGroupAttributes(REGION, group.getTargetGroupArn(),
                Map.of("lambda.multi_value_headers.enabled", "true")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tcp.idle_timeout.seconds", "send_tcp_reset.on_idle_timeout.enabled"})
    void anApplicationLoadBalancersListenerHasNoTcpAttribute(String key) {
        String arn = service.createListener(REGION, loadBalancer("application").getLoadBalancerArn(), "HTTP", 8080,
                null, List.of(), List.of(), List.of(), Map.of()).getListenerArn();

        assertRefused("InvalidConfigurationRequest", "The provided listener attribute is not supported",
                () -> service.modifyListenerAttributes(REGION, arn, Map.of(key, "100")));

        service.modifyListenerAttributes(REGION, arn, Map.of("routing.http.response.server.enabled", "false"));
        assertEquals(Map.of("routing.http.response.server.enabled", "false"),
                service.describeListenerAttributes(REGION, arn));
    }

    private static void assertRefused(String code, String message, Runnable request) {
        AwsException refusal = assertThrows(AwsException.class, request::run);
        assertEquals(message, refusal.getMessage());
        assertEquals(code, refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
    }

    private LoadBalancer loadBalancer(String type) {
        return service.createLoadBalancer(REGION, "lb-" + type, "internal", type, "ipv4",
                List.of("subnet-a", "subnet-b"), List.of(), Map.of());
    }

    private TargetGroup targetGroup(String protocol, String targetType) {
        return service.createTargetGroup(REGION, "group", protocol, null, "GENEVE".equals(protocol) ? 6081 : 80,
                "vpc-a", targetType, null, null, null, null, null, null, null, null, null, null, Map.of());
    }
}
