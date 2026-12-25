package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleCondition;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.AlbFixtures.awaitListenerSocket;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which requests to a real listener the conditions of its rules match. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2RuleConditionMatchIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    private ElasticLoadBalancingV2Client elb;
    private String loadBalancerArn;
    private String listenerArn;
    private int listenerPort;

    @BeforeEach
    void startAListenerThatAnswersNone() throws IOException {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1, endpoint);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("rule-condition-lb");
        listenerArn = listener(loadBalancerArn);
        awaitListenerSocket(listenerPort);
    }

    @AfterEach
    void removeTheLoadBalancer() {
        deleteListener(listenerArn);
        deleteLoadBalancer(loadBalancerArn);
        elb.close();
    }

    // Catches: a path pattern took a path that differs from it in case.
    @Test
    void aPathPatternIsComparedWithCase() throws Exception {
        answer(1, "path", RuleCondition.builder().field("path-pattern").values("/Img/*.PNG").build());

        assertEquals("path", ask("GET", "/Img/a.PNG"));
        assertEquals("none", ask("GET", "/img/a.PNG"));
        assertEquals("none", ask("GET", "/Img/a.png"));
    }

    // Catches: of a header sent more than once only the first value was compared.
    @Test
    void everyValueOfAHeaderIsCompared() throws Exception {
        answer(1, "header", RuleCondition.builder().field("http-header")
                .httpHeaderConfig(header -> header.httpHeaderName("X-Team").values("blue-*")).build());

        assertEquals("header", ask("GET", "/", "x-team: red", "X-Team: BLUE-1"));
        assertEquals("none", ask("GET", "/", "X-Team: red", "X-Other: blue-1"));
        assertEquals("none", ask("GET", "/"));
    }

    @Test
    void aMethodIsComparedWithCase() throws Exception {
        answer(1, "method", RuleCondition.builder().field("http-request-method")
                .httpRequestMethodConfig(method -> method.values("PURGE")).build());

        assertEquals("method", ask("PURGE", "/"));
        assertEquals("none", ask("purge", "/"));
    }

    private String listener(String loadBalancer) {
        return elb.createListener(request -> request.loadBalancerArn(loadBalancer).protocol("HTTP").port(listenerPort)
                .defaultActions(fixedResponse("none"))).listeners().getFirst().listenerArn();
    }

    private Rule answer(int priority, String body, RuleCondition... conditions) {
        return elb.createRule(request -> request.listenerArn(listenerArn).priority(priority).conditions(conditions)
                .actions(fixedResponse(body))).rules().getFirst();
    }

    private static Action fixedResponse(String body) {
        return Action.builder().type("fixed-response").fixedResponseConfig(response ->
                response.statusCode("200").contentType("text/plain").messageBody(body)).build();
    }

    private String ask(String method, String target, String... headers) throws IOException {
        return askHost("a.example", method, target, headers);
    }

    /** The body of the listener's answer to one request. */
    private String askHost(String host, String method, String target, String... headers) throws IOException {
        List<String> lines = List.of(method + " " + target + " HTTP/1.1", "Host: " + host, "Connection: close",
                String.join("\r\n", headers));
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write((String.join("\r\n", lines).strip() + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            return response.substring(response.indexOf("\r\n\r\n") + 4);
        }
    }
}
