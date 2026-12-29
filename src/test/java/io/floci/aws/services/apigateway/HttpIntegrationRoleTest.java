package io.floci.aws.services.apigateway;

import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpIntegrationRoleTest extends ServiceRoleLambdaContract {

    private final HttpExecuteFixture api = new HttpExecuteFixture();

    @BeforeEach
    void useTheContractsRole() {
        api.use(lambda, direct, roles);
        api.functionAnswers("{\"statusCode\":200,\"body\":\"ok\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "partition", "source-condition", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void bothExistingLambdaIntegrationTypesUseRoles(String type) {
        api.integration.setIntegrationType(type);
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
    }

    @Override
    protected int invoke() {
        return api.invoke();
    }

    @Override
    protected void useCredentials(String credentials) {
        api.integration.setCredentialsArn(credentials);
    }

    @Override
    protected void retarget() {
        api.integration.setIntegrationUri(api.integration.getIntegrationUri().replace("backend", "other"));
    }
}
