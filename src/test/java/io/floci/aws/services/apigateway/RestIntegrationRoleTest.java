package io.floci.aws.services.apigateway;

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

class RestIntegrationRoleTest extends ServiceRoleLambdaContract {

    private final RestExecuteFixture api = new RestExecuteFixture();

    @BeforeEach
    void useTheContractsRole() {
        api.use(lambda, direct, roles);
        api.functionAnswers("{\"statusCode\":200,\"body\":\"ok\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void upstreamGateDenialStopsBothLambdaIntegrationModes(String type) {
        api.integration.setType(type);
        api.integration.setUri(RestExecuteFixture.invocationOf(FUNCTION));
        when(api.integrations.mayInvokeFunction(any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(false);

        assertEquals(500, invoke());
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void cachedResponseDoesNotInvokeAgainButUncachedRequestRechecksRole() {
        api.cacheResponses();
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(200, invoke());
        api.stage.setCacheClusterEnabled(false);
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Override
    protected int invoke() {
        return api.invoke();
    }

    @Override
    protected void useCredentials(String credentials) {
        api.integration.setCredentials(credentials);
    }

    @Override
    protected void retarget() {
        api.integration.setUri(api.integration.getUri().replace("backend", "other"));
    }
}
