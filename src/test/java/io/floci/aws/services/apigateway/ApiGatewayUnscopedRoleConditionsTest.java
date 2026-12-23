package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.NoResourceKeys;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiGatewayUnscopedRoleConditionsTest {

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
    void generatedUnscopedConditionsReachTheIssuedSession(String scenario, String tagValue, boolean allowed) {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        StorageFactory factory = StorageFactories.open(config, "memory");
        try {
            Clock clock = Clock.fixed(Instant.parse("2026-12-11T20:00:00Z"), ZoneOffset.UTC);
            IamService iam = spy(new IamService(factory, config, new RegionResolver(REGION, ACCOUNT), clock));
            String trust = """
                    {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                    "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"sts:AssumeRole"}}
                    """;
            IamRole role = iam.createRole("certificate-request", "/service-role/", trust, null, 3600, Map.of());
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
            iam.putRolePolicy("certificate-request", "create", switch (scenario) {
                case "identity-allow" -> conditionalAllow;
                case "identity-deny" -> conditionalDeny;
                default -> ALLOW;
            });
            if ("boundary-deny".equals(scenario)) {
                String boundary = iam.createPolicy("certificate-boundary", "/", null,
                        conditionalDeny, Map.of()).getArn();
                iam.putRolePermissionsBoundary("certificate-request", boundary);
            }
            Instance<ResourcePolicyProvider> providers = mock(Instance.class);
            when(providers.iterator()).thenAnswer(ignored -> List.<ResourcePolicyProvider>of().iterator());
            Instance<ScpProvider> scps = mock(Instance.class);
            ScpProvider scp = mock(ScpProvider.class);
            when(scps.isResolvable()).thenReturn(true);
            when(scps.get()).thenReturn(scp);
            when(scp.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(
                    "scp-deny".equals(scenario) ? conditionalDeny : ALLOW)));
            IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
            AssumeRolePolicyEvaluator assume = new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator);
            ServiceRoleCallAuthorizer sessions = new ServiceRoleCallAuthorizer(config, iam, assume,
                    evaluator, providers, scps, mock(IamConditionContextResolver.class), clock);
            ResourceArnBuilder resources = new ResourceArnBuilder();
            IamConditionContextResolver context = mock(IamConditionContextResolver.class);
            when(context.withResourceContext(any(), anyString(), anyString()))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator,
                    providers, resources, context, new PassedRoleLookups(iam, List.of()));
            ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
            when(catalog.canonicalCredentialScope("acm")).thenReturn("acm");
            ApiGatewayIntegrationAuthorizer authorizer = new ApiGatewayIntegrationAuthorizer(config,
                    mock(ServiceCallAuthorizer.class), new ServiceRoleAuthorizer(config, iam, evaluator, assume,
                            NoResourceKeys.resolver()),
                    access, sessions, catalog, new RegionResolver(REGION, ACCOUNT));
            ObjectNode request = JacksonConfig.jsonMapper().createObjectNode()
                    .put("DomainName", "example.test").put("ValidationMethod", "DNS");
            request.putArray("Tags").addObject().put("Key", "Purpose").put("Value", tagValue);
            assertEquals("*", resources.requestChecks("acm:RequestCertificate", request,
                    "aws", REGION, ACCOUNT, new PassedRoleLookups(null, List.of())).getFirst().resource());
            assertEquals(List.of(tagValue), resources.requestChecks("acm:RequestCertificate", request,
                    "aws", REGION, ACCOUNT, new PassedRoleLookups(null,
                            List.of())).getFirst().context().get("aws:RequestTag/Purpose"));

            assertEquals(allowed, authorizer.serviceRequestRefusal(role.getArn(), "acm", "RequestCertificate",
                    SentRequest.json(request), REGION,
                    "arn:aws:execute-api:us-east-1:" + ACCOUNT + ":api/prod/POST/certificate",
                    ACCOUNT).isEmpty());

            ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
            verify(iam, atLeastOnce()).resolveCallerContext(key.capture(), any(Instant.class));
            assertFalse(key.getAllValues().isEmpty());
            AccountAwareStorageBackend<SessionCredential> stored = factory.create(
                    "iam", "iam-sessions.json", new TypeReference<>() {});
            for (String issuedKey : key.getAllValues()) {
                assertTrue(iam.resolveCallerArns(issuedKey).isEmpty());
                assertTrue(stored.getForAccount(ACCOUNT, issuedKey).isEmpty());
                verify(iam).unregisterSession(ACCOUNT, issuedKey);
            }
        } finally {
            factory.shutdownAll();
        }
    }
}
