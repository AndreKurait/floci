package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.IamConditionContextResolver;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The condition keys of a listener whose request leaves its protocol or its security policy to the service. */
class ElbV2OmittedMembersTest {

    private static final String PROTOCOL = "elasticloadbalancing:ListenerProtocol";
    private static final String POLICY = "elasticloadbalancing:SecurityPolicy";
    private static final String APPLICATION = balancer("app");

    @Test
    void aListenerWithoutAProtocolIsCheckedAsTheOneItIsMadeAs() {
        assertEquals(Map.of(PROTOCOL, List.of("HTTP")), keys("CreateListener", Map.of("LoadBalancerArn", APPLICATION)));
        assertEquals(Map.of(PROTOCOL, List.of("HTTP")), keys("CreateListener", Map.of("LoadBalancerArn", APPLICATION,
                "Protocol", "http")));
    }

    @Test
    void aSecureListenerWithoutAPolicyIsCheckedAsTheOneItIsMadeWith() {
        for (String protocol : List.of("HTTPS", "TLS")) {
            assertEquals(Map.of(PROTOCOL, List.of(protocol), POLICY, List.of("ELBSecurityPolicy-2016-08")),
                    keys("CreateListener", Map.of("LoadBalancerArn", APPLICATION, "Protocol", protocol)));
        }
        assertEquals(Map.of(PROTOCOL, List.of("HTTPS"), POLICY, List.of("ELBSecurityPolicy-TLS13-1-2-2021-06")),
                keys("CreateListener", Map.of("LoadBalancerArn", APPLICATION, "Protocol", "HTTPS",
                        "SslPolicy", "ELBSecurityPolicy-TLS13-1-2-2021-06")));
        assertEquals(Map.of(PROTOCOL, List.of("TCP")), keys("CreateListener", Map.of("LoadBalancerArn", APPLICATION,
                "Protocol", "TCP")));
    }

    /** "You can't specify a protocol for a Gateway Load Balancer": its listeners have none a request could name. */
    @Test
    void aGatewayLoadBalancersListenerHasNoProtocolKey() {
        assertEquals(Map.of(), keys("CreateListener", Map.of("LoadBalancerArn", balancer("gwy"))));
    }

    /** A change that names neither leaves the listener's own. */
    @Test
    void aChangeHoldsWhatItsRequestNamesAlone() {
        String listener = APPLICATION.replace(":loadbalancer/", ":listener/") + "/0123456789abcdef";
        assertEquals(Map.of(), keys("ModifyListener", Map.of("ListenerArn", listener)));
        assertEquals(Map.of(PROTOCOL, List.of("TLS")), keys("ModifyListener", Map.of("ListenerArn", listener,
                "Protocol", "TLS")));
    }

    private static Map<String, List<String>> keys(String operation, Map<String, String> parameters) {
        Map<String, String> form = new HashMap<>(parameters);
        form.put("Action", operation);
        return IamConditionContextResolver.requestConditionsOfForm("elasticloadbalancing:" + operation, form,
                new ElbV2OmittedMembers());
    }

    private static String balancer(String type) {
        return "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/" + type + "/b/0123456789abcdef";
    }
}
