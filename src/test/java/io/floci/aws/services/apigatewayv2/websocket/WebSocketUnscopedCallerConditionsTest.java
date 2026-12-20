package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.AwsServiceRouter.IntegrationTarget;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.CallerIdentity;
import io.floci.aws.services.apigateway.IntegrationCaller;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketIntegrationInvoker.IntegrationResult;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sqs.SqsStoredResourceArns;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.TLS_CONFIG, mode = ResourceAccessMode.READ)
class WebSocketUnscopedCallerConditionsTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String ALLOW = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"*","Resource":"*"}}
            """;

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"identity-allow,allowed,true", "identity-allow,other,false",
            "identity-deny,blocked,false", "identity-deny,other,true",
            "boundary-deny,blocked,false", "boundary-deny,other,true",
            "scp-deny,blocked,false", "scp-deny,other,true"})
    void verifiedCallerConditionsDecideWhetherTheBackendIsInvoked(String scenario, String tagValue,
                                                                  boolean allowed) throws Exception {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        StorageFactory factory = StorageFactories.open(config, "memory");
        WebSocketIntegrationInvoker invoker = null;
        try {
            Clock clock = Clock.fixed(Instant.parse("2026-12-11T20:00:00Z"), ZoneOffset.UTC);
            RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
            ObjectMapper mapper = JacksonConfig.jsonMapper();
            IamService iam = new IamService(factory, config, regions, clock);
            IamUser user = iam.createUser("caller", "/");
            String conditionalDeny = """
                    {"Version":"2012-10-17","Statement":[
                    {"Effect":"Allow","Action":"*","Resource":"*"},
                    {"Effect":"Deny","Action":"acm:RequestCertificate","Resource":"*",
                    "Condition":{"StringEquals":{"aws:RequestTag/Purpose":"blocked"}}}]}
                    """;
            String conditionalAllow = """
                    {"Version":"2012-10-17","Statement":[
                    {"Effect":"Allow","Action":"acm:AddTagsToCertificate","Resource":"*"},
                    {"Effect":"Allow","Action":"acm:RequestCertificate","Resource":"*",
                    "Condition":{"StringEquals":{"aws:RequestTag/Purpose":"allowed"}}}]}
                    """;
            iam.putUserPolicy("caller", "request", switch (scenario) {
                case "identity-allow" -> conditionalAllow;
                case "identity-deny" -> conditionalDeny;
                default -> ALLOW;
            });
            if ("boundary-deny".equals(scenario)) {
                String boundary = iam.createPolicy("caller-boundary", "/", null,
                        conditionalDeny, Map.of()).getArn();
                iam.putUserPermissionsBoundary("caller", boundary);
            }
            AccessKey accessKey = iam.createAccessKey("caller");
            try {
                Instance<ResourcePolicyProvider> providers = mock(Instance.class);
                when(providers.iterator()).thenAnswer(ignored -> List.<ResourcePolicyProvider>of().iterator());
                Instance<ScpProvider> scps = mock(Instance.class);
                ScpProvider scp = mock(ScpProvider.class);
                when(scps.isResolvable()).thenReturn(true);
                when(scps.get()).thenReturn(scp);
                when(scp.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(
                        "scp-deny".equals(scenario) ? conditionalDeny : ALLOW)));
                IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
                AssumeRolePolicyEvaluator assume = new AssumeRolePolicyEvaluator(mapper, evaluator);
                CallerCallAuthorizer callers = new CallerCallAuthorizer(config, iam, evaluator, providers, scps, clock);
                ServiceRoleCallAuthorizer roles = new ServiceRoleCallAuthorizer(config, iam, assume,
                        evaluator, providers, scps, clock);
                IamConditionContextResolver context = mock(IamConditionContextResolver.class);
                when(context.withResourceContext(any(), anyString(), anyString()))
                        .thenAnswer(invocation -> invocation.getArgument(0));
                ResourceArnBuilder resources = new ResourceArnBuilder();
                RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator,
                        providers, resources, context);
                ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
                when(catalog.canonicalCredentialScope("acm")).thenReturn("acm");
                ServiceCallAuthorizer serviceCalls = mock(ServiceCallAuthorizer.class);
                ApiGatewayIntegrationAuthorizer shared = new ApiGatewayIntegrationAuthorizer(config, serviceCalls,
                        new ServiceRoleAuthorizer(config, iam, evaluator, assume), access, roles, catalog, regions);
                AwsServiceRouter router = mock(AwsServiceRouter.class);
                when(router.parseIntegrationUri(anyString()))
                        .thenReturn(new IntegrationTarget(REGION, "acm", "RequestCertificate"));
                String reply = "{\"CertificateArn\":\"arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/issued\"}";
                when(router.invoke(eq("acm"), eq("RequestCertificate"), any(JsonNode.class), eq(REGION), any(IntegrationCaller.class)))
                        .thenReturn(Response.ok(reply).build());
                invoker = new WebSocketIntegrationInvoker(mock(LambdaService.class), router, mapper,
                        mock(VtlTemplateEngine.class), config, serviceCalls, regions, roles, callers,
                        shared, mock(SqsStoredResourceArns.class));
                Integration integration = new Integration();
                integration.setIntegrationType("AWS");
                integration.setIntegrationUri("arn:aws:apigateway:us-east-1:acm:action/RequestCertificate");
                integration.setCredentialsArn("arn:aws:iam::*:user/*");
                ObjectNode request = mapper.createObjectNode().put("DomainName", "example.test")
                        .put("ValidationMethod", "DNS");
                request.putArray("Tags").addObject().put("Key", "Purpose").put("Value", tagValue);
                assertEquals("*", resources.requestChecks("acm:RequestCertificate", request,
                        "aws", REGION, ACCOUNT).getFirst().resource());
                assertEquals(List.of(tagValue), resources.requestChecks("acm:RequestCertificate", request,
                        "aws", REGION, ACCOUNT).getFirst().context().get("aws:RequestTag/Purpose"));
                String event = mapper.writeValueAsString(Map.of("body", mapper.writeValueAsString(request),
                        "requestContext", Map.of("apiId", "api", "stage", "prod", "routeKey", "$default",
                                "connectionId", "connection")));
                CallerIdentity caller = new CallerIdentity(accessKey.getAccessKeyId(), ACCOUNT,
                        user.getArn(), user.getUserName());
                WebSocketIntegrationInvoker owned = invoker;
                if (allowed) {
                    IntegrationResult result = owned.invoke(REGION, "api", "prod",
                            "$default", integration, event, Map.of(), Map.of(), Map.of(), caller);
                    assertEquals(200, result.statusCode());
                    assertEquals(reply, result.body());
                    verify(router).invoke(eq("acm"), eq("RequestCertificate"), any(JsonNode.class), eq(REGION), any(IntegrationCaller.class));
                } else {
                    AwsException denial = assertThrows(AwsException.class, () -> owned.invoke(REGION, "api", "prod",
                            "$default", integration, event, Map.of(), Map.of(), Map.of(), caller));
                    assertEquals("AccessDeniedException", denial.getErrorCode());
                    assertEquals(403, denial.getHttpStatus());
                    verify(router, never()).invoke(anyString(), anyString(), any(JsonNode.class), anyString(),
                            any(IntegrationCaller.class));
                }
            } finally {
                iam.deleteAccessKey("caller", accessKey.getAccessKeyId());
                assertTrue(iam.resolveAccountId(accessKey.getAccessKeyId()).isEmpty());
            }
        } finally {
            if (invoker != null) {
                invoker.shutdown();
            }
            factory.shutdownAll();
        }
    }
}
