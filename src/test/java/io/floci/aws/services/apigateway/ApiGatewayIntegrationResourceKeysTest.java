package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.common.StoredResourceArns;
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
import io.floci.aws.testing.ServiceRoleAuthorizers;
import io.floci.aws.testing.StorageFactories;
import io.floci.aws.testing.StoredResourceKeys;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The call an integration makes as its role is decided with the condition keys the target resource gives the same call
 * made directly, whether the role's session is evaluated or only its policies: a Deny on a tag of the target refuses
 * the call, and an Allow on a tag allows it only where the target carries it.
 */
class ApiGatewayIntegrationResourceKeysTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String FUNCTION = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:orders";
    private static final String SOURCE = "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":api/prod/POST/orders";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow",
            "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"sts:AssumeRole"}}
            """;
    private static final String DENY_PROD = """
            {"Version":"2012-10-17","Statement":[
            {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"},
            {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*",
            "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}]}
            """;
    private static final String ALLOW_DEV = """
            {"Version":"2012-10-17","Statement":[
            {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
            "Condition":{"StringEquals":{"aws:ResourceTag/env":"dev"}}}]}
            """;
    private static final String ALLOW_ALL = """
            {"Version":"2012-10-17","Statement":[
            {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}
            """;

    @TempDir
    Path directory;

    private EmulatorConfig config;
    private StorageFactory factory;
    private IamService iam;
    private Clock clock;
    private IamRole role;

    @BeforeEach
    void setUp() {
        config = StorageFactories.config(directory, ACCOUNT);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        factory = StorageFactories.open(config, "memory");
        clock = Clock.fixed(Instant.parse("2026-12-11T20:00:00Z"), ZoneOffset.UTC);
        iam = new IamService(factory, config, new RegionResolver(REGION, ACCOUNT), clock);
        role = iam.createRole("integration-role", "/service-role/", TRUST, null, 3600, Map.of());
    }

    @AfterEach
    void tearDown() {
        factory.shutdownAll();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDenyOnATagOfTheTargetRefusesTheBackendCall(boolean evaluatesSessions) {
        iam.putRolePolicy("integration-role", "invoke", DENY_PROD);

        assertFalse(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of("env", "prod")))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
        assertTrue(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of("env", "dev")))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
        assertTrue(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of()))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAllowOnATagOfTheTargetAllowsTheBackendCallOnlyWhereTheTargetCarriesIt(boolean evaluatesSessions) {
        iam.putRolePolicy("integration-role", "invoke", ALLOW_DEV);

        assertTrue(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of("env", "dev")))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
        assertFalse(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of("env", "prod")))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
        assertFalse(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of()))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTargetWhoseKeysCannotBeReadRefusesTheBackendCall(boolean evaluatesSessions) {
        iam.putRolePolicy("integration-role", "invoke", ALLOW_ALL);

        assertFalse(authorizer(evaluatesSessions, StoredResourceKeys.unreadable("lambda"))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTargetWithoutTagsStillAllowsACallTheRolesPoliciesAllow(boolean evaluatesSessions) {
        iam.putRolePolicy("integration-role", "invoke", ALLOW_ALL);

        assertTrue(authorizer(evaluatesSessions, StoredResourceKeys.tagged("lambda", FUNCTION, Map.of()))
                .mayInvokeFunction(role.getArn(), FUNCTION, REGION, SOURCE, ACCOUNT, false));
    }

    /**
     * An integration authorizer over the role {@link #iam} holds and the targets {@code stored} holds. With
     * {@code evaluatesSessions} the role's registered session is evaluated, as the running server does; without it
     * only the role's policies are.
     */
    @SuppressWarnings("unchecked")
    private ApiGatewayIntegrationAuthorizer authorizer(boolean evaluatesSessions, StoredResourceArns stored) {
        IamConditionContextResolver conditions = StoredResourceKeys.resolver(ACCOUNT, REGION, stored);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(ignored -> List.<ResourcePolicyProvider>of().iterator());
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        AssumeRolePolicyEvaluator assume = new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator);
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator, providers,
                new ResourceArnBuilder(), conditions, new PassedRoleLookups(iam, List.of()));
        ServiceRoleAuthorizer serviceRoles = ServiceRoleAuthorizers.over(config, iam, conditions);
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        if (!evaluatesSessions) {
            return new ApiGatewayIntegrationAuthorizer(config, mock(ServiceCallAuthorizer.class), serviceRoles,
                    access, catalog, regions);
        }
        ServiceRoleCallAuthorizer sessions = new ServiceRoleCallAuthorizer(config, iam, assume, evaluator, providers,
                scps, conditions, clock);
        return new ApiGatewayIntegrationAuthorizer(config, mock(ServiceCallAuthorizer.class), serviceRoles, access,
                sessions, catalog, regions);
    }
}
