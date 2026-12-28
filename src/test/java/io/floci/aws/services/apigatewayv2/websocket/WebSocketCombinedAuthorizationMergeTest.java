package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AuthorizerPolicyEvaluator;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sqs.SqsStoredResourceArns;
import io.floci.aws.testing.StoredResourceKeys;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketCombinedAuthorizationMergeTest {
    private static final String REGION = "us-east-1";
    private static final String OWNER = "111122223333";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:111122223333:queue";
    private static final String SOURCE = "arn:aws:execute-api:us-east-1:111122223333:api/live/send";

    @ParameterizedTest
    @CsvSource({"AWS,true,true", "AWS,true,false", "AWS,false,true", "AWS,false,false",
            "AWS_PROXY,true,true", "AWS_PROXY,true,false", "AWS_PROXY,false,true", "AWS_PROXY,false,false"})
    void lambdaDispatchRequiresBothAuthorizationLayers(String type, boolean legacyAllowed, boolean sharedAllowed) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ServiceCallAuthorizer legacy = mock(ServiceCallAuthorizer.class);
        ServiceCallAuthorizer sharedCalls = mock(ServiceCallAuthorizer.class);
        when(legacy.authorize(any(), any(), any(), any(), any()))
                .thenReturn(legacyAllowed ? Decision.ALLOW : Decision.DENY);
        when(sharedCalls.authorize(any(), any(), any(), any(), any(), any()))
                .thenReturn(sharedAllowed ? Decision.ALLOW : Decision.DENY);
        ApiGatewayIntegrationAuthorizer shared = overTheTables(config, sharedCalls);
        LambdaService lambda = mock(LambdaService.class);
        String function = "arn:aws:lambda:us-east-1:111122223333:function:backend:live";
        when(lambda.invokeTarget(eq(REGION), eq(function), any(), any())).thenReturn(new InvokeResult(200, null,
                "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8), null, "request"));
        WebSocketIntegrationInvoker invoker = new WebSocketIntegrationInvoker(lambda, mock(AwsServiceRouter.class),
                JacksonConfig.jsonMapper(), mock(VtlTemplateEngine.class), config, legacy,
                new RegionResolver(REGION, OWNER), mock(ServiceRoleCallAuthorizer.class),
                mock(CallerCallAuthorizer.class), shared);
        Integration integration = new Integration();
        integration.setIntegrationType(type);
        integration.setIntegrationUri("backend:live");
        try {
            if (!legacyAllowed) {
                assertEquals(500, invoker.invoke(REGION, "api", "live", "send", integration, "{}",
                        Map.of(), Map.of(), Map.of()).statusCode());
            } else if (!sharedAllowed) {
                AwsException denied = assertThrows(AwsException.class, () -> invoker.invoke(REGION, "api", "live",
                        "send", integration, "{}", Map.of(), Map.of(), Map.of()));
                assertEquals("AccessDeniedException", denied.getErrorCode());
            } else {
                assertEquals(200, invoker.invoke(REGION, "api", "live", "send", integration, "{}",
                        Map.of(), Map.of(), Map.of()).statusCode());
                verify(lambda).invokeTarget(eq(REGION), eq(function), any(), any());
                verify(sharedCalls).authorize(eq("apigateway"), eq("lambda:InvokeFunction"), eq(function), eq(SOURCE),
                        eq(OWNER), any());
                verify(legacy).authorize("apigateway", "lambda:InvokeFunction", function, SOURCE, OWNER);
            }
            if (!legacyAllowed || !sharedAllowed) {
                verify(lambda, never()).invokeTarget(any(), any(), any(), any());
            }
        } finally {
            invoker.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void sqsDispatchRequiresBothAuthorizationLayers(boolean legacyAllowed, boolean sharedAllowed) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ServiceCallAuthorizer legacy = mock(ServiceCallAuthorizer.class);
        ServiceCallAuthorizer sharedCalls = mock(ServiceCallAuthorizer.class);
        when(legacy.authorize(any(), any(), any(), any(), any(), any()))
                .thenReturn(legacyAllowed ? Decision.ALLOW : Decision.DENY);
        when(sharedCalls.authorize(any(), any(), any(), any(), any(), any()))
                .thenReturn(sharedAllowed ? Decision.ALLOW : Decision.DENY);
        SqsStoredResourceArns queues = mock(SqsStoredResourceArns.class, CALLS_REAL_METHODS);
        doReturn(Optional.of(QUEUE)).when(queues).find("queue", List.of("sqs://queue/" + OWNER + "/queue"), REGION);
        doReturn(Map.of()).when(queues).storedTags(anyString());
        ApiGatewayIntegrationAuthorizer shared = overTheTables(config, sharedCalls, queues);
        AwsServiceRouter router = mock(AwsServiceRouter.class);
        when(router.parseIntegrationUri(anyString())).thenReturn(
                new AwsServiceRouter.IntegrationTarget(REGION, "sqs", null, OWNER + "/queue"));
        when(router.invokeQuery(eq("sqs"), any(), eq(REGION), any())).thenReturn(Response.ok("sent").build());
        VtlTemplateEngine templates = mock(VtlTemplateEngine.class);
        when(templates.evaluate(anyString(), any())).thenReturn(new VtlTemplateEngine.EvaluateResult("Action=SendMessage&MessageBody=hello", null, Map.of()));
        WebSocketIntegrationInvoker invoker = new WebSocketIntegrationInvoker(mock(LambdaService.class), router,
                JacksonConfig.jsonMapper(), templates, config, legacy, new RegionResolver(REGION, OWNER),
                mock(ServiceRoleCallAuthorizer.class), mock(CallerCallAuthorizer.class), shared);
        Integration integration = new Integration();
        integration.setIntegrationType("AWS");
        integration.setIntegrationUri("arn:aws:apigateway:us-east-1:sqs:path/111122223333/queue");
        try {
            if (legacyAllowed && sharedAllowed) {
                assertEquals("sent", invoker.invoke(REGION, "api", "live", "send", integration, "{}",
                        Map.of(), Map.of("$default", "form"), Map.of()).body());
                verify(router).invokeQuery(eq("sqs"), any(), eq(REGION), any());
                verify(legacy).authorize(eq("apigateway"), eq("sqs:SendMessage"), eq(QUEUE), eq(SOURCE), eq(OWNER),
                        any());
                verify(sharedCalls).authorize(eq("apigateway"), eq("sqs:SendMessage"), eq(QUEUE), eq(SOURCE),
                        eq(OWNER), any());
            } else {
                AwsException denied = assertThrows(AwsException.class, () -> invoker.invoke(REGION, "api", "live",
                        "send", integration, "{}", Map.of(), Map.of("$default", "form"), Map.of()));
                assertEquals("AccessDeniedException", denied.getErrorCode());
                verify(router, never()).invokeQuery(any(), any(), any(), any());
            }
        } finally {
            invoker.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void authorizerInvocationRequiresBothAuthorizationLayers(boolean legacyAllowed, boolean sharedAllowed) {
        ServiceCallAuthorizer legacy = mock(ServiceCallAuthorizer.class);
        when(legacy.authorize(any(), any(), any(), any(), any()))
                .thenReturn(legacyAllowed ? Decision.ALLOW : Decision.DENY);
        ApiGatewayIntegrationAuthorizer shared = mock(ApiGatewayIntegrationAuthorizer.class);
        when(shared.mayInvokeFunction(any(), any(), any(), any(), any(), anyBoolean())).thenReturn(sharedAllowed);
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        Authorizer authorizer = new Authorizer();
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri("arn:aws:lambda:us-east-1:111122223333:function:authorizer");
        when(gateway.getAuthorizer(REGION, "api", "auth")).thenReturn(authorizer);
        LambdaService lambda = mock(LambdaService.class);
        when(lambda.invokeTarget(any(), any(), any(), any())).thenReturn(new InvokeResult(200, null,
                "{\"policyDocument\":{\"Statement\":[]}}".getBytes(StandardCharsets.UTF_8), null, "request"));
        AuthorizerPolicyEvaluator policy = mock(AuthorizerPolicyEvaluator.class);
        when(policy.permits(any(), anyString(), any(RequestConnection.class))).thenReturn(true);
        RegionResolver regions = new RegionResolver(REGION, OWNER);
        WebSocketProxyEventBuilder builder = new WebSocketProxyEventBuilder(JacksonConfig.jsonMapper(), regions);
        WebSocketAuthorizerService service = new WebSocketAuthorizerService(gateway, lambda, builder,
                JacksonConfig.jsonMapper(), policy, legacy, regions,
                mock(ServiceRoleCallAuthorizer.class), shared);
        assertEquals(legacyAllowed && sharedAllowed ? 200 : 500, service.invokeAndEvaluate(
                new ConnectionInfo("connection", "api", "live", REGION, 0, 0, "127.0.0.1", "agent"), "auth",
                Map.of(), Map.of(), new RequestConnection("127.0.0.1", false, Map.of()), Map.of()).statusCode());
        if (!legacyAllowed || !sharedAllowed) {
            verify(lambda, never()).invokeTarget(any(), any(), any(), any());
        }
    }

    /** The integration authorizer over the generated IAM tables, which ask {@code held} for what a service stores. */
    @SuppressWarnings("unchecked")
    static ApiGatewayIntegrationAuthorizer overTheTables(EmulatorConfig config, ServiceCallAuthorizer calls,
                                                         StoredResourceArns... held) {
        Instance<StoredResourceArns> stores = mock(Instance.class);
        when(stores.iterator()).thenAnswer(call -> List.of(held).iterator());
        IamService iam = mock(IamService.class);
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), mock(Instance.class),
                new ResourceArnBuilder(JacksonConfig.jsonMapper(), stores),
                StoredResourceKeys.resolver(OWNER, REGION, held), new PassedRoleLookups(iam, List.of()));
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope("sqs")).thenReturn("sqs");
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        return new ApiGatewayIntegrationAuthorizer(config, calls, null, access, catalog,
                new RegionResolver(REGION, OWNER));
    }
}
