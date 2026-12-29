package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestAuthorizerRoleTest extends ServiceRoleLambdaContract {

    private final RestExecuteFixture api = new RestExecuteFixture();

    private Authorizer authorizer;

    @BeforeEach
    void askAnAuthorizerWithTheContractsRole() {
        api.use(lambda, direct, roles);
        api.functionAnswers(ExecuteApiFixture.ALLOWED_BY_AUTHORIZER);
        api.integration.setType("MOCK");
        api.integration.setRequestTemplates(Map.of("application/json", "{\"statusCode\":200}"));
        api.callers = new CallerCallAuthorizer(config, iam, evaluator, providers, scpInstance);
        authorizer = api.tokenAuthorizer(FUNCTION, "0");
        authorizer.setAuthorizerCredentials(ROLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "partition", "caller-sentinel", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void cachedResponseDoesNotInvokeAgainButUncachedRequestRechecksRole() {
        authorizer.setAuthorizerResultTtlInSeconds("300");
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(200, invoke());
        api.authorizers.flush(new StageScope(OWNER, "us-east-1", "api", "prod"));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Override
    protected int invoke() {
        return api.invoke();
    }

    @Override
    protected void useCredentials(String credentials) {
        authorizer.setAuthorizerCredentials(credentials);
    }

    @Override
    protected void retarget() {
        authorizer.setAuthorizerUri(authorizer.getAuthorizerUri().replace("backend", "other"));
    }
}
