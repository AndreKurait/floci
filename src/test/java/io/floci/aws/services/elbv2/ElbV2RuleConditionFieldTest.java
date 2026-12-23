package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** A rule takes conditions only on the fields that Elastic Load Balancing has: any other one restricts nothing. */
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

        for (String action : List.of("CreateRule", "ModifyRule")) {
            Response response = new ElbV2QueryHandler(service).handle(action, params, REGION);

            assertEquals(400, response.getStatus(), action);
            assertTrue(response.getEntity().toString().contains("<Code>ValidationError</Code>"), action);
        }
        assertEquals(2, service.describeRules(REGION, listenerArn, null).size());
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

    private static RuleCondition on(String field) {
        RuleCondition condition = new RuleCondition();
        condition.setField(field);
        condition.setValues(List.of("/a/*"));
        condition.setPathPatternValues(List.of("/a/*"));
        return condition;
    }
}
