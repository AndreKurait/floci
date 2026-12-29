package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpAuthorizerRoleTest extends ServiceRoleLambdaContract {

    private static final String BACKEND = "arn:aws:lambda:us-east-1:" + OWNER + ":function:integration";

    private final HttpExecuteFixture api = new HttpExecuteFixture();
    private final Authorizer authorizer = new Authorizer();

    @BeforeEach
    void askAnAuthorizerWithTheContractsRole() {
        api.use(lambda, direct, roles);
        when(direct.authorize("apigateway", "lambda:InvokeFunction", BACKEND,
                "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/GET/items", OWNER))
                .thenReturn(Decision.ALLOW);
        api.integration.setIntegrationUri(BACKEND);
        api.integration.setCredentialsArn(null);
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri(FUNCTION);
        authorizer.setAuthorizerCredentialsArn(ROLE);
        authorizer.setAuthorizerPayloadFormatVersion("2.0");
        authorizer.setIdentitySource(List.of("$request.header.Authorization"));
        api.route.setAuthorizationType("CUSTOM");
        api.route.setAuthorizerId("auth");
        when(api.gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
        api.sendToken("token");
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenAnswer(call ->
                ExecuteApiFixture.result(FUNCTION.equals(call.getArgument(1))
                        ? ExecuteApiFixture.ALLOWED_BY_AUTHORIZER : "{\"statusCode\":200,\"body\":\"ok\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "partition", "caller-sentinel", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    @Override
    protected void roleGrantAndRevocationUseSameQualifiedTarget() {
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
        verify(direct).authorize("apigateway", "lambda:InvokeFunction", BACKEND,
                "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/GET/items", OWNER);
        verifyNoMoreInteractions(direct);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void payloadFormatsPreserveRoleChecks(String version) {
        authorizer.setAuthorizerPayloadFormatVersion(version);
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
    }

    @Test
    void missingIdentityPrecedesRoleResolution() {
        api.sendToken(null);
        assertEquals(401, invoke());
        verifyNoInteractions(iam, lambda);
    }

    @Override
    protected int invoke() {
        return api.invoke();
    }

    @Override
    protected void useCredentials(String credentials) {
        authorizer.setAuthorizerCredentialsArn(credentials);
    }

    @Override
    protected void retarget() {
        authorizer.setAuthorizerUri(authorizer.getAuthorizerUri().replace("backend", "other"));
    }
}
