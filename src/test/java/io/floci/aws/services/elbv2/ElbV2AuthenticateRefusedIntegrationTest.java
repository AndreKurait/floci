package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RealElbV2DataPlaneProfile;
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
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AuthenticateCognitoActionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AuthenticateOidcActionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.FixedResponseActionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.JwtValidationActionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleCondition;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A rule with an authenticate-oidc or authenticate-cognito action, or with an action of a type that is not carried
 * out, does not run its forward, redirect or fixed-response action for a request nobody checked. These listeners are
 * plain HTTP, where AWS would refuse the action: whatever a listener holds, the protected content is never served
 * without a check.
 */
@QuarkusTest
@TestProfile(RealElbV2DataPlaneProfile.class)
class ElbV2AuthenticateRefusedIntegrationTest {

    private static final String PROTECTED_BODY = "protected-content";

    private ElasticLoadBalancingV2Client elb;
    private String loadBalancerArn;
    private String listenerArn;
    private int listenerPort;

    @TestHTTPResource
    URI endpoint;

    @BeforeEach
    void createLoadBalancer() throws IOException {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1,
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
        createListener(oidcAction(1), protectedAnswer(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aDefaultActionThatAuthenticatesWithCognitoAnswers401InsteadOfItsFixedResponse() throws Exception {
        createListener(cognitoAction(1), protectedAnswer(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void anAuthenticatingRuleRefusesItsPathWhileTheOtherRulesStillAnswer() throws Exception {
        String listener = createListener(openAnswer());
        elb.createRule(r -> r.listenerArn(listener).priority(10)
                .conditions(RuleCondition.builder().field("path-pattern").values("/private/*").build())
                .actions(oidcAction(1), protectedAnswer(2)));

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
        createListener(protectedAnswer(1), cognitoAction(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aRuleThatValidatesTokensAnswers401InsteadOfItsFixedResponse() throws Exception {
        createListener(jwtValidationAction(1), protectedAnswer(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aRuleWhoseTokenValidationComesAfterItsFixedResponseIsRefusedAsWell() throws Exception {
        createListener(protectedAnswer(1), jwtValidationAction(2));

        HttpResponse<String> response = get("/anything");

        assertEquals(401, response.statusCode());
        assertFalse(response.body().contains(PROTECTED_BODY));
    }

    @Test
    void aRuleWithAnActionOfAnUnknownTypeRefusesItsPathWhileTheOtherRulesStillAnswer() throws Exception {
        String listener = createListener(openAnswer());
        elb.createRule(r -> r.listenerArn(listener).priority(10)
                .conditions(RuleCondition.builder().field("path-pattern").values("/private/*").build())
                .actions(Action.builder().type("a-later-type").order(1).build(), protectedAnswer(2)));

        HttpResponse<String> open = get("/public/page");
        HttpResponse<String> refused = get("/private/page");

        assertAll(
                () -> assertEquals(200, open.statusCode()),
                () -> assertEquals("open-content", open.body()),
                () -> assertEquals(401, refused.statusCode()),
                () -> assertFalse(refused.body().contains(PROTECTED_BODY)));
    }

    private static Action openAnswer() {
        return Action.builder().type(ActionTypeEnum.FIXED_RESPONSE).order(1)
                .fixedResponseConfig(FixedResponseActionConfig.builder().statusCode("200")
                        .contentType("text/plain").messageBody("open-content").build())
                .build();
    }

    private static Action protectedAnswer(int order) {
        return Action.builder().type(ActionTypeEnum.FIXED_RESPONSE).order(order)
                .fixedResponseConfig(FixedResponseActionConfig.builder().statusCode("200")
                        .contentType("text/plain").messageBody(PROTECTED_BODY).build())
                .build();
    }

    private static Action jwtValidationAction(int order) {
        return Action.builder().type(ActionTypeEnum.JWT_VALIDATION).order(order)
                .jwtValidationConfig(JwtValidationActionConfig.builder()
                        .issuer("https://idp.example.test")
                        .jwksEndpoint("https://idp.example.test/jwks").build())
                .build();
    }

    private static Action oidcAction(int order) {
        return Action.builder().type(ActionTypeEnum.AUTHENTICATE_OIDC).order(order)
                .authenticateOidcConfig(AuthenticateOidcActionConfig.builder()
                        .issuer("https://idp.example.test")
                        .authorizationEndpoint("https://idp.example.test/authorize")
                        .tokenEndpoint("https://idp.example.test/token")
                        .userInfoEndpoint("https://idp.example.test/userinfo")
                        .clientId("client-one").clientSecret("secret-one").build())
                .build();
    }

    private static Action cognitoAction(int order) {
        return Action.builder().type(ActionTypeEnum.AUTHENTICATE_COGNITO).order(order)
                .authenticateCognitoConfig(AuthenticateCognitoActionConfig.builder()
                        .userPoolArn("arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_NoSuchPool")
                        .userPoolClientId("client-one").userPoolDomain("login-domain").build())
                .build();
    }

    private String createListener(Action... defaultActions) {
        listenerArn = elb.createListener(r -> r.loadBalancerArn(loadBalancerArn).protocol("HTTP")
                        .port(listenerPort).defaultActions(defaultActions))
                .listeners().getFirst().listenerArn();
        AlbFixtures.awaitListenerSocket(listenerPort);
        return listenerArn;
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
