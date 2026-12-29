package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.lambda.model.InvocationType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpIntegrationPermissionTest extends HttpExecuteFixture {

    private static final String TARGET = "arn:aws:lambda:us-west-2:444455556666:function:backend:live";

    private String policy;

    @BeforeEach
    void askTheFunctionsPolicy() {
        account = "000000000000";
        integration.setIntegrationUri(TARGET);
        integration.setCredentialsArn(null);
        when(provider.getResourcePolicies("lambda", TARGET)).thenAnswer(call -> policy == null ? List.of()
                : List.of(new ResourcePolicyProvider.ResourcePolicy(policy, "444455556666")));
        direct = new ServiceCallAuthorizer(config, evaluator, instance(provider));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void missingPermissionPreventsInvocation(String version) {
        assertEquals(500, invoke(version));
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void qualifiedForeignGrantThenRevocation(String version) {
        policy = grant();
        assertEquals(200, invoke(version));
        policy = null;
        assertEquals(500, invoke(version));
        verify(lambda, times(1)).invokeTarget(eq("us-east-1"),
                eq(TARGET),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @ParameterizedTest
    @ValueSource(strings = {"principal", "account", "api", "stage", "method", "path", "region", "qualifier", "deny"})
    void mismatchedPermissionPreventsInvocation(String mismatch) {
        policy = switch (mismatch) {
            case "principal" -> grant().replace("apigateway.amazonaws.com", "sns.amazonaws.com");
            case "account" -> grant().replace("AWS:SourceAccount\":\"000000000000", "AWS:SourceAccount\":\"999900001111");
            case "api" -> grant().replace("api/test", "other/test");
            case "stage" -> grant().replace("api/test", "api/other");
            case "method" -> grant().replace("/GET/", "/POST/");
            case "path" -> grant().replace("/items", "/other");
            case "region" -> grant().replace("execute-api:us-west-2", "execute-api:us-east-1");
            case "qualifier" -> grant().replace("backend:live", "backend:other");
            case "deny" -> grant().replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
            default -> throw new AssertionError(mismatch);
        };
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @Test
    void disabledIamPreservesInvocation() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(200, invoke("2.0"));
    }

    @Test
    void configuredRoleRetainsItsSeparatePath() {
        integration.setCredentialsArn("arn:aws:iam::000000000000:role/authorizer");
        when(roles.authorizeWithoutSourceContext(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(IamPolicyEvaluator.Decision.DENY);
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @Test
    void literalStarIsDecidedAsARoleAndNotLetThrough() {
        integration.setCredentialsArn("*");
        when(roles.authorizeWithoutSourceContext(anyString(), eq("*"), anyString(), anyString(),
                anyString(), anyString())).thenReturn(IamPolicyEvaluator.Decision.DENY);
        assertEquals(500, invoke("2.0"));
        verify(roles).authorizeWithoutSourceContext(eq("apigateway"), eq("*"), eq("lambda:InvokeFunction"),
                anyString(), anyString(), anyString());
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "HTTP", "MOCK", "OTHER"})
    void anIntegrationOfAnotherTypeAlsoRequiresPermission(String type) {
        integration.setIntegrationType(type);
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
        policy = grant();
        assertEquals(200, invoke("2.0"));
    }

    @Test
    void retargetDuringAuthorizationInvokesOnlyTheCheckedTarget() {
        policy = grant();
        when(provider.getResourcePolicies("lambda", TARGET)).thenAnswer(call -> {
            integration.setIntegrationUri("arn:aws:lambda:us-west-2:444455556666:function:other:live");
            return List.of(new ResourcePolicyProvider.ResourcePolicy(policy, "444455556666"));
        });
        assertEquals(200, invoke("2.0"));
        verify(lambda).invokeTarget(eq("us-east-1"),
                eq(TARGET),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void bareTargetUsesApiOwnerAndPreservesTheInvocationTarget() {
        integration.setIntegrationUri("backend:live");
        String arn = "arn:aws:lambda:us-east-1:000000000000:function:backend:live";
        direct = mock(ServiceCallAuthorizer.class);
        assertEquals(200, invoke("2.0"));
        verify(direct).authorize("apigateway", "lambda:InvokeFunction", arn,
                "arn:aws:execute-api:us-east-1:000000000000:api/test/GET/items", "000000000000");
        verify(lambda).invokeTarget(eq("us-east-1"), eq(arn), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    /** The grants name the route as API Gateway's guide, the AWS SAM and the AWS CDK write them. */
    @ParameterizedTest
    @CsvSource({
            "GET /items,      test,     items,    test/*/items",
            "GET /items/{id}, test,     items/42, */*/items/{id}",
            "GET /items/{id}, test,     items/42, */GET/items/*",
            "ANY /{proxy+},   test,     a/b,      */*/{proxy+}",
            "$default,        test,     a/b,      test/$default",
            "$default,        $default, a/b,      $default/$default",
            "$default,        $default, a/b,      */*",
    })
    void aGrantForTheRouteLetsApiGatewayInvoke(String route, String stage, String path, String granted) {
        this.route.setRouteKey(route);
        policy = grantFor(granted);
        assertEquals(200, invoke("2.0", stage, path));
    }

    @ParameterizedTest
    @CsvSource({
            "GET /items/{id}, items/42, */*/orders/{id}",
            "GET /items/{id}, items/42, */POST/items/{id}",
            "GET /items,      items,    */$default",
            "$default,        items,    */GET/items",
    })
    void aGrantForAnotherRouteDoesNotCoverThisOne(String route, String path, String granted) {
        this.route.setRouteKey(route);
        policy = grantFor(granted);
        assertEquals(500, invoke("2.0", "test", path));
        verifyNoInteractions(lambda);
    }

    /** The grant for the API's {@code resource}, which may hold wildcards. */
    private String grantFor(String resource) {
        return grant().replace("api/test/GET/items", "api/" + resource).replace("StringEquals", "StringLike");
    }

    private int invoke(String version) {
        return invoke(version, "test", "items");
    }

    private int invoke(String version, String stage, String path) {
        integration.setPayloadFormatVersion(version);
        when(gateway.findMatchingRoute(eq("us-east-1"), eq("api"), eq("GET"), anyString())).thenReturn(route);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/" + stage + "/" + path));
        try (Response response = controller().handleGet(headers, uri, "api", stage, path)) {
            return response.getStatus();
        }
    }

    private static String grant() {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"lambda:InvokeFunction",
                "Resource":"arn:aws:lambda:us-west-2:444455556666:function:backend:live",
                "Condition":{"StringEquals":{"AWS:SourceArn":"arn:aws:execute-api:us-west-2:000000000000:api/test/GET/items",
                "AWS:SourceAccount":"000000000000"}}}]}
                """;
    }
}
