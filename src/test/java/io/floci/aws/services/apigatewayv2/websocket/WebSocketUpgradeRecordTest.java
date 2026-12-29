package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.CallerIdentity;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Failure;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Result;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketAuthorizerService.AuthorizerResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What an upgrade puts on its connection's record, the one every later event of the connection is given: the caller
 * an IAM-authorized {@code $connect} verified and whether the connection needs one, and what a Lambda authorizer
 * returned and when it connected. The {@code $connect} check reads the upgrade's own connection, its TLS state
 * among it.
 */
class WebSocketUpgradeRecordTest extends WebSocketHandlerFixture {
    private static final CallerIdentity CALLER = new CallerIdentity("AKIAEXAMPLE", ACCOUNT,
            "arn:aws:iam::" + ACCOUNT + ":user/caller", "AIDAEXAMPLE");
    private static final String CREDENTIAL = "AKIAEXAMPLE/20261221/" + REGION + "/execute-api/aws4_request";

    /** Runs the upgrade and gives the record it registered with the manager. */
    private ConnectionInfo upgraded() {
        upgrade();
        ArgumentCaptor<ConnectionInfo> record = ArgumentCaptor.forClass(ConnectionInfo.class);
        verify(connections).register(anyString(), record.capture());
        return record.getValue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIamAuthorizedConnectIsCheckedWithTheUpgradesOwnTlsStateAndItsCallerKept(boolean overTls) {
        route("$connect").setAuthorizationType("AWS_IAM");
        verified(new Result(null, null, CALLER, CREDENTIAL));
        when(request.isSSL()).thenReturn(overTls);

        ConnectionInfo record = upgraded();

        ArgumentCaptor<RequestConnection> checked = ArgumentCaptor.forClass(RequestConnection.class);
        verify(resourcePolicy).webSocketRouteRefusal(eq("aws"), eq(REGION), eq(ACCOUNT), eq("api"), eq("prod"),
                eq("$connect"), eq("AWS4-HMAC-SHA256 Credential=" + CREDENTIAL), checked.capture());
        assertEquals(overTls, checked.getValue().secure());
        assertEquals("127.0.0.1", checked.getValue().sourceIp());
        assertSame(CALLER, record.callerIdentity());
        assertTrue(record.callerIdentityRequired());
        assertEquals("api", record.getApiId());
        assertEquals("prod", record.getStageName());
    }

    @Test
    void anIamAuthorizedConnectItsCallerMayNotMakeIsRefusedAndNothingIsRegistered() {
        route("$connect").setAuthorizationType("AWS_IAM");
        verified(new Result(null, null, CALLER, CREDENTIAL));
        when(resourcePolicy.webSocketRouteRefusal(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn("User: " + CALLER.userArn() + " is not authorized");

        upgrade();

        verify(response).setStatusCode(403);
        verify(request, never()).toWebSocket();
        verifyNoInteractions(connections);
    }

    /** "When you use IAM authorization, you must sign requests with SigV4": with IAM enforcement off as well. */
    @Test
    void anIamAuthorizedConnectNeedsAValidSignatureWithIamEnforcementOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        route("$connect").setAuthorizationType("AWS_IAM");
        verified(new Result(Failure.MISMATCH, "signature does not match", null));

        upgrade();

        verify(response).setStatusCode(403);
        verify(request, never()).toWebSocket();
        verifyNoInteractions(connections, resourcePolicy);
    }

    @Test
    void anUnsignedUpgradeOfARouteThatAsksForNoCallerNeedsNoneOnTheRecord() {
        ConnectionInfo record = upgraded();

        assertNull(record.callerIdentity());
        assertFalse(record.callerIdentityRequired());
        verifyNoInteractions(resourcePolicy);
    }

    @Test
    void whatTheAuthorizerReturnedIsKeptOnTheRecordTheUpgradeRegisters() {
        authorize(routeWithIntegration("$connect"));
        Map<String, String> returned = Map.of("principalId", "user", "tenant", "7");
        when(authorization(authorizer)).thenReturn(AuthorizerResult.allow(returned, null, 3));
        answering(200, null);

        ConnectionInfo record = upgraded();

        assertEquals(returned, record.getAuthorizer());
        ArgumentCaptor<ConnectionInfo> asked = ArgumentCaptor.forClass(ConnectionInfo.class);
        verify(authorizer).invokeAndEvaluate(asked.capture(), eq("auth"), anyMap(), anyMap(),
                any(RequestConnection.class), anyMap());
        assertSame(record, asked.getValue());
    }

    /** The clock is the one the handler is given, which tests set, and not the system's. */
    @ParameterizedTest
    @ValueSource(strings = {"2020-01-01T00:00:00Z", "2040-01-01T00:00:00Z"})
    void aConnectionIsStampedWithTheHandlersClock(String now) {
        clock = Clock.fixed(Instant.parse(now), ZoneOffset.UTC);
        handler = newHandler();

        assertEquals(clock.millis(), upgraded().getConnectedAt());
    }
}
