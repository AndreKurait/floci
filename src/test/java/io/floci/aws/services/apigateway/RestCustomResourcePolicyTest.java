package io.floci.aws.services.apigateway;

import io.floci.aws.services.lambda.model.InvokeResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestCustomResourcePolicyTest extends RestExecuteFixture {

    @BeforeEach
    void askACustomAuthorizer() {
        tokenAuthorizer("arn:aws:lambda:us-east-1:" + OWNER + ":function:auth", "300");
        authorizerPolicy("Allow", INVOKE);
    }

    @Test
    void absentSignedPrincipalFlagDenyStopsAuthorizerBeforeMissingIdentity() {
        sendToken(null);
        policy(document("Deny", "*", INVOKE,
                ",\"Condition\":{\"Null\":{\"aws:PrincipalIsAWSService\":\"true\"}}"));
        assertEquals(403, invoke());
        verifyNoInteractions(lambda);
    }

    @Test
    void absentSignedPrincipalFlagGrantStillRequiresCustomIdentity() {
        authorizerPolicy("Allow", INVOKE + "other");
        policy(document("Allow", "*", INVOKE,
                ",\"Condition\":{\"Null\":{\"aws:PrincipalIsAWSService\":\"true\"}}"));
        assertEquals(200, invoke());
        sendToken(null);
        assertEquals(401, invoke());
    }

    @ParameterizedTest
    @CsvSource({"Allow,Allow,200", "Allow,Neutral,200", "Allow,Deny,403",
            "Neutral,Allow,200", "Neutral,Neutral,403", "Neutral,Deny,403",
            "Deny,Allow,403", "Deny,Neutral,403", "Deny,Deny,403"})
    void combinesBothPoliciesWithExplicitDenyPrecedence(String authorizer, String resource, int expected) {
        authorizerPolicy("Neutral".equals(authorizer) ? "Allow" : authorizer,
                "Neutral".equals(authorizer) ? INVOKE + "other" : INVOKE);
        policy(document("Neutral".equals(resource) ? "Allow" : resource, "*",
                "Neutral".equals(resource) ? INVOKE + "other" : INVOKE, ""));
        assertEquals(expected, invoke());
        if ("Deny".equals(resource)) {
            verifyNoInteractions(lambda);
        }
    }

    @Test
    void explicitDenyPrecedesMissingIdentityAndBackendConfiguration() {
        sendToken(null);
        method.setMethodIntegration(null);
        method.setApiKeyRequired(true);
        policy(document("Deny", "*", INVOKE, ""));
        assertEquals(403, invoke());
        verifyNoInteractions(lambda);
    }

    @Test
    void conditionalDenyUsesTransportAddressNotForwardedHeader() {
        when(headers.getHeaderString("X-Forwarded-For")).thenReturn("192.0.2.1");
        policy(document("Deny", "*", INVOKE,
                ",\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"127.0.0.0/8\"}}"));
        assertEquals(403, invoke());
        verifyNoInteractions(lambda);
    }

    @Test
    void resourcePolicyRevocationIsCheckedEvenOnCacheHit() {
        authorizerPolicy("Allow", INVOKE + "other");
        policy(document("Allow", "*", INVOKE, ""));
        assertEquals(200, invoke());
        policy(document("Deny", "*", INVOKE, ""));
        assertEquals(403, invoke());
        policy(document("Allow", "*", INVOKE + "other", ""));
        assertEquals(403, invoke());
        policy(document("Allow", "*", INVOKE, ""));
        assertEquals(200, invoke());
        verify(lambda, times(1)).invokeTarget(eq("us-east-1"), contains(":function:auth"), any(byte[].class), any());
        authorizers.flush(new StageScope(OWNER, "us-east-1", "api", "prod"));
        authorizerPolicy("Deny", INVOKE);
        assertEquals(403, invoke());
        verify(lambda, times(2)).invokeTarget(eq("us-east-1"), contains(":function:auth"), any(byte[].class), any());
    }

    @Test
    void changedPolicyDuringAuthorizerInvocationIsReevaluated() {
        when(lambda.invokeTarget(eq("us-east-1"), contains(":function:auth"), any(byte[].class), any()))
                .thenAnswer(invocation -> {
                    policy(document("Deny", "*", INVOKE, ""));
                    return decision("Allow", INVOKE);
                });
        assertEquals(403, invoke());
        verify(lambda, never()).invokeTarget(anyString(), eq("backend:live"), any(byte[].class), any());
    }

    @Test
    void arbitraryPrincipalIdDoesNotAcquireIamIdentity() {
        authorizerPolicy("Allow", INVOKE + "other");
        policy(document("Allow", "{\"AWS\":\"" + USER + "\"}", INVOKE, ""));
        assertEquals(403, invoke());
        verifyNoInteractions(iam, signature, scps);
    }

    @Test
    void missingIdentityStillFailsWhenResourcePolicyAllows() {
        policy(document("Allow", "*", INVOKE, ""));
        sendToken(null);
        assertEquals(401, invoke());
        verifyNoInteractions(lambda);
    }

    @Test
    void noPolicyAndDisabledIamRetainAuthorizerEvaluation() {
        assertEquals(200, invoke());
        policy(document("Deny", "*", INVOKE, ""));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(200, invoke());
    }

    private void authorizerPolicy(String effect, String resource) {
        when(lambda.invokeTarget(eq("us-east-1"), contains(":function:auth"), any(byte[].class), any()))
                .thenReturn(decision(effect, resource));
    }

    private static InvokeResult decision(String effect, String resource) {
        return result("{\"principalId\":\"" + USER + "\",\"policyDocument\":{\"Statement\":{\"Effect\":\""
                + effect + "\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + resource + "\"}}}");
    }
}
