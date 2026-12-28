package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigateway.StageResponseCache.CachedResponse;
import io.floci.aws.services.apigateway.StageResponseCache.Key;
import io.floci.aws.services.apigateway.model.GatewayResponseType;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * What a closed account leaves in the API Gateway service's memory goes with the account; other accounts and the
 * default account keep theirs.
 */
class ApiGatewayServiceAccountPurgeTest {

    private static final String DEFAULT = "000000000000";
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final Key KEY = new Key("namespace", List.of());
    private static final CachedResponse RESPONSE = new CachedResponse(200, "{}", Map.of(), Long.MAX_VALUE);

    private final AtomicReference<String> account = new AtomicReference<>(DEFAULT);
    private final ApiGatewayService service = newService();

    /** One account's plan with a throttle of a single call and an API with a cached stage, in one Region. */
    private record Seeded(String region, String planId, String keyId, String apiId) { }

    @SuppressWarnings("unchecked")
    private ApiGatewayService newService() {
        Instance<RequestContext> contexts = mock(Instance.class);
        RequestContext context = mock(RequestContext.class);
        when(contexts.get()).thenReturn(context);
        when(context.getAccountId()).thenAnswer(call -> account.get());
        RegionResolver resolver = spy(new RegionResolver(REGION, DEFAULT));
        doAnswer(call -> account.get()).when(resolver).getAccountId();
        InMemoryStorageFactory factory = new InMemoryStorageFactory(DEFAULT, contexts);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ManualClock clock = new ManualClock(Instant.parse("2026-11-06T10:00:00Z"));
        return new ApiGatewayService(factory, config, mock(TlsCertificateManager.class), resolver,
                new ApiGatewayV2Service(factory, config, resolver),
                new ApiGatewayClientCertificateService(factory, null, clock), clock);
    }

    /** The account's plan, key and API in the Region, with the plan's only call used and one response cached. */
    private Seeded seed(String accountId, String region) {
        account.set(accountId);
        String planId = service.createUsagePlan(region, Map.of("name", "metered",
                "throttle", Map.of("burstLimit", 1, "rateLimit", 0.0))).getId();
        String keyId = service.createApiKey(region, Map.of("name", "key", "enabled", true)).getId();
        service.createUsagePlanKey(region, planId, Map.of("keyId", keyId, "keyType", "API_KEY"));
        assertNull(service.meterApiKeyCall(region, planId, keyId));
        assertEquals(GatewayResponseType.THROTTLED, service.meterApiKeyCall(region, planId, keyId));

        String apiId = service.createRestApi(region, Map.of("name", "cache")).getId();
        String rootId = service.getResources(region, apiId).get(0).getId();
        service.putMethod(region, apiId, rootId, "GET", Map.of("authorizationType", "NONE"));
        service.putIntegration(region, apiId, rootId, "GET", Map.of("type", "MOCK"));
        service.createDeployment(region, apiId, Map.of("stageName", "test", "cacheClusterEnabled", true,
                "cacheClusterSize", "0.5"));
        service.stageWithResponseCache(region, apiId, "test").responseCache().put(KEY, RESPONSE);
        return new Seeded(region, planId, keyId, apiId);
    }

    /** Whether the plan's bucket still holds no call, as the account that owns it. */
    private boolean throttled(String accountId, Seeded seeded) {
        account.set(accountId);
        return service.meterApiKeyCall(seeded.region(), seeded.planId(), seeded.keyId())
                == GatewayResponseType.THROTTLED;
    }

    private boolean cached(String accountId, Seeded seeded) {
        account.set(accountId);
        return service.stageWithResponseCache(seeded.region(), seeded.apiId(), "test").responseCache()
                .containsKey(KEY);
    }

    @Test
    void throttleBucketsOfTheClosedAccountInEveryRegionAreForgottenWhileOthersKeepTheirs() {
        Seeded closed = seed(CLOSED, REGION);
        Seeded closedElsewhere = seed(CLOSED, OTHER_REGION);
        Seeded other = seed(OTHER, REGION);
        Seeded standard = seed(DEFAULT, REGION);

        service.purgeAccount(CLOSED);

        assertFalse(throttled(CLOSED, closed));
        assertFalse(throttled(CLOSED, closedElsewhere));
        assertTrue(throttled(OTHER, other));
        assertTrue(throttled(DEFAULT, standard));
    }

    @Test
    void cachedResponsesOfTheClosedAccountInEveryRegionAreDroppedWhileOthersKeepTheirs() {
        Seeded closed = seed(CLOSED, REGION);
        Seeded closedElsewhere = seed(CLOSED, OTHER_REGION);
        Seeded other = seed(OTHER, REGION);
        Seeded standard = seed(DEFAULT, REGION);
        assertTrue(cached(CLOSED, closed));
        assertTrue(cached(CLOSED, closedElsewhere));

        service.purgeAccount(CLOSED);

        assertFalse(cached(CLOSED, closed));
        assertFalse(cached(CLOSED, closedElsewhere));
        assertTrue(cached(OTHER, other));
        assertTrue(cached(DEFAULT, standard));
    }

    @Test
    void unknownAccountAndRepeatLeaveEverythingAlone() {
        Seeded other = seed(OTHER, REGION);
        Seeded standard = seed(DEFAULT, REGION);

        service.purgeAccount("999999999999");
        service.purgeAccount(CLOSED);
        service.purgeAccount(CLOSED);

        assertTrue(throttled(OTHER, other));
        assertTrue(throttled(DEFAULT, standard));
        assertTrue(cached(OTHER, other));
        assertTrue(cached(DEFAULT, standard));
    }

    @Test
    void newAccountWithTheSameIdStartsWithAFullBucketAndAnEmptyCache() {
        Seeded closed = seed(CLOSED, REGION);

        service.purgeAccount(CLOSED);

        assertFalse(cached(CLOSED, closed));
        // A full bucket holds its single call again, and the cache takes a response as before.
        assertFalse(throttled(CLOSED, closed));
        assertTrue(throttled(CLOSED, closed));
        service.stageWithResponseCache(REGION, closed.apiId(), "test").responseCache().put(KEY, RESPONSE);
        assertTrue(cached(CLOSED, closed));
    }
}
