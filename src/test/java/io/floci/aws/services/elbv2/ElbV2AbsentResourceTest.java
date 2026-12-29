package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.RuleCondition;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** An operation on a resource that is not there is refused with the code and the text that AWS answers. */
class ElbV2AbsentResourceTest {

    private static final String REGION = "us-west-2";

    private ElbV2Service service;
    private String loadBalancer;
    private String targetGroup;
    private String listener;
    private String rule;

    @BeforeEach
    void setUp() {
        service = ElbV2ServiceTest.serviceWithStorage(ElbV2ServiceTest.sharedStorageFactory(),
                mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        loadBalancer = service.createLoadBalancer(REGION, "present", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), List.of("sg-a"), Map.of("team", "edge")).getLoadBalancerArn();
        targetGroup = service.createTargetGroup(REGION, "present", "HTTP", null, 80, "vpc-a", "ip", null, null, null,
                null, null, null, null, null, null, null, Map.of()).getTargetGroupArn();
        Action fixedResponse = new Action();
        fixedResponse.setType("fixed-response");
        fixedResponse.setFixedResponseStatusCode("200");
        listener = service.createListener(REGION, loadBalancer, "HTTP", 80, null, List.of(), List.of(fixedResponse),
                List.of(), Map.of()).getListenerArn();
        RuleCondition path = new RuleCondition();
        path.setField("path-pattern");
        path.setValues(List.of("/a"));
        rule = service.createRule(REGION, listener, List.of(path), 10, List.of(fixedResponse), Map.of()).getRuleArn();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeLoadBalancerAttributes", "ModifyLoadBalancerAttributes", "SetSubnets",
            "SetSecurityGroups", "SetIpAddressType", "ModifyIpPools", "DescribeCapacityReservation",
            "ModifyCapacityReservation", "CreateListener", "DescribeListeners", "DescribeTargetGroups"})
    void aLoadBalancerIsNamedByItsArn(String action) {
        String absent = loadBalancer + "0";

        assertRefused(action, "LoadBalancerArn", absent, "LoadBalancerNotFound",
                "Load balancer '" + absent + "' not found");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DeleteListener", "ModifyListener", "DescribeListenerAttributes",
            "ModifyListenerAttributes", "AddListenerCertificates", "RemoveListenerCertificates"})
    void aListenerIsNamedByItsArn(String action) {
        String absent = listener + "0";

        assertRefused(action, "ListenerArn", absent, "ListenerNotFound", "Listener '" + absent + "' not found");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ModifyTargetGroup", "DescribeTargetGroupAttributes", "ModifyTargetGroupAttributes",
            "RegisterTargets", "DeregisterTargets", "DescribeTargetHealth"})
    void aTargetGroupIsNamedByItsArn(String action) {
        String absent = targetGroup + "0";

        assertRefused(action, "TargetGroupArn", absent, "TargetGroupNotFound",
                "Target groups '" + absent + "' not found");
    }

    @Test
    void aRuleIsNamedByItsArn() {
        assertRefused("ModifyRule", "RuleArn", rule + "0", "RuleNotFound", "Rule '" + rule + "0' not found");
    }

    @Test
    void aListDoesNotSayWhichOneIsMissing() {
        assertRefused("DescribeLoadBalancers", "LoadBalancerArns.member.2", loadBalancer + "0",
                "LoadBalancerNotFound", "One or more load balancers not found");
        assertRefused("DescribeTargetGroups", "TargetGroupArns.member.2", targetGroup + "0", "TargetGroupNotFound",
                "One or more target groups not found");
        assertRefused("DescribeTargetGroups", "Names.member.1", "absent", "TargetGroupNotFound",
                "One or more target groups not found");
        assertRefused("DescribeListeners", "ListenerArns.member.2", listener + "0", "ListenerNotFound",
                "One or more listeners not found");
        assertRefused("DescribeRules", "RuleArns.member.2", rule + "0", "RuleNotFound",
                "One or more rules not found");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeRules", "DescribeListenerCertificates"})
    void whatAnAbsentListenerHasIsNotAnEmptyList(String action) {
        assertRefused(action, "ListenerArn", listener + "0", "ListenerNotFound", "One or more listeners not found");
    }

    @Test
    void onlyTheNamesNoLoadBalancerHasAreNamed() {
        MultivaluedMap<String, String> params = request("Names.member.1", "gone");
        params.putSingle("Names.member.2", "present");
        params.putSingle("Names.member.3", "away");

        assertRefused("DescribeLoadBalancers", params, "LoadBalancerNotFound",
                "Load balancers '[gone, away]' not found");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "loadbalancer | LoadBalancerNotFound | One or more load balancers not found",
            "targetgroup  | TargetGroupNotFound  | Target groups '%s' not found",
            "listener     | ListenerNotFound     | Listener '%s' not found",
            "rule         | RuleNotFound         | Rule '%s' not found",
            "name         | ValidationError      | '%s' must be in ARN format"})
    void anAbsentResourceHasNoTags(String type, String code, String text) {
        String absent = switch (type) {
            case "loadbalancer" -> loadBalancer + "0";
            case "targetgroup" -> targetGroup + "0";
            case "listener" -> listener + "0";
            case "rule" -> rule + "0";
            default -> "present";
        };

        for (String action : List.of("AddTags", "RemoveTags", "DescribeTags")) {
            MultivaluedMap<String, String> params = request("ResourceArns.member.1", loadBalancer);
            params.putSingle("ResourceArns.member.2", absent);

            assertRefused(action, params, code, text.formatted(absent));
        }
        assertEquals(Map.of("team", "edge"), service.describeTags(List.of(loadBalancer)).get(loadBalancer));
    }

    @Test
    void theDeleteOfAListenerSucceedsAgain() {
        ElbV2QueryHandler handler = new ElbV2QueryHandler(service);

        for (int i = 0; i < 2; i++) {
            assertEquals(200, handler.handle("DeleteListener", request("ListenerArn", listener), REGION).getStatus());
            assertRefused("DescribeListeners", "ListenerArns.member.1", listener, "ListenerNotFound",
                    "One or more listeners not found");
        }
    }

    @Test
    void aListenerDeletedWithItsLoadBalancerIsNotThereToDelete() {
        ElbV2QueryHandler handler = new ElbV2QueryHandler(service);

        assertEquals(200, handler.handle("DeleteLoadBalancer", request("LoadBalancerArn", loadBalancer), REGION)
                .getStatus());

        assertRefused("DeleteListener", "ListenerArn", listener, "ListenerNotFound",
                "Listener '" + listener + "' not found");
        assertEquals(200, handler.handle("DeleteRule", request("RuleArn", rule), REGION).getStatus());
    }

    @Test
    void theOtherDeletesOfAnAbsentResourceSucceed() {
        ElbV2QueryHandler handler = new ElbV2QueryHandler(service);

        assertEquals(200, handler.handle("DeleteRule", request("RuleArn", rule + "0"), REGION).getStatus());
        assertEquals(200, handler.handle("DeleteTargetGroup", request("TargetGroupArn", targetGroup + "0"), REGION)
                .getStatus());
        assertEquals(200, handler.handle("DeleteLoadBalancer", request("LoadBalancerArn", loadBalancer + "0"), REGION)
                .getStatus());
    }

    private void assertRefused(String action, String parameter, String value, String code, String message) {
        MultivaluedMap<String, String> params = request(parameter, value);
        if (parameter.endsWith(".member.2")) {
            params.putSingle(parameter.replace(".member.2", ".member.1"), value.substring(0, value.length() - 1));
        }
        assertRefused(action, params, code, message);
    }

    private void assertRefused(String action, MultivaluedMap<String, String> params, String code, String message) {
        Response response = new ElbV2QueryHandler(service).handle(action, params, REGION);

        String xml = response.getEntity().toString();
        assertEquals(message, XmlParser.extractFirst(xml, "Message", null), action);
        assertEquals(code, XmlParser.extractFirst(xml, "Code", null), action);
        assertEquals(400, response.getStatus(), action);
    }

    /** A request for any of the operations, with the members they require besides the resource. */
    private MultivaluedMap<String, String> request(String parameter, String value) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Attributes.member.1.Key", "routing.http.drop_invalid_header_fields.enabled");
        params.putSingle("Attributes.member.1.Value", "true");
        params.putSingle("Certificates.member.1.CertificateArn", "certificate");
        params.putSingle("DefaultActions.member.1.Type", "fixed-response");
        params.putSingle("DefaultActions.member.1.FixedResponseConfig.StatusCode", "200");
        params.putSingle("IpAddressType", "ipv4");
        params.putSingle("Port", "8080");
        params.putSingle("Protocol", "HTTP");
        params.putSingle("ResetCapacityReservation", "true");
        params.putSingle("SecurityGroups.member.1", "sg-a");
        params.putSingle("Subnets.member.1", "subnet-a");
        params.putSingle("TagKeys.member.1", "team");
        params.putSingle("Tags.member.1.Key", "stage");
        params.putSingle("Tags.member.1.Value", "test");
        params.putSingle("Targets.member.1.Id", "10.0.0.1");
        params.putSingle(parameter, value);
        return params;
    }
}
