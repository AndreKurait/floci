package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * An HTTP API route under {@code AWS_IAM} is decided once, by {@link ExecuteApiResourcePolicy#routeRefusal}: the
 * verified caller's credential, {@code execute-api:Invoke} on the route's ARN in the API owner's account and Region
 * (the {@code $default} route named by its key), and the transport facts the entry point observed, with no resource
 * policy read. A refusal is a 403 before the backend. The legacy {@code test} key, which that check leaves unchecked,
 * acts as its account's root, whose service control policies still apply.
 */
class HttpRouteIamTest extends HttpExecuteFixture {

    private static final String INVOKE = "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/GET/items";
    private static final String DENY_ALL = "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"execute-api:Invoke\","
            + "\"Resource\":\"" + INVOKE + "\"}}";
    private static final String ROOT = "arn:aws:iam::" + OWNER + ":root";
    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=" + KEY
            + "/20261221/us-east-1/execute-api/aws4_request";

    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);

    @BeforeEach
    void askForTheCaller() {
        route.setAuthorizationType("AWS_IAM");
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        policies = new ExecuteApiResourcePolicy(enforcement, mock(ApiGatewayService.class), callers);
    }

    private void refuse() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.of(new CallerRefusal(USER,
                        "because no identity-based policy allows the execute-api:Invoke action", "refused")));
    }

    private void allow() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @Test
    void theDecisionsRefusalStopsBackend() {
        refuse();
        try (Response response = call()) {
            assertEquals(403, response.getStatus());
            assertEquals("{\"message\":\"Forbidden\"}", String.valueOf(response.getEntity()));
        }
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void theRouteIsDecidedOnceInTheApiOwnersAccountAndRegionWithoutAResourcePolicy() {
        allow();
        assertEquals(200, invoke());
        verify(enforcement, times(1)).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED),
                eq("execute-api:Invoke"), eq(INVOKE), anyMap());
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void exactGrantIsRecheckedAfterRevocation() {
        allow();
        assertEquals(200, invoke());
        refuse();
        assertEquals(403, invoke());
        verify(lambda).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void disabledIamStillRequiresValidSignatureButNoPolicy() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        refuse();
        assertEquals(200, invoke());
        signatureFails(ExecuteApiSigV4Authorizer.Failure.MISMATCH);
        assertEquals(403, invoke());
    }

    @Test
    void noneRouteRetainsExistingAuthorization() {
        route.setAuthorizationType("NONE");
        refuse();
        assertEquals(200, invoke());
        verifyNoInteractions(signature);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiedLocalRootStillHonorsScp(boolean deny) {
        signedBy("test", ROOT);
        if (deny) {
            when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(DENY_ALL)));
        }
        assertEquals(deny ? 403 : 200, invoke());
        verify(enforcement, never()).signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(),
                anyMap());
    }

    @Test
    void defaultRouteUsesDefaultResourceInsteadOfConcreteMethodPath() {
        allow();
        route.setRouteKey("$default");
        assertEquals(200, invoke());
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:Invoke"),
                eq("arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/$default"), anyMap());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void transportConditionsReachTheDecision(boolean secure) {
        allow();
        when(uri.getRequestUri()).thenReturn(URI.create((secure ? "https" : "http")
                + "://localhost/execute-api/api/prod/items"));
        assertEquals(200, invoke());
        ArgumentCaptor<Map<String, List<String>>> conditions = ArgumentCaptor.forClass(Map.class);
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:Invoke"),
                eq(INVOKE), conditions.capture());
        assertEquals(List.of("127.0.0.1"), conditions.getValue().get("aws:SourceIp"));
        assertEquals(List.of(Boolean.toString(secure)), conditions.getValue().get("aws:SecureTransport"));
    }
}
