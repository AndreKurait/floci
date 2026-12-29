package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.testing.QueryRequests;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** The security policies are those of AWS, and a listener has one of them. */
class ElbV2SslPoliciesTest {

    private static final String REGION = "us-west-2";
    private static final String DEFAULT = "ELBSecurityPolicy-2016-08";
    private static final String ABSENT = "ELBSecurityPolicy-not-a-real-policy";

    private final ElbV2Service service = ElbV2ServiceTest.serviceWithStorage(ElbV2ServiceTest.sharedStorageFactory(),
            mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
    private final ElbV2QueryHandler handler = new ElbV2QueryHandler(service);

    @Test
    void theListHasTheProtocolsAndCiphersOfEachPolicy() {
        String all = describe();
        assertEquals(46, names(all).size());

        String one = describe("Names.member.1", "ELBSecurityPolicy-TLS13-1-3-2021-06");

        assertEquals(List.of("ELBSecurityPolicy-TLS13-1-3-2021-06"), names(one));
        assertTrue(one.contains("<SslProtocols><member>TLSv1.3</member></SslProtocols><Ciphers>"
                + "<member><Name>TLS_AES_128_GCM_SHA256</Name><Priority>1</Priority></member>"
                + "<member><Name>TLS_AES_256_GCM_SHA384</Name><Priority>2</Priority></member>"
                + "<member><Name>TLS_CHACHA20_POLY1305_SHA256</Name><Priority>3</Priority></member></Ciphers>"
                + "<SupportedLoadBalancerTypes><member>application</member><member>network</member>"
                + "</SupportedLoadBalancerTypes>"), one);
    }

    @Test
    void pagesKeepTheOrderOfTheList() {
        List<String> paged = new ArrayList<>();
        String page = describe("PageSize", "7");
        while (true) {
            paged.addAll(names(page));
            String marker = XmlParser.extractFirst(page, "NextMarker", null);
            if (marker == null) {
                break;
            }
            page = describe("PageSize", "7", "Marker", marker);
        }

        assertEquals(names(describe()), paged);
        assertEquals(DEFAULT, paged.getFirst());
    }

    @ParameterizedTest
    @CsvSource({"application, 46", "network, 46", "gateway, 0"})
    void theTypeOfLoadBalancerFiltersTheList(String type, int policies) {
        assertEquals(policies, names(describe("LoadBalancerType", type)).size());
    }

    @Test
    void aNameOfNoPolicyIsRefused() {
        assertRefused("DescribeSSLPolicies", "One or more SSL policies not found", "Names.member.1", ABSENT);
        assertRefused("DescribeSSLPolicies", "One or more SSL policies not found",
                "Names.member.1", DEFAULT, "Names.member.2", ABSENT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTPS", "TLS"})
    void aSecureListenerNeedsAPolicyThatIsThere(String protocol) {
        boolean tls = "TLS".equals(protocol);
        String loadBalancer = service.createLoadBalancer(REGION, "front", "internal", tls ? "network" : "application",
                "ipv4", List.of("subnet-a", "subnet-b"), List.of(), Map.of()).getLoadBalancerArn();
        String targetGroup = service.createTargetGroup(REGION, "front", tls ? "TCP" : "HTTP", null, 80, "vpc-a", "ip",
                null, null, null, null, null, null, null, null, null, null, Map.of()).getTargetGroupArn();

        assertRefused("CreateListener", "SSL policy '" + ABSENT + "' not found", "LoadBalancerArn", loadBalancer,
                "Protocol", protocol, "Port", "443", "SslPolicy", ABSENT, "Certificates.member.1.CertificateArn", "a",
                "DefaultActions.member.1.Type", "forward", "DefaultActions.member.1.TargetGroupArn", targetGroup);

        String listener = service.createListener(REGION, loadBalancer, tls ? "TCP" : "HTTP", 80, null, List.of(),
                List.of(), List.of(), Map.of()).getListenerArn();
        assertRefused("ModifyListener", "SSL policy '" + ABSENT + "' not found", "ListenerArn", listener,
                "Protocol", protocol, "SslPolicy", ABSENT, "Certificates.member.1.CertificateArn", "a");
    }

    @Test
    void aListenerKeepsThePolicyOfAnEarlierVersion() {
        String loadBalancer = service.createLoadBalancer(REGION, "front", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), List.of(), Map.of()).getLoadBalancerArn();
        String arn = service.createListener(REGION, loadBalancer, "HTTPS", 443, DEFAULT, List.of("a"), List.of(),
                List.of(), Map.of()).getListenerArn();
        Listener stored = JsonMapper.shared().convertValue(service.requireListener(REGION, arn), Listener.class);
        stored.setSslPolicy(ABSENT);
        service.restoreListenerSettings(REGION, arn, stored);

        service.modifyListener(REGION, arn, "HTTPS", 8443, ABSENT, null, null, null);

        assertEquals(8443, service.requireListener(REGION, arn).getPort());
        assertRefused("ModifyListener", "SSL policy 'other' not found", "ListenerArn", arn, "SslPolicy", "other");
    }

    private String describe(String... parameters) {
        Response response = handle("DescribeSSLPolicies", parameters);
        assertEquals(200, response.getStatus(), () -> String.valueOf(response.getEntity()));
        return (String) response.getEntity();
    }

    private void assertRefused(String action, String message, String... parameters) {
        String body = (String) handle(action, parameters).getEntity();
        assertEquals(message, XmlParser.extractFirst(body, "Message", null));
        assertEquals("SSLPolicyNotFound", XmlParser.extractFirst(body, "Code", null));
    }

    private Response handle(String action, String... parameters) {
        MultivaluedMap<String, String> params = QueryRequests.params(parameters);
        return handler.handle(action, params, REGION);
    }

    private static List<String> names(String xml) {
        return XmlParser.extractAll(xml, "Name").stream().filter(name -> name.startsWith("ELBSecurityPolicy-")).toList();
    }
}
