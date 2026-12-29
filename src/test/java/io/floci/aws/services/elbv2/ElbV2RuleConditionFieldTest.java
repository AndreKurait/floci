package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.mock;

/** A rule takes conditions only on the fields that Elastic Load Balancing has, and with the values it takes. */
class ElbV2RuleConditionFieldTest {

    private static final String REGION = "us-west-2";

    private final Action fixedResponse = new Action();
    private ElbV2Service service;
    private String listenerArn;
    private Rule rule;

    @BeforeEach
    void setUp() {
        service = ElbV2ServiceTest.serviceWithStorage(ElbV2ServiceTest.sharedStorageFactory(),
                mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        String loadBalancerArn = service.createLoadBalancer(REGION, "conditions", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), List.of("sg-a"), Map.of()).getLoadBalancerArn();
        fixedResponse.setType("fixed-response");
        fixedResponse.setFixedResponseStatusCode("200");
        listenerArn = service.createListener(REGION, loadBalancerArn, "HTTP", 80, null, List.of(),
                List.of(fixedResponse), List.of(), Map.of()).getListenerArn();
        rule = service.createRule(REGION, listenerArn, List.of(on("path-pattern")), 10, List.of(fixedResponse),
                Map.of());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "header"})
    void aConditionOnNoFieldOfElasticLoadBalancingIsRefused(String field) {
        String message = "header".equals(field) ? "Condition field 'header' must be one of "
                + "'http-header,http-request-method,host-header,query-string,path-pattern,source-ip'"
                : "A condition field must be specified";
        List<RuleCondition> conditions = List.of(on("path-pattern"), on(field));

        AwsException created = assertThrows(AwsException.class, () -> service.createRule(REGION, listenerArn,
                conditions, 20, List.of(fixedResponse), Map.of()));
        AwsException modified = assertThrows(AwsException.class, () -> service.modifyRule(REGION, rule.getRuleArn(),
                conditions, null));

        assertEquals("ValidationError", created.getErrorCode());
        assertEquals("ValidationError", modified.getErrorCode());
        assertEquals(message, created.getMessage());
        assertEquals(message, modified.getMessage());
        assertEquals(2, service.describeRules(REGION, listenerArn, null).size());
        assertEquals(List.of("path-pattern"), service.describeRules(REGION, null, List.of(rule.getRuleArn()))
                .getFirst().getConditions().stream().map(RuleCondition::getField).toList());
    }

    // Catches: a field refused, or its values not read, for the case of its name, in which AWS takes any.
    @Test
    void aFieldIsTakenInAnyCase() {
        MultivaluedMap<String, String> params = request();
        params.putSingle("Conditions.member.1.Field", "Path-Pattern");
        params.putSingle("Conditions.member.1.PathPatternConfig.Values.member.1", "/b/*");

        assertEquals(200, new ElbV2QueryHandler(service).handle("CreateRule", params, REGION).getStatus());

        RuleCondition condition = service.describeRules(REGION, listenerArn, null).stream()
                .filter(created -> "20".equals(created.getPriority())).findFirst().orElseThrow()
                .getConditions().getFirst();
        assertEquals("path-pattern", condition.getField());
        assertEquals(List.of("/b/*"), condition.getPathPatternValues());
    }

    // Catches: a request's conditions read only up to the first one without a field, and the rest dropped.
    @Test
    void aRequestWithAConditionWithoutAFieldIsRefused() {
        MultivaluedMap<String, String> params = request();
        params.putSingle("Conditions.member.1.Field", "path-pattern");
        params.putSingle("Conditions.member.1.Values.member.1", "/a/*");
        params.putSingle("Conditions.member.2.SourceIpConfig.Values.member.1", "10.0.0.0/8");

        assertRefused(params, "A condition field must be specified");
    }

    // Catches: a rule that never applies, or applies to other requests than its author meant, for a value AWS refuses.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            source-ip|SourceIpConfig.Values.member.1|10.0.0.1|\
            The specified value '10.0.0.1' is not a valid CIDR block
            source-ip|SourceIpConfig.Values.member.1|10.0.*.0/24|\
            The specified value '10.0.*.0/24' is not a valid CIDR block
            source-ip|SourceIpConfig.Values.member.1|not-an-ip|\
            The specified value 'not-an-ip' is not a valid CIDR block
            source-ip|SourceIpConfig.Values.member.1|255.255.255.255/32|\
            The specified value '255.255.255.255/32' is not a valid CIDR block
            source-ip|Values.member.1|192.168.0.0/16|\
            'Values' is not supported for a condition of type 'source-ip'
            host-header|HostHeaderConfig.Values.member.1|localhost|\
            Condition value 'localhost' contains a character that is not valid
            host-header|Values.member.1|a_b.example.com|\
            Condition value 'a_b.example.com' contains a character that is not valid
            http-request-method|HttpRequestMethodConfig.Values.member.1|get|\
            Condition value 'get' contains a character that is not valid
            http-request-method|HttpRequestMethodConfig.Values.member.1|G*|\
            Condition value 'G*' contains a character that is not valid
            http-header|HttpHeaderConfig.HttpHeaderName|Host|\
            You cannot specify 'host' as an HTTP header name
            """)
    void aValueThatAwsRefusesIsRefused(String field, String parameter, String value, String message) {
        assertRefused(request(field, parameter, value), message);
    }

    @ParameterizedTest
    @CsvSource({"source-ip,SourceIpConfig.Values.member.1,203.0.113.0/24",
            "source-ip,SourceIpConfig.Values.member.1,2001:db8::/32",
            "host-header,HostHeaderConfig.Values.member.1,example.123",
            "host-header,Values.member.1,*.example.com",
            "http-request-method,HttpRequestMethodConfig.Values.member.1,PURGE",
            "http-header,HttpHeaderConfig.HttpHeaderName,X-*"})
    void aValueThatAwsTakesIsTaken(String field, String parameter, String value) {
        assertTaken(request(field, parameter, value));
    }

    @ParameterizedTest
    @CsvSource({"path-pattern,PathPatternConfig.Values.member.1,128", "path-pattern,Values.member.1,128",
            "host-header,HostHeaderConfig.Values.member.1,128", "http-header,HttpHeaderConfig.HttpHeaderName,40",
            "http-header,HttpHeaderConfig.Values.member.1,128",
            "http-request-method,HttpRequestMethodConfig.Values.member.1,40",
            "query-string,QueryStringConfig.Values.member.1.Key,128",
            "query-string,QueryStringConfig.Values.member.1.Value,128"})
    void aValueHasALongestLength(String field, String parameter, int longest) {
        String value = ("host-header".equals(field) ? "A." : "AA") + "A".repeat(longest - 2);

        assertRefused(request(field, parameter, value + "A"),
                "Condition value for '" + field + "' cannot contain more than " + longest + " characters");
        assertTaken(request(field, parameter, value));
    }

    // Catches: a rule without conditions, which takes every request, made for a request that had lost them.
    @Test
    void aRuleHasConditions() {
        String message = "1 validation error detected: Value null at 'conditions' failed to satisfy constraint: "
                + "Member must not be null";

        assertRefusal("ValidationError", message, () -> service.createRule(REGION, listenerArn, List.of(), 20,
                List.of(fixedResponse), Map.of()));
        assertRefusal("ValidationError", message, () -> service.modifyRule(REGION, rule.getRuleArn(), List.of(), null));

        assertEquals(2, service.describeRules(REGION, listenerArn, null).size());
        assertEquals(1, rule.getConditions().size());
    }

    static Stream<Arguments> conditionsOverALimit() {
        String values = "A rule can only have '5' condition values and regex values";
        return Stream.of(
                arguments(values, List.of(on("path-pattern", "/0", "/1", "/2", "/3", "/4", "/5"))),
                arguments(values, List.of(on("host-header", "a.example.com", "b.example.com", "c.example.com"),
                        on("path-pattern", "/x", "/y", "/z"))),
                arguments("You can specify up to 5 conditions", Collections.nCopies(6, on("path-pattern", "/a", "/b"))),
                arguments("A rule can only have one 'path-pattern' condition",
                        List.of(on("path-pattern", "/a"), on("path-pattern", "/b"))),
                arguments("A rule can only have one 'host-header' condition",
                        List.of(on("host-header", "a.example.com"), on("host-header", "b.example.com"))),
                arguments("A rule can only have '6' condition wildcards",
                        List.of(on("path-pattern", "/w0*w1*w2*w3*w4*w5*"), on("host-header", "?.example.com"))));
    }

    @ParameterizedTest
    @MethodSource("conditionsOverALimit")
    void conditionsHaveTheirLimitsTogether(String message, List<RuleCondition> conditions) {
        assertRefusal("ValidationError", message, () -> service.createRule(REGION, listenerArn, conditions, 20,
                List.of(fixedResponse), Map.of()));
        assertRefusal("ValidationError", message,
                () -> service.modifyRule(REGION, rule.getRuleArn(), conditions, null));
        assertEquals(2, service.describeRules(REGION, listenerArn, null).size());
    }

    @Test
    void conditionsAtTheirLimitsAreTaken() {
        List<List<RuleCondition>> taken = List.of(List.of(on("path-pattern", "/0", "/1", "/2", "/3", "/4")),
                List.of(on("path-pattern", "/w0*w1*w2*w3*w4*w5*")),
                List.of(header("a"), header("b"), header("c"), on("path-pattern", "/a"), on("host-header", "a.b")));
        for (int i = 0; i < taken.size(); i++) {
            service.createRule(REGION, listenerArn, taken.get(i), 20 + i, List.of(fixedResponse), Map.of());
        }
        assertEquals(5, service.describeRules(REGION, listenerArn, null).size());
    }

    @Test
    void theDefaultRuleStaysAsItsListenerHasIt() {
        String defaultRule = service.describeRules(REGION, listenerArn, null).stream().filter(Rule::isDefault)
                .findFirst().orElseThrow().getRuleArn();
        String code = "OperationNotPermitted";

        assertRefusal(code, "Default rule '" + defaultRule + "' cannot be modified",
                () -> service.modifyRule(REGION, defaultRule, null, List.of(fixedResponse)));
        assertRefusal(code, "Default rule '" + defaultRule + "' cannot be modified",
                () -> service.modifyRule(REGION, defaultRule, List.of(on("path-pattern", "/a")), null));
        assertRefusal(code, "The priority of a default rule cannot be changed",
                () -> service.setRulePriorities(REGION, Map.of(defaultRule, 5)));
        assertRefusal(code, "Default rule '" + defaultRule + "' cannot be deleted",
                () -> service.deleteRule(REGION, defaultRule));

        Rule after = service.describeRules(REGION, null, List.of(defaultRule)).getFirst();
        assertEquals(List.of(), after.getConditions());
        assertEquals("default", after.getPriority());
    }

    @ParameterizedTest
    @CsvSource({"0, greater than or equal to 1", "50001, less than or equal to 50000"})
    void aPriorityHasItsRange(int priority, String bound) {
        String message = "1 validation error detected: Value '" + priority
                + "' at '%s' failed to satisfy constraint: Member must have value " + bound;

        assertRefusal("ValidationError", message.formatted("priority"), () -> service.createRule(REGION, listenerArn,
                List.of(on("path-pattern", "/a")), priority, List.of(fixedResponse), Map.of()));
        assertRefusal("ValidationError", message.formatted("rulePriorities.1.member.priority"),
                () -> service.setRulePriorities(REGION, Map.of(rule.getRuleArn(), priority)));
    }

    @Test
    void aPriorityIsOneRules() {
        Rule other = service.createRule(REGION, listenerArn, List.of(on("path-pattern", "/b")), 20,
                List.of(fixedResponse), Map.of());

        assertRefusal("PriorityInUse", "Priority '10' is currently in use",
                () -> service.createRule(REGION, listenerArn, List.of(on("path-pattern", "/c")), 10,
                        List.of(fixedResponse), Map.of()));
        // The text AWS answers this operation with.
        assertRefusal("PriorityInUse", "One or more priorities not found",
                () -> service.setRulePriorities(REGION, Map.of(other.getRuleArn(), 10)));
        assertRefusal("ValidationError", "Priority '30' was provided multiple times",
                () -> service.setRulePriorities(REGION, Map.of(other.getRuleArn(), 30, rule.getRuleArn(), 30)));
        assertRefusal("RuleNotFound", "One or more rules not found",
                () -> service.setRulePriorities(REGION, Map.of(rule.getRuleArn() + "0", 40)));
    }

    private static void assertRefusal(String code, String message, Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals(message, refused.getMessage());
        assertEquals(code, refused.getErrorCode());
    }

    private void assertRefused(MultivaluedMap<String, String> params, String message) {
        for (String action : List.of("CreateRule", "ModifyRule")) {
            Response response = new ElbV2QueryHandler(service).handle(action, params, REGION);

            assertEquals(400, response.getStatus(), action);
            String xml = response.getEntity().toString();
            assertEquals("ValidationError", XmlParser.extractFirst(xml, "Code", null), action);
            assertEquals(message, XmlParser.extractFirst(xml, "Message", null), action);
        }
        assertEquals(2, service.describeRules(REGION, listenerArn, null).size());
    }

    private void assertTaken(MultivaluedMap<String, String> params) {
        for (String action : List.of("CreateRule", "ModifyRule")) {
            assertEquals(200, new ElbV2QueryHandler(service).handle(action, params, REGION).getStatus(), action);
        }
    }

    /** A CreateRule or ModifyRule with one condition on {@code field}. */
    private MultivaluedMap<String, String> request(String field, String parameter, String value) {
        MultivaluedMap<String, String> params = request();
        params.putSingle("Conditions.member.1.Field", field);
        params.putSingle("Conditions.member.1." + parameter, value);
        return params;
    }

    /** A CreateRule or ModifyRule without its conditions. */
    private MultivaluedMap<String, String> request() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("ListenerArn", listenerArn);
        params.putSingle("RuleArn", rule.getRuleArn());
        params.putSingle("Priority", "20");
        params.putSingle("Actions.member.1.Type", "fixed-response");
        params.putSingle("Actions.member.1.FixedResponseConfig.StatusCode", "200");
        return params;
    }

    private static RuleCondition header(String value) {
        RuleCondition condition = new RuleCondition();
        condition.setField("http-header");
        condition.setHttpHeaderName("X-Team");
        condition.setHttpHeaderValues(List.of(value));
        return condition;
    }

    /** A condition whose values are given beside its field, as {@code Values}. */
    private static RuleCondition on(String field, String... values) {
        RuleCondition condition = new RuleCondition();
        condition.setField(field);
        condition.setValues(List.of(values));
        return condition;
    }

    private static RuleCondition on(String field) {
        RuleCondition condition = new RuleCondition();
        condition.setField(field);
        condition.setValues(List.of("/a/*"));
        condition.setPathPatternValues(List.of("/a/*"));
        return condition;
    }
}
