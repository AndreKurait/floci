package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.services.appsync.graphql.AppSyncTransportException;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ServiceInvokedFunctions;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Under IAM enforcement an API's authorizer is invoked only when its own policy lets AppSync do so for the API. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaAuthorizerPermissionIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    LambdaService lambda;

    @Inject
    LambdaAuthorizerValidator validator;

    @Test
    void anAuthorizerDecidesOnlyWhileItsPolicyLetsAppSyncInvokeItForTheApi() {
        int port = RestAssured.port;
        String functionArn = ServiceInvokedFunctions.create(cleanup, port, "appsync-authorizer");
        doReturn(new InvokeResult(200, null, "{\"isAuthorized\":true}".getBytes(StandardCharsets.UTF_8), null,
                "request")).when(lambda).invoke(anyString(), eq(functionArn), any(byte[].class),
                eq(InvocationType.RequestResponse));
        GraphqlApi api = api("permission-api");
        Map<String, Object> config = Map.of("authorizerUri", functionArn);

        assertRefused(api, config);

        ServiceInvokedFunctions.allow(port, functionArn, "appsync.amazonaws.com", api("another-api").getArn());
        assertRefused(api, config);
        ServiceInvokedFunctions.revoke(port, functionArn);

        ServiceInvokedFunctions.allow(port, functionArn, "apigateway.amazonaws.com", api.getArn());
        assertRefused(api, config);
        ServiceInvokedFunctions.revoke(port, functionArn);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, "appsync.amazonaws.com", api.getArn());
        assertTrue(authorize(api, config).authorized());

        ServiceInvokedFunctions.revoke(port, functionArn);
        assertRefused(api, config);
    }

    private void assertRefused(GraphqlApi api, Map<String, Object> config) {
        assertEquals(401, assertThrows(AppSyncTransportException.class, () -> authorize(api, config)).getHttpStatus());
    }

    private LambdaAuthorizerResult authorize(GraphqlApi api, Map<String, Object> config) {
        return validator.authorize(api, "token", config, new AuthRequestInfo("{ hello }", null, Map.of(), List.of(),
                "request", "000000000000", "us-east-1", Map.of(), "{ hello }"));
    }

    private static GraphqlApi api(String id) {
        GraphqlApi api = new GraphqlApi();
        api.setApiId(id);
        api.setArn("arn:aws:appsync:us-east-1:000000000000:apis/" + id);
        return api;
    }
}
