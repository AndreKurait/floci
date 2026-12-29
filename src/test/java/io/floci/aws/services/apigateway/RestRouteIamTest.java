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
 * A REST API method under {@code AWS_IAM} is decided once, by {@link ExecuteApiResourcePolicy}: the verified caller's
 * credential, {@code execute-api:Invoke} on the method's ARN, and the transport facts the entry point observed. A
 * refusal stops the call before the backend. The legacy {@code test} key, which that check leaves unchecked, acts as its
 * account's root, so an explicit deny in the API's resource policy still refuses it.
 */
class RestRouteIamTest extends RestExecuteFixture {

    private static final String ROOT = "arn:aws:iam::" + OWNER + ":root";
    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=" + KEY
            + "/20261221/us-east-1/execute-api/aws4_request";

    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);

    @BeforeEach
    void askForTheCaller() {
        method.setAuthorizationType("AWS_IAM");
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        policies = new ExecuteApiResourcePolicy(enforcement, gateway, callers);
    }

    private void refuse(String reason) {
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.of(new CallerRefusal(USER, reason, "refused")));
    }

    private void allow() {
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @Test
    void theDecisionsRefusalStopsBackend() {
        refuse("because no identity-based policy allows the execute-api:Invoke action");
        assertEquals(403, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void theCallerIsDecidedOnceOnTheMethodArnForInvokeWithItsVerifiedCredential() {
        allow();
        assertEquals(200, invoke());
        verify(enforcement, times(1)).signedCallerRefusal(eq(VERIFIED), eq("execute-api:Invoke"), eq(INVOKE), anyMap());
    }

    @Test
    void grantRevocationIsCheckedOnEveryRequest() {
        allow();
        assertEquals(200, invoke());
        refuse("because no identity-based policy allows the execute-api:Invoke action");
        assertEquals(403, invoke());
        verify(lambda).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void anExplicitDenyIsAnsweredAsApiGatewayWordsIt() {
        refuse("with an explicit deny in a resource-based policy");
        try (Response response = call()) {
            assertEquals(403, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("with an explicit deny in a resource-based policy"));
        }
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void disabledIamKeepsSignatureRequirement() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        refuse("unused with enforcement off");
        assertEquals(200, invoke());
        signatureFails(ExecuteApiSigV4Authorizer.Failure.MISMATCH);
        assertEquals(403, invoke());
    }

    @Test
    void noneRoutePreservesExistingBehavior() {
        method.setAuthorizationType("NONE");
        assertEquals(200, invoke());
        verifyNoInteractions(signature);
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void transportConditionsReachTheDecision(boolean secure) {
        allow();
        when(uri.getRequestUri()).thenReturn(URI.create((secure ? "https" : "http")
                + "://localhost/execute-api/api/prod/"));
        assertEquals(200, invoke());
        ArgumentCaptor<Map<String, List<String>>> conditions = ArgumentCaptor.forClass(Map.class);
        verify(enforcement).signedCallerRefusal(eq(VERIFIED), eq("execute-api:Invoke"), eq(INVOKE),
                conditions.capture());
        assertEquals(List.of("127.0.0.1"), conditions.getValue().get("aws:SourceIp"));
        assertEquals(List.of(Boolean.toString(secure)), conditions.getValue().get("aws:SecureTransport"));
    }

    /**
     * The legacy key, which the filter lets act unchecked, acts as its account's root, so the API's resource policy
     * still binds it: Floci refused it under an explicit deny before these checks came from the generated tables.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theLegacyKeyStillMeetsAnExplicitDenyInTheResourcePolicy(boolean deny) {
        signedBy("test", ROOT);
        policy(document(deny ? "Deny" : "Allow", "*", INVOKE, ""));
        try (Response response = call()) {
            assertEquals(deny ? 403 : 200, response.getStatus());
            if (deny) {
                assertTrue(String.valueOf(response.getEntity()).contains("User: " + ROOT
                        + " is not authorized to perform: execute-api:Invoke"));
            }
        }
        if (deny) {
            verifyNoInteractions(lambda, direct);
        }
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    /** As the API's resource policy, the account's service control policies still bind the legacy key. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theLegacyKeyStillMeetsAServiceControlPolicyDeny(boolean deny) {
        signedBy("test", ROOT);
        if (deny) {
            when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of("{\"Statement\":{\"Effect\":\"Deny\","
                    + "\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + INVOKE + "\"}}")));
        }
        assertEquals(deny ? 403 : 200, invoke());
    }
}
