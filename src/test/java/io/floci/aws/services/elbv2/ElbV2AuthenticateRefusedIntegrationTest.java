package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RealElbV2DataPlaneProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A rule with an authenticate-oidc or authenticate-cognito action, or with an action of a type that is not carried
 * out, does not run its forward, redirect or fixed-response action for a request nobody checked. These listeners are
 * plain HTTP, for which a request with such an action is refused, so the rules get theirs as a rollback gives a rule
 * back what an earlier version stored: whatever a listener holds, the protected content is never served without a
 * check.
 */
@QuarkusTest
@TestProfile(RealElbV2DataPlaneProfile.class)
class ElbV2AuthenticateRefusedIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String PROTECTED_BODY = "protected-content";

    @Inject
    ElbV2Service service;

    private ElasticLoadBalancingV2Client elb;
    private String loadBalancerArn;
    private String listenerArn;
    private int listenerPort;

    @TestHTTPResource
    URI endpoint;

    @BeforeEach
    void createLoadBalancer() throws IOException {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1,
                endpoint);
        loadBalancerArn = AlbFixtures.createLoadBalancer("authn-" + UUID.randomUUID().toString().substring(0, 8));
        listenerPort = FreePorts.anyInterfacePort();
    }

    @AfterEach
    void removeOwnedResources() {
        AlbFixtures.deleteListener(listenerArn);
        AlbFixtures.deleteLoadBalancer(loadBalancerArn);
        elb.close();
    }

    @Test
    void aDefaultActionThatAuthenticatesWithOidcAnswers401InsteadOfItsFixedResponse() throws Exception {
        createListener(action("authenticate-oidc", 1), protectedAnswer(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aDefaultActionThatAuthenticatesWithCognitoAnswers401InsteadOfItsFixedResponse() throws Exception {
        createListener(action("authenticate-cognito", 1), protectedAnswer(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void anAuthenticatingRuleRefusesItsPathWhileTheOtherRulesStillAnswer() throws Exception {
        createListenerWithAPrivatePath(action("authenticate-oidc", 1), protectedAnswer(2));

        HttpResponse<String> open = get("/public/page");
        HttpResponse<String> refused = get("/private/page");

        assertAll(
                () -> assertEquals(200, open.statusCode()),
                () -> assertEquals("open-content", open.body()),
                () -> assertEquals(401, refused.statusCode()),
                () -> assertFalse(refused.body().contains(PROTECTED_BODY)));
    }

    @Test
    void aRuleWhoseAuthenticateActionComesAfterItsFixedResponseIsRefusedAsWell() throws Exception {
        createListener(protectedAnswer(1), action("authenticate-cognito", 2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aRuleThatValidatesTokensAnswers401InsteadOfItsFixedResponse() throws Exception {
        createListener(action("jwt-validation", 1), protectedAnswer(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aRuleWhoseTokenValidationComesAfterItsFixedResponseIsRefusedAsWell() throws Exception {
        createListener(protectedAnswer(1), action("jwt-validation", 2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aRuleWithAnActionOfAnUnknownTypeRefusesItsPathWhileTheOtherRulesStillAnswer() throws Exception {
        createListenerWithAPrivatePath(action("a-later-type", 1), protectedAnswer(2));

        HttpResponse<String> open = get("/public/page");
        HttpResponse<String> refused = get("/private/page");

        assertAll(
                () -> assertEquals(200, open.statusCode()),
                () -> assertEquals("open-content", open.body()),
                () -> assertEquals(401, refused.statusCode()),
                () -> assertFalse(refused.body().contains(PROTECTED_BODY)));
    }

    private static Action action(String type, int order) {
        Action action = new Action();
        action.setType(type);
        action.setOrder(order);
        return action;
    }

    private static Action protectedAnswer(int order) {
        Action answer = action("fixed-response", order);
        answer.setFixedResponseStatusCode("200");
        answer.setFixedResponseContentType("text/plain");
        answer.setFixedResponseMessageBody(PROTECTED_BODY);
        return answer;
    }

    /** A listener whose default rule holds {@code actions}. */
    private void createListener(Action... actions) {
        createOpenListener();
        String rule = elb.describeRules(r -> r.listenerArn(listenerArn)).rules().getFirst().ruleArn();
        give(rule, new RuleCondition[0], actions);
    }

    /** A listener that answers for itself but below {@code /private/}, for which a rule holds {@code actions}. */
    private void createListenerWithAPrivatePath(Action... actions) {
        createOpenListener();
        String rule = elb.createRule(r -> r.listenerArn(listenerArn).priority(10)
                .conditions(c -> c.field("path-pattern").values("/private/*"))
                .actions(a -> a.type(ActionTypeEnum.FIXED_RESPONSE).fixedResponseConfig(f -> f.statusCode("404"))))
                .rules().getFirst().ruleArn();
        RuleCondition path = new RuleCondition();
        path.setField("path-pattern");
        path.setPathPatternValues(List.of("/private/*"));
        give(rule, new RuleCondition[] {path}, actions);
    }

    private void createOpenListener() {
        listenerArn = elb.createListener(r -> r.loadBalancerArn(loadBalancerArn).protocol("HTTP").port(listenerPort)
                .defaultActions(a -> a.type(ActionTypeEnum.FIXED_RESPONSE).fixedResponseConfig(
                        f -> f.statusCode("200").contentType("text/plain").messageBody("open-content"))))
                .listeners().getFirst().listenerArn();
        AlbFixtures.awaitListenerSocket(listenerPort);
    }

    private void give(String ruleArn, RuleCondition[] conditions, Action... actions) {
        Rule stored = new Rule();
        stored.setConditions(List.of(conditions));
        stored.setActions(List.of(actions));
        RequestScopes.runAs(ACCOUNT, "us-east-1", () -> service.restoreRuleSettings("us-east-1", ruleArn, stored));
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            URI uri = URI.create("http://127.0.0.1:" + listenerPort + path);
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
