package io.floci.aws.services.apigateway;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestPublicResourcePolicyTest extends RestExecuteFixture {

    @BeforeEach
    void acceptTheUserPoolsToken() {
        when(cognito.authorize(anyString(), anyString(), any(), any())).thenReturn(
                new CognitoUserPoolAuthorizer.Result(null, "subject", Map.of()));
    }

    @Test
    void boolIfExistsStillMatchesAnAbsentSignedPrincipalFlag() {
        policy(document("Allow", "*", INVOKE,
                ",\"Condition\":{\"BoolIfExists\":{\"aws:PrincipalIsAWSService\":\"false\"}}"));
        assertEquals(200, invoke());
        policy(document("Deny", "*", INVOKE,
                ",\"Condition\":{\"BoolIfExists\":{\"aws:PrincipalIsAWSService\":\"false\"}}"));
        assertEquals(403, invoke());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "COGNITO_USER_POOLS"})
    void nonIamCallerHasNoSignedPrincipalServiceFlag(String auth) {
        method.setAuthorizationType(auth);
        policy(document("Allow", "*", INVOKE,
                ",\"Condition\":{\"Bool\":{\"aws:PrincipalIsAWSService\":\"false\"}}"));
        assertEquals(403, invoke());
        policy(document("Allow", "*", INVOKE,
                ",\"Condition\":{\"Null\":{\"aws:PrincipalIsAWSService\":\"true\"}}"));
        assertEquals(200, invoke());
        policy(document("Deny", "*", INVOKE,
                ",\"Condition\":{\"Null\":{\"aws:PrincipalIsAWSService\":\"true\"}}"));
        assertEquals(403, invoke());
        verify(lambda, times(1)).invokeTarget(anyString(), anyString(), any(byte[].class), any());
        verifyNoInteractions(signature, iam, scps);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "COGNITO_USER_POOLS"})
    void attachedPolicyRequiresExplicitAnonymousGrant(String auth) {
        method.setAuthorizationType(auth);
        policy("{\"Statement\":[]}");
        assertEquals(403, invoke());
        policy(document("Allow", "*", INVOKE, ""));
        assertEquals(200, invoke());
        policy(document("Deny", "*", INVOKE, ""));
        assertEquals(403, invoke());
        verify(lambda, times(1)).invokeTarget(anyString(), anyString(), any(byte[].class), any());
        verifyNoInteractions(signature, iam, scps);
    }

    @ParameterizedTest
    @ValueSource(strings = {"action", "stage", "method", "path", "account", "region", "partition",
            "principal", "sourceIp", "secure", "principalArn", "invalid"})
    void mismatchedPolicyCannotDispatch(String cause) {
        String document = document("Allow", "*", INVOKE, "");
        document = switch (cause) {
            case "action" -> document.replace("execute-api:Invoke", "lambda:InvokeFunction");
            case "stage" -> document.replace("/prod/", "/other/");
            case "method" -> document.replace("/POST/", "/GET/");
            case "path" -> document.replace("POST/", "POST/other");
            case "account" -> document.replace(OWNER, "444455556666");
            case "region" -> document.replace("us-east-1", "us-west-2");
            case "partition" -> document.replace("arn:aws:", "arn:aws-cn:");
            case "principal" -> document("Allow", "{\"AWS\":\"" + USER + "\"}", INVOKE, "");
            case "sourceIp" -> document("Allow", "*", INVOKE,
                    ",\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"192.0.2.0/24\"}}");
            case "secure" -> document("Allow", "*", INVOKE,
                    ",\"Condition\":{\"Bool\":{\"aws:SecureTransport\":\"true\"}}");
            case "principalArn" -> document("Allow", "*", INVOKE,
                    ",\"Condition\":{\"StringEquals\":{\"aws:PrincipalArn\":\"" + USER + "\"}}");
            case "invalid" -> "{";
            default -> throw new AssertionError(cause);
        };
        when(headers.getHeaderString("X-Forwarded-For")).thenReturn("192.0.2.42");
        when(headers.getHeaderString("Authorization")).thenReturn("Bearer " + USER);
        policy(document);
        assertEquals(403, invoke());
        verifyNoInteractions(lambda, signature, iam, scps);
    }

    @Test
    void transportAndAnonymousContextAllowWithoutIamIdentity() {
        policy(document("Allow", "*", INVOKE, ",\"Condition\":{"
                + "\"IpAddress\":{\"aws:SourceIp\":\"127.0.0.0/8\"},"
                + "\"Bool\":{\"aws:SecureTransport\":\"false\"},"
                + "\"Null\":{\"aws:PrincipalIsAWSService\":\"true\"},"
                + "\"StringEquals\":{\"aws:PrincipalAccount\":\"anonymous\","
                + "\"aws:ResourceAccount\":\"" + OWNER + "\",\"aws:RequestedRegion\":\"us-east-1\"}}"));
        assertEquals(200, invoke());
        verifyNoInteractions(signature, iam, scps);
    }

    @Test
    void explicitDenyWinsOverAllow() {
        String allow = document("Allow", "*", INVOKE, "");
        String deny = document("Deny", "*", INVOKE, "");
        when(provider.getResourcePolicies("execute-api", INVOKE)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(allow, OWNER),
                new ResourcePolicyProvider.ResourcePolicy(deny, OWNER)));
        assertEquals(403, invoke());
        verifyNoInteractions(lambda);
    }

    @Test
    void cognitoFailurePrecedesResourcePolicy() {
        method.setAuthorizationType("COGNITO_USER_POOLS");
        when(cognito.authorize(anyString(), anyString(), any(), any())).thenReturn(
                new CognitoUserPoolAuthorizer.Result(CognitoUserPoolAuthorizer.Failure.UNAUTHORIZED, null, null));
        policy(document("Deny", "*", INVOKE, ""));
        assertEquals(401, invoke());
        verifyNoInteractions(provider, lambda);
    }

    @Test
    void resourceDenialPrecedesApiKeyAndBackendErrors() {
        method.setApiKeyRequired(true);
        method.setMethodIntegration(null);
        policy(document("Deny", "*", INVOKE, ""));
        try (Response response = call()) {
            assertEquals(403, response.getStatus());
            assertTrue(response.getEntity().toString().contains("User is not authorized to access this resource"));
        }
        verifyNoInteractions(lambda);
    }

    @Test
    void absentPolicyAndDisabledIamRetainPublicAccess() {
        assertEquals(200, invoke());
        policy(document("Deny", "*", INVOKE, ""));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(200, invoke());
        verifyNoInteractions(signature, iam, scps);
    }
}
