package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.elbv2.model.Action;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An authenticate action whose settings cannot be tied to a load balancer admits nobody. */
class ElbV2AuthenticationTest {

    private static final String LISTENER =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/lb/0123456789abcdef/0123456789abcdef";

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
