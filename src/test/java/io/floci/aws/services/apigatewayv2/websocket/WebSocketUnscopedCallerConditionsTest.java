package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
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
import io.floci.aws.testing.NoResourceKeys;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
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

    private static final String VIA_SERVICE_DENY = """
            {"Version":"2012-10-17","Statement":[
            {"Effect":"Allow","Action":"*","Resource":"*"},
            {"Effect":"Deny","Action":"%s","Resource":"*",
            "Condition":{"Bool":{"aws:ViaAWSService":"%s"}}}]}
            """;

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"JSON,identity-allow,allowed,true", "JSON,identity-allow,other,false",
            "JSON,identity-deny,blocked,false", "JSON,identity-deny,other,true",
            "JSON,boundary-deny,blocked,false", "JSON,boundary-deny,other,true",
            "JSON,scp-deny,blocked,false", "JSON,scp-deny,other,true",
            "JSON,through-service-deny,other,false", "JSON,direct-deny,other,true",
            "QUERY_FORM,identity-allow,allowed,true", "QUERY_FORM,identity-allow,other,false",
            "QUERY_FORM,identity-deny,blocked,false", "QUERY_FORM,identity-deny,other,true",
            "QUERY_FORM,boundary-deny,blocked,false", "QUERY_FORM,boundary-deny,other,true",
            "QUERY_FORM,scp-deny,blocked,false", "QUERY_FORM,scp-deny,other,true",
            "QUERY_FORM,through-service-deny,other,false", "QUERY_FORM,direct-deny,other,true"})
    void verifiedCallerConditionsDecideWhetherTheBackendIsInvoked(Protocol protocol, String scenario, String tagValue,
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
                    {"Effect":"Deny","Action":"%s","Resource":"*",
                    "Condition":{"StringEquals":{"aws:RequestTag/Purpose":"blocked"}}}]}
                    """.formatted(protocol.action());
            String conditionalAllow = """
                    {"Version":"2012-10-17","Statement":[
                    {"Effect":"Allow","Action":"%s","Resource":"*"},
                    {"Effect":"Allow","Action":"%s","Resource":"*",
                    "Condition":{"StringEquals":{"aws:RequestTag/Purpose":"allowed"}}}]}
                    """.formatted(protocol.service + ":" + protocol.tagOperation, protocol.action());
            iam.putUserPolicy("caller", "request", switch (scenario) {
                case "identity-allow" -> conditionalAllow;
                case "identity-deny" -> conditionalDeny;
                case "through-service-deny" -> VIA_SERVICE_DENY.formatted(protocol.action(), true);
                case "direct-deny" -> VIA_SERVICE_DENY.formatted(protocol.action(), false);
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
                        evaluator, providers, scps, mock(IamConditionContextResolver.class), clock);
                IamConditionContextResolver context = mock(IamConditionContextResolver.class);
                when(context.withResourceContext(any(), anyString(), anyString()))
                        .thenAnswer(invocation -> invocation.getArgument(0));
                ResourceArnBuilder resources = new ResourceArnBuilder();
                RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator,
                        providers, resources, context, new PassedRoleLookups(iam, List.of()));
                ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
                when(catalog.canonicalCredentialScope(protocol.service)).thenReturn(protocol.service);
                ServiceCallAuthorizer serviceCalls = mock(ServiceCallAuthorizer.class);
                ApiGatewayIntegrationAuthorizer shared = new ApiGatewayIntegrationAuthorizer(config, serviceCalls,
                        new ServiceRoleAuthorizer(config, iam, evaluator, assume, NoResourceKeys.resolver()), access, roles, catalog, regions);
                AwsServiceRouter router = mock(AwsServiceRouter.class);
                when(router.parseIntegrationUri(anyString()))
                        .thenReturn(new IntegrationTarget(REGION, protocol.service, protocol.operation));
                String reply = protocol.answer(router);
                invoker = new WebSocketIntegrationInvoker(mock(LambdaService.class), router, mapper,
                        mock(VtlTemplateEngine.class), config, serviceCalls, regions, roles, callers,
                        shared, mock(SqsStoredResourceArns.class));
                Integration integration = new Integration();
                integration.setIntegrationType("AWS");
                integration.setIntegrationUri("arn:aws:apigateway:us-east-1:" + protocol.service + ":action/"
                        + protocol.operation);
                integration.setCredentialsArn("arn:aws:iam::*:user/*");
                String event = mapper.writeValueAsString(Map.of("body", protocol.body(integration, resources, mapper, tagValue),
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
                    protocol.verifyInvoked(router);
                } else {
                    AwsException denial = assertThrows(AwsException.class, () -> owned.invoke(REGION, "api", "prod",
                            "$default", integration, event, Map.of(), Map.of(), Map.of(), caller));
                    assertEquals("AccessDeniedException", denial.getErrorCode());
                    assertEquals(403, denial.getHttpStatus());
                    protocol.verifyNotInvoked(router);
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

    /**
     * How the integration reaches its backend: an AWS JSON action (ACM RequestCertificate), or an AWS Query action
     * sent form-encoded (SNS CreateTopic), each tagging its created resource from the request.
     */
    enum Protocol {
        JSON("acm", "RequestCertificate", "AddTagsToCertificate") {
            @Override
            String answer(AwsServiceRouter router) {
                String reply = "{\"CertificateArn\":\"arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/issued\"}";
                when(router.invoke(eq("acm"), eq("RequestCertificate"), any(JsonNode.class), eq(REGION),
                        any(IntegrationCaller.class))).thenReturn(Response.ok(reply).build());
                return reply;
            }

            @Override
            String body(Integration integration, ResourceArnBuilder resources, ObjectMapper mapper, String tagValue) {
                ObjectNode request = mapper.createObjectNode().put("DomainName", "example.test")
                        .put("ValidationMethod", "DNS");
                request.putArray("Tags").addObject().put("Key", "Purpose").put("Value", tagValue);
                assertEquals("*", resources.requestChecks(action(), request,
                        "aws", REGION, ACCOUNT, new PassedRoleLookups(null, List.of())).getFirst().resource());
                assertEquals(List.of(tagValue), resources.requestChecks(action(), request,
                        "aws", REGION, ACCOUNT, new PassedRoleLookups(null,
                                List.of())).getFirst().context().get("aws:RequestTag/Purpose"));
                return mapper.writeValueAsString(request);
            }

            @Override
            void verifyInvoked(AwsServiceRouter router) {
                verify(router).invoke(eq("acm"), eq("RequestCertificate"), any(JsonNode.class), eq(REGION),
                        any(IntegrationCaller.class));
            }

            @Override
            void verifyNotInvoked(AwsServiceRouter router) {
                verify(router, never()).invoke(anyString(), anyString(), any(JsonNode.class), anyString(),
                        any(IntegrationCaller.class));
            }
        },
        QUERY_FORM("sns", "CreateTopic", "TagResource") {
            @Override
            String answer(AwsServiceRouter router) {
                when(router.invokeQuery(eq("sns"), any(), eq(REGION), any())).thenReturn(Response.ok("created").build());
                return "created";
            }

            @Override
            String body(Integration integration, ResourceArnBuilder resources, ObjectMapper mapper, String tagValue) {
                integration.setRequestParameters(Map.of("integration.request.header.Content-Type",
                        "'application/x-www-form-urlencoded'"));
                MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
                request.putSingle("Name", "topic");
                request.putSingle("Tags.member.1.Key", "Purpose");
                request.putSingle("Tags.member.1.Value", tagValue);
                assertEquals(List.of(tagValue), resources.requestChecksOfForm(action(), request,
                        "aws", REGION, ACCOUNT, null, new PassedRoleLookups(null,
                                List.of())).getFirst().context().get("aws:RequestTag/Purpose"));
                return "Name=topic&Tags.member.1.Key=Purpose&Tags.member.1.Value=" + tagValue;
            }

            @Override
            void verifyInvoked(AwsServiceRouter router) {
                verify(router).invokeQuery(eq("sns"), any(), eq(REGION), any());
            }

            @Override
            void verifyNotInvoked(AwsServiceRouter router) {
                verify(router, never()).invokeQuery(anyString(), any(), anyString(), any());
            }
        };

        final String service;
        final String operation;
        final String tagOperation;

        Protocol(String service, String operation, String tagOperation) {
            this.service = service;
            this.operation = operation;
            this.tagOperation = tagOperation;
        }

        String action() {
            return service + ":" + operation;
        }

        /** Stubs the backend to accept the call and returns the body it answers with. */
        abstract String answer(AwsServiceRouter router);

        /** The request body, configuring the integration for it and checking the tag the resource scope reads. */
        abstract String body(Integration integration, ResourceArnBuilder resources, ObjectMapper mapper, String tagValue);

        abstract void verifyInvoked(AwsServiceRouter router);

        abstract void verifyNotInvoked(AwsServiceRouter router);
    }
}
