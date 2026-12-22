package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An account's root, whose own policies allow everything in its account, is still refused by an explicit deny in the
 * resource's own policy when a handler checks it as a signed caller ({@link IamEnforcementFilter#signedCallerRefusal}):
 * "An explicit deny in any of these policies overrides the allow", the account root included. Decided by the real
 * evaluator, with no service control policy, the case where the filter would otherwise let a root key act unchecked.
 */
class IamEnforcementFilterRootResourceDenyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String METHOD_ARN = "arn:aws:execute-api:us-east-1:000000000000:abc123/v1/GET/open";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20261221/us-east-1/execute-api/aws4_request, SignedHeaders=host, Signature=abc";

    @ParameterizedTest
    @ValueSource(strings = {"Deny", "Allow"})
    void anExplicitResourcePolicyDenyRefusesTheAccountRoot(String effect) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":"*",
                  "Action":"execute-api:Invoke","Resource":"arn:aws:execute-api:us-east-1:000000000000:abc123/*"}]}"""
                .formatted(effect);
        Optional<IamEnforcementFilter.CallerRefusal> refusal = filterWhoseResourcePolicy(policy)
                .signedCallerRefusal(AUTHORIZATION, "execute-api:Invoke", METHOD_ARN, Map.of());

        assertEquals("Deny".equals(effect), refusal.isPresent());
        if (refusal.isPresent()) {
            assertEquals("arn:aws:iam::" + ACCOUNT + ":root", refusal.get().callerArn());
            assertTrue(refusal.get().message().contains("with an explicit deny in a resource-based policy"),
                    refusal.get().message());
            AwsException thrown = assertThrows(AwsException.class, () -> filterWhoseResourcePolicy(policy)
                    .authorizeSignedCaller(AUTHORIZATION, "execute-api:Invoke", METHOD_ARN, Map.of()));
            assertEquals(403, thrown.getHttpStatus());
        }
    }

    /** A filter whose one resource has {@code document} as its policy, owned by the root's own account. */
    @SuppressWarnings("unchecked")
    private static IamEnforcementFilter filterWhoseResourcePolicy(String document) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.partitions()).thenReturn(mock(EmulatorConfig.PartitionsConfig.class));
        when(config.services()).thenReturn(services);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        AccountResolver accountResolver = mock(AccountResolver.class);
        when(accountResolver.extractAccessKeyId(anyString())).thenReturn(ACCOUNT);
        when(accountResolver.resolve(anyString())).thenReturn(ACCOUNT);
        IamService iamService = mock(IamService.class);
        // No service control policy limits the root: the case the root's own check has to cover.
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        ResourcePolicyProvider provider = (scope, arn) ->
                List.of(new ResourcePolicyProvider.ResourcePolicy(document, ACCOUNT, false));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.isUnsatisfied()).thenReturn(false);
        when(providers.iterator()).thenAnswer(call -> List.of(provider).iterator());
        return new IamEnforcementFilter(config, accountResolver, iamService,
                new IamPolicyEvaluator(new ObjectMapper()), mock(IamActionRegistry.class),
                new AwsQueryServiceResolver(catalog), mock(ResourceArnBuilder.class), requestContext, conditions,
                mock(CloudTrailService.class), mock(CurrentVertxRequest.class), catalog,
                mock(SessionAccountLookup.class), providers, null, Clock.systemUTC(), null, null, null);
    }
}
