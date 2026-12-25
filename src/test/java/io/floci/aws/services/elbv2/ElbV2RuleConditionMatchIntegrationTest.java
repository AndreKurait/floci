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
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleCondition;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AlbFixtures.awaitListenerSocket;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    // Catches: a path was compared as sent, so another spelling of it missed its rule or met another one.
    @Test
    void aPathIsComparedNormalized() throws Exception {
        answer(1, "admin", RuleCondition.builder().field("path-pattern").values("/admin/*").build());
        answer(2, "report", RuleCondition.builder().field("path-pattern").regexValues("/reports/[0-9]+").build());
        answer(3, "public", RuleCondition.builder().field("path-pattern").values("/public/*").build());

        assertEquals("admin", ask("GET", "/public/../admin/users"));
        assertEquals("admin", ask("GET", "/public/%2E%2e/%61dmin/users?x=/public/"));
        assertEquals("admin", ask("GET", "/./admin/users"));
        assertEquals("report", ask("GET", "/admin/../reports/%31"));
        assertEquals("public", ask("GET", "/public/a..b"));
        assertEquals("public", ask("GET", "/public/%2e%2e%2Fadmin/users"), "an encoded slash ends no segment");
        assertEquals("none", ask("GET", "/admin/.."));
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

    // Catches: regular expressions of a host-header condition were dropped, so its rule matched no request.
    @Test
    void aHostIsMatchedByRegularExpressions() throws Exception {
        answer(1, "host", RuleCondition.builder().field("host-header")
                .hostHeaderConfig(host -> host.regexValues("^(blue|green)[.]Example[.]com$", "[0-9]+[.]example[.]org"))
                .build());

        assertEquals("host", askHost("BLUE.example.com:" + listenerPort, "GET", "/"));
        assertEquals("host", askHost("42.example.org", "GET", "/"));
        assertEquals("none", askHost("red.example.com", "GET", "/"));
        assertEquals("none", askHost("a.42.example.org", "GET", "/"), "an expression has to match the whole name");
    }

    @Test
    void aHeaderIsMatchedByRegularExpressions() throws Exception {
        answer(1, "header", RuleCondition.builder().field("http-header").httpHeaderConfig(header ->
                header.httpHeaderName("User-Agent").regexValues("mozilla/[4-5][.]0.*", ".*bot")).build());

        assertEquals("header", ask("GET", "/", "User-Agent: Mozilla/5.0 (X11)"));
        assertEquals("header", ask("GET", "/", "User-Agent: curl", "User-Agent: CrawlBot"));
        assertEquals("none", ask("GET", "/", "User-Agent: Mozilla/6.0"));
        assertEquals("none", ask("GET", "/", "User-Agent: crawlbot 2"));
        assertEquals("none", ask("GET", "/"));
    }

    @Test
    void regexValuesOfTheConditionItselfAreThoseOfItsConfiguration() throws Exception {
        Rule rule = answer(1, "both", RuleCondition.builder().field("host-header").regexValues("a[.].+").build(),
                RuleCondition.builder().field("path-pattern").regexValues("/[a-c]").build());

        assertEquals("both", ask("GET", "/b"));
        assertEquals("none", ask("GET", "/B"));
        List<RuleCondition> conditions = elb.describeRules(request -> request.ruleArns(rule.ruleArn())).rules()
                .getFirst().conditions();
        assertEquals(List.of("a[.].+"), conditions.getFirst().hostHeaderConfig().regexValues());
        assertEquals(List.of(), conditions.getFirst().hostHeaderConfig().values());
        assertEquals(List.of("/[a-c]"), conditions.getLast().pathPatternConfig().regexValues());

        elb.modifyRule(request -> request.ruleArn(rule.ruleArn()).conditions(condition -> condition
                .field("http-header").httpHeaderConfig(header -> header.httpHeaderName("X-Team").regexValues("b.*"))));
        assertEquals("both", ask("GET", "/B", "X-Team: blue"));
        RuleCondition header = elb.describeRules(request -> request.ruleArns(rule.ruleArn())).rules().getFirst()
                .conditions().getFirst();
        assertEquals("X-Team", header.httpHeaderConfig().httpHeaderName());
        assertEquals(List.of("b.*"), header.httpHeaderConfig().regexValues());
        assertEquals(List.of(), header.httpHeaderConfig().values());
    }

    @Test
    void regularExpressionsOfHostsAndHeadersAreChecked() {
        refused("You must provide exactly one of the following: ['Values' 'RegexValues']"
                        + " for config of type 'HostHeaderConfig'",
                condition -> condition.field("host-header").values("a.example").regexValues("a[.]example"));
        refused("You must provide exactly one of the following: ['Values' 'RegexValues']"
                        + " for config of type 'HttpHeaderConfig'",
                condition -> condition.field("http-header").httpHeaderConfig(header ->
                        header.httpHeaderName("X-Team").values("blue").regexValues("b.*")));
        refused("One or more provided condition regex values are not valid",
                condition -> condition.field("host-header").hostHeaderConfig(host -> host.regexValues("(?=a)")));
        refused("A condition can have at most three match evaluations.",
                condition -> condition.field("http-header").httpHeaderConfig(header ->
                        header.httpHeaderName("X-Team").regexValues("a", "b", "c", "d")));
        refused("HostHeaderConfig.RegexValues requires the host-header field.",
                condition -> condition.field("path-pattern").hostHeaderConfig(host -> host.regexValues("a[.]b")));
        refused("'RegexValues' is not supported for a condition of type 'source-ip'",
                condition -> condition.field("source-ip").regexValues("10[.].*"));
        assertEquals(1, elb.describeRules(request -> request.listenerArn(listenerArn)).rules().size());
    }

    // Catches: of two load balancers on a port, one that names its hosts by an expression was not found.
    @Test
    void anExpressionNamesTheLoadBalancerOfAHost() throws Exception {
        answer(1, "first", RuleCondition.builder().field("host-header").regexValues("first[.].+").build());
        String other = createLoadBalancer("rule-condition-other");
        String otherListener = listener(other);
        try {
            elb.createRule(request -> request.listenerArn(otherListener).priority(1)
                    .conditions(condition -> condition.field("host-header").regexValues("second[.].+"))
                    .actions(fixedResponse("second")));

            assertEquals("first", askHost("first.example", "GET", "/"));
            assertEquals("second", askHost("second.example", "GET", "/"));
        } finally {
            deleteListener(otherListener);
            deleteLoadBalancer(other);
        }
    }

    private void refused(String message, Consumer<RuleCondition.Builder> condition) {
        ElasticLoadBalancingV2Exception refusal = assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb.createRule(request -> request.listenerArn(listenerArn).priority(1).conditions(condition)
                        .actions(fixedResponse("refused"))));
        assertEquals("ValidationError", refusal.awsErrorDetails().errorCode());
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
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
