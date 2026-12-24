package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cognito.CognitoOidcClient;
import io.floci.aws.services.elbv2.model.Action;
import io.vertx.core.Context;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Answers;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** An authenticate action whose settings cannot be tied to a load balancer admits nobody. */
class ElbV2AuthenticationTest {

    private static final String LISTENER =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/lb/0123456789abcdef/0123456789abcdef";

    private static final String HOST = "lb.example.test";

    private final ElbV2Authentication authentication =
            new ElbV2Authentication(null, null, null, null, null, JacksonConfig.jsonMapper());

    @ParameterizedTest
    @CsvSource({"authenticate-cognito,authenticate", "authenticate-cognito,allow",
            "authenticate-oidc,authenticate", "authenticate-oidc,allow"})
    void aListenerWhoseLoadBalancerIsNotKnownAdmitsNobody(String type, String onUnauthenticated) {
        HttpServerResponse response = mock(HttpServerResponse.class);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(response.putHeader(any(String.class), any(String.class))).thenReturn(response);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.response()).thenReturn(response);

        authentication.admit(request, new ElbV2Authentication.ListenerRef(LISTENER, null, false), "rule",
                action(type, onUnauthenticated), () -> fail("The rule's own action ran"));

        verify(response).setStatusCode(500);
    }

    /** However many sign-ins are started after it, one that is open can still be completed. */
    @Test
    void theSignInsStartedAfterAnOpenOneDoNotEndIt() {
        Vertx vertx = mock(Vertx.class);
        when(vertx.getOrCreateContext()).thenReturn(mock(Context.class));
        ElbV2Authentication signIns = new ElbV2Authentication(vertx, null, null, null, mock(CognitoOidcClient.class),
                JacksonConfig.jsonMapper());
        ElbV2Authentication.ListenerRef listener = new ElbV2Authentication.ListenerRef(LISTENER,
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/lb/0123456789abcdef", false);
        Action action = action("authenticate-oidc", "authenticate");
        Map<String, String> sent = new HashMap<>();
        MultiMap cookies = MultiMap.caseInsensitiveMultiMap();
        HttpServerRequest request = redirected(sent, cookies);
        signIns.admit(request, listener, "rule", action, () -> fail("The rule's own action ran"));
        String state = ElbV2AuthenticateTestSupport.query(sent.get("Location")).get("state");
        String nonce = cookies.get("Set-Cookie").split(";")[0];

        for (int i = 0; i < 10_000; i++) {
            signIns.admit(request, listener, "rule", action, () -> fail("The rule's own action ran"));
        }
        HttpServerResponse answer = mock(HttpServerResponse.class, Answers.RETURNS_SELF);
        HttpServerRequest callback = mock(HttpServerRequest.class);
        when(callback.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap().add("Cookie", nonce));
        when(callback.getHeader("Host")).thenReturn(HOST);
        when(callback.getParam("state")).thenReturn(state);
        when(callback.getParam("code")).thenReturn("code");
        when(callback.response()).thenReturn(answer);
        signIns.completeSignIn(callback, listener, Map.of("rule", action));

        // The code is on its way to the provider, and the callback was not refused.
        verify(vertx).getOrCreateContext();
        verify(answer, never()).setStatusCode(anyInt());
    }

    /** A request whose answer leaves the headers of the last redirect in {@code sent} and its cookies in {@code cookies}. */
    private static HttpServerRequest redirected(Map<String, String> sent, MultiMap cookies) {
        HttpServerResponse response = mock(HttpServerResponse.class, withSettings().stubOnly());
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(response.headers()).thenReturn(cookies);
        when(response.putHeader(any(String.class), any(String.class))).thenAnswer(call -> {
            sent.put(call.getArgument(0), call.getArgument(1));
            return response;
        });
        HttpServerRequest request = mock(HttpServerRequest.class, withSettings().stubOnly());
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.getHeader("Host")).thenReturn(HOST);
        when(request.uri()).thenReturn("/app");
        when(request.response()).thenReturn(response);
        return request;
    }

    private static Action action(String type, String onUnauthenticated) {
        Action action = new Action();
        action.setType(type);
        action.setCognitoUserPoolArn("arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_Pool");
        action.setCognitoUserPoolClientId("client");
        action.setCognitoOnUnauthenticatedRequest(onUnauthenticated);
        action.setOidcClientId("client");
        action.setOidcIssuer("https://idp.example.test");
        action.setOidcAuthorizationEndpoint("https://idp.example.test/authorize");
        action.setOidcTokenEndpoint("https://idp.example.test/token");
        action.setOidcUserInfoEndpoint("https://idp.example.test/userinfo");
        action.setOidcOnUnauthenticatedRequest(onUnauthenticated);
        return action;
    }
}
