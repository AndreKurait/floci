package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** What a request makes of a listener is taken or refused as AWS does, with its codes and texts. */
class ElbV2ListenerRequestsTest {

    private static final String REGION = "us-west-2";

    private final ElbV2Service service = ElbV2ServiceTest.serviceWithStorage(ElbV2ServiceTest.sharedStorageFactory(),
            mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
    private final ElbV2QueryHandler handler = new ElbV2QueryHandler(service);

    @Test
    void aRepeatedCreateListenerGivesTheListenerThatIsThere() {
        String loadBalancer = loadBalancer("application");
        String listener = created(create(loadBalancer, 80));

        assertEquals(listener, created(create(loadBalancer, 80)));

        assertEquals(1, service.describeListeners(REGION, loadBalancer, null).size());
    }

    @ParameterizedTest
    @CsvSource({
            "DefaultActions.member.1.FixedResponseConfig.StatusCode, 404",
            "DefaultActions.member.1.FixedResponseConfig.MessageBody, other",
            "Tags.member.1.Value, other"})
    void aSecondListenerOnThePortIsRefused(String parameter, String value) {
        String loadBalancer = loadBalancer("application");
        MultivaluedMap<String, String> request = create(loadBalancer, 80);
        request.putSingle("Tags.member.1.Key", "team");
        request.putSingle("Tags.member.1.Value", "edge");
        String listener = created(request);
        assertEquals(listener, created(request));

        request.putSingle(parameter, value);

        assertRefused("CreateListener", request, "DuplicateListener",
                "A listener already exists on this port for this load balancer '" + loadBalancer + "'");
    }

    @Test
    void aGatewayLoadBalancerHasOneListener() {
        String loadBalancer = loadBalancer("gateway");
        MultivaluedMap<String, String> request = forwarding(loadBalancer, "first");
        String listener = created(request);
        assertEquals(listener, created(request));

        assertRefused("CreateListener", forwarding(loadBalancer, "second"), "DuplicateListener",
                "A listener already exists on this port for this load balancer '" + loadBalancer + "'");
    }

    @Test
    void aLoadBalancerHasAtMostFiftyListeners() {
        String loadBalancer = loadBalancer("application");
        for (int port = 1; port <= 50; port++) {
            created(create(loadBalancer, port));
        }

        assertRefused("CreateListener", create(loadBalancer, 51), "TooManyListeners",
                "The maximum number of listeners on load balancer '" + loadBalancer + "' has been reached");

        service.deleteListener(REGION, created(create(loadBalancer, 50)));
        created(create(loadBalancer, 51));
    }

    @Test
    void anAlpnPolicyNeedsTls() {
        String loadBalancer = loadBalancer("network");
        String targetGroup = targetGroup("tcp", "TCP");
        MultivaluedMap<String, String> request = request("LoadBalancerArn", loadBalancer);
        request.putSingle("Protocol", "TCP");
        request.putSingle("Port", "443");
        request.putSingle("DefaultActions.member.1.Type", "forward");
        request.putSingle("DefaultActions.member.1.TargetGroupArn", targetGroup);
        String listener = created(request);
        request.putSingle("Port", "444");
        request.putSingle("AlpnPolicy.member.1", "HTTP2Preferred");

        assertRefused("CreateListener", request, "ValidationError",
                "ALPN policy cannot be set for non secure listeners");
        MultivaluedMap<String, String> change = request("ListenerArn", listener);
        change.putSingle("AlpnPolicy.member.1", "HTTP2Preferred");
        assertRefused("ModifyListener", change, "ValidationError",
                "ALPN policy cannot be set for non secure listeners");
    }

    @ParameterizedTest
    @CsvSource({
            "application, HTTP, HTTP HTTPS", "application, HTTPS, HTTP HTTPS",
            "network, TCP, TCP TCP_UDP TCP_QUIC", "network, TLS, TCP TLS", "network, UDP, UDP TCP_UDP",
            "network, TCP_UDP, TCP_UDP", "network, QUIC, QUIC TCP_QUIC", "network, TCP_QUIC, TCP_QUIC"})
    void aListenerForwardsToTheProtocolsThatGoWithItsOwn(String type, String protocol, String compatible) {
        String loadBalancer = loadBalancer(type);
        List<String> taken = List.of(compatible.split(" "));
        int port = 1;
        for (String group : List.of("HTTP", "HTTPS", "TCP", "TLS", "UDP", "TCP_UDP", "QUIC", "TCP_QUIC", "GENEVE")) {
            String targetGroup = targetGroup(group.replace('_', '-'), group);
            MultivaluedMap<String, String> request = request("LoadBalancerArn", loadBalancer);
            request.putSingle("Protocol", protocol);
            request.putSingle("Port", String.valueOf(port++));
            request.putSingle("Certificates.member.1.CertificateArn", "certificate");
            request.putSingle("DefaultActions.member.1.Type", "forward");
            request.putSingle("DefaultActions.member.1.TargetGroupArn", targetGroup);

            if (taken.contains(group)) {
                created(request);
            } else {
                assertRefused("CreateListener", request, "IncompatibleProtocols",
                        "The listener and the following target groups have incompatible protocols: " + targetGroup);
            }
        }
        assertEquals(taken.size(), service.describeListeners(REGION, loadBalancer, null).size());
    }

    @Test
    void aChangeKeepsTheProtocolsCompatible() {
        String loadBalancer = loadBalancer("application");
        String listener = created(create(loadBalancer, 80));
        String tcp = targetGroup("tcp", "TCP");
        String message = "The listener and the following target groups have incompatible protocols: " + tcp;
        MultivaluedMap<String, String> change = request("ListenerArn", listener);
        change.putSingle("DefaultActions.member.1.Type", "forward");
        change.putSingle("DefaultActions.member.1.TargetGroupArn", tcp);
        assertRefused("ModifyListener", change, "IncompatibleProtocols", message);

        MultivaluedMap<String, String> rule = request("ListenerArn", listener);
        rule.putSingle("Priority", "1");
        rule.putSingle("Conditions.member.1.Field", "path-pattern");
        rule.putSingle("Conditions.member.1.Values.member.1", "/a");
        rule.putSingle("Actions.member.1.Type", "forward");
        rule.putSingle("Actions.member.1.ForwardConfig.TargetGroups.member.1.TargetGroupArn", tcp);
        assertRefused("CreateRule", rule, "IncompatibleProtocols", message);
        rule.putSingle("Actions.member.1.ForwardConfig.TargetGroups.member.1.TargetGroupArn",
                targetGroup("http", "HTTP"));
        Response created = handler.handle("CreateRule", rule, REGION);
        rule.remove("ListenerArn");
        rule.remove("Priority");
        rule.putSingle("RuleArn", XmlParser.extractFirst((String) created.getEntity(), "RuleArn", null));
        rule.putSingle("Actions.member.1.ForwardConfig.TargetGroups.member.1.TargetGroupArn", tcp);
        assertRefused("ModifyRule", rule, "IncompatibleProtocols", message);
    }

    @Test
    void aListenerKeepsTheTargetGroupOfAnEarlierVersion() {
        String listener = created(create(loadBalancer("application"), 80));
        Listener stored = JsonMapper.shared().convertValue(service.requireListener(REGION, listener), Listener.class);
        Action forward = new Action();
        forward.setType("forward");
        forward.setTargetGroupArn(targetGroup("tcp", "TCP"));
        stored.setDefaultActions(List.of(forward));
        service.restoreListenerSettings(REGION, listener, stored);

        service.modifyListener(REGION, listener, "HTTP", 8080, null, null, List.of(forward), null);

        assertEquals(8080, service.requireListener(REGION, listener).getPort());
    }

    @Test
    void aListenerDoesNotTakeAProtocolItsTargetGroupIsNotFor() {
        String loadBalancer = loadBalancer("network");
        String tcp = targetGroup("tcp", "TCP");
        MultivaluedMap<String, String> request = request("LoadBalancerArn", loadBalancer);
        request.putSingle("Protocol", "TCP");
        request.putSingle("Port", "53");
        request.putSingle("DefaultActions.member.1.Type", "forward");
        request.putSingle("DefaultActions.member.1.TargetGroupArn", tcp);
        MultivaluedMap<String, String> change = request("ListenerArn", created(request));
        change.putSingle("Protocol", "UDP");

        assertRefused("ModifyListener", change, "IncompatibleProtocols",
                "The listener and the following target groups have incompatible protocols: " + tcp);

        change.putSingle("DefaultActions.member.1.Type", "forward");
        change.putSingle("DefaultActions.member.1.TargetGroupArn", targetGroup("udp", "UDP"));
        assertEquals(200, handler.handle("ModifyListener", change, REGION).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "network"})
    void anAttributeOfNoListenerIsRefused(String type) {
        String loadBalancer = loadBalancer(type);
        String listener = service.createListener(REGION, loadBalancer, "network".equals(type) ? "TCP" : "HTTP", 80,
                null, List.of(), List.of(), List.of(), Map.of()).getListenerArn();
        MultivaluedMap<String, String> request = request("ListenerArn", listener);
        request.putSingle("Attributes.member.1.Key", "routing.http.response.server.on");
        request.putSingle("Attributes.member.1.Value", "false");

        assertRefused("ModifyListenerAttributes", request, "ValidationError",
                "Listener attribute key 'routing.http.response.server.on' is not recognized");
    }

    private String loadBalancer(String type) {
        return service.createLoadBalancer(REGION, "front", "internal", type, "ipv4",
                List.of("subnet-a", "subnet-b"), List.of(), Map.of()).getLoadBalancerArn();
    }

    private String targetGroup(String name, String protocol) {
        return service.createTargetGroup(REGION, name, protocol, null, 80, "vpc-a", "ip", null, null, null,
                null, null, null, null, null, null, null, Map.of()).getTargetGroupArn();
    }

    private MultivaluedMap<String, String> forwarding(String loadBalancer, String targetGroup) {
        MultivaluedMap<String, String> params = request("LoadBalancerArn", loadBalancer);
        params.putSingle("DefaultActions.member.1.Type", "forward");
        params.putSingle("DefaultActions.member.1.TargetGroupArn", targetGroup(targetGroup, "GENEVE"));
        return params;
    }

    private static MultivaluedMap<String, String> create(String loadBalancer, int port) {
        MultivaluedMap<String, String> params = request("LoadBalancerArn", loadBalancer);
        params.putSingle("Protocol", "HTTP");
        params.putSingle("Port", String.valueOf(port));
        params.putSingle("DefaultActions.member.1.Type", "fixed-response");
        params.putSingle("DefaultActions.member.1.FixedResponseConfig.StatusCode", "200");
        return params;
    }

    private static MultivaluedMap<String, String> request(String parameter, String value) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle(parameter, value);
        return params;
    }

    private String created(MultivaluedMap<String, String> params) {
        Response response = handler.handle("CreateListener", params, REGION);
        assertEquals(200, response.getStatus(), () -> String.valueOf(response.getEntity()));
        return XmlParser.extractFirst((String) response.getEntity(), "ListenerArn", null);
    }

    private void assertRefused(String action, MultivaluedMap<String, String> params, String code, String message) {
        Response response = handler.handle(action, params, REGION);
        String body = (String) response.getEntity();
        assertEquals(400, response.getStatus(), body);
        assertEquals(code, XmlParser.extractFirst(body, "Code", null));
        assertEquals(message, XmlParser.extractFirst(body, "Message", null));
    }
}
