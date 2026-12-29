package io.floci.aws.services.apigateway;

import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class HttpIntegrationCallerTest extends HttpExecuteFixture implements IntegrationCallerContract {

    @Override
    public ExecuteApiFixture api() {
        return this;
    }

    @Override
    public void target(String function) {
        integration.setIntegrationUri(function);
    }

    @Override
    public void credentials(String credentials) {
        integration.setCredentialsArn(credentials);
    }

    @Override
    public void requireIam() {
        route.setAuthorizationType("AWS_IAM");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void bothLambdaIntegrationTypesRequireCallerPolicy(String type) {
        integration.setIntegrationType(type);
        assertEquals(200, invoke());
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
    }
}
