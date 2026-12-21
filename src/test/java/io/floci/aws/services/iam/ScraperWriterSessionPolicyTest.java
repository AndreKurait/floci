package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.ScraperCollectorManager;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An AMP scraper's writer session, issued as its collector issues it, decided by a real {@link IamService} and
 * {@link IamPolicyEvaluator}: the role may do anything in AMP, and the session only {@code aps:RemoteWrite} on the
 * scraper's workspace.
 */
class ScraperWriterSessionPolicyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String WORKSPACE = "arn:aws:aps:us-east-1:" + ACCOUNT + ":workspace/ws-scraped";
    private static final String OTHER_WORKSPACE = "arn:aws:aps:us-east-1:" + ACCOUNT + ":workspace/ws-other";
    private static final String SCRAPER = "arn:aws:aps:us-east-1:" + ACCOUNT + ":scraper/s-1";
    private static final String ALL_OF_AMP = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"aps:*","Resource":"*"}]}
            """;

    private final Clock clock = mock(Clock.class);
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
    private IamService iamService;
    private EcsTaskRoleCredentials sessions;
    private String roleArn;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        iamService = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, clock);
        roleArn = iamService.createRole("scraper-writer", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null).getArn();
        iamService.putRolePolicy("scraper-writer", "all-of-amp", ALL_OF_AMP);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(21600L);
        sessions = new EcsTaskRoleCredentials(iamService, config);
    }

    @Test
    void theWriterSessionMayRemoteWriteItsScrapersWorkspaceAndNothingElse() {
        Instant now = clock.instant();
        SessionCredential writer = writerSession(now);

        CallerContext caller = iamService.resolveCallerContext(writer.getAccessKeyId(), now);

        assertEquals(Decision.ALLOW, decide(caller, "aps:RemoteWrite", WORKSPACE));
        assertEquals(Decision.DENY, decide(caller, "aps:RemoteWrite", OTHER_WORKSPACE));
        assertEquals(Decision.DENY, decide(caller, "aps:QueryMetrics", WORKSPACE));
    }

    @Test
    void aRenewedWriterSessionKeepsItsSessionPolicy() {
        Instant now = clock.instant();
        String path = sessions.issue(SCRAPER + "#writer", roleArn, ACCOUNT, "s-1",
                ScraperCollectorManager.remoteWriteOnly(WORKSPACE), now).orElseThrow();
        SessionCredential first = sessions.resolveByPath(path, now).orElseThrow();
        Instant nearExpiry = first.getExpiration().minusSeconds(60);
        when(clock.instant()).thenReturn(nearExpiry);

        SessionCredential renewed = sessions.resolveByPath(path, nearExpiry).orElseThrow();

        assertNotEquals(first.getAccessKeyId(), renewed.getAccessKeyId());
        CallerContext caller = iamService.resolveCallerContext(renewed.getAccessKeyId(), nearExpiry);
        assertEquals(Decision.ALLOW, decide(caller, "aps:RemoteWrite", WORKSPACE));
        assertEquals(Decision.DENY, decide(caller, "aps:QueryMetrics", WORKSPACE));
    }

    @Test
    void aSessionIssuedWithoutASessionPolicyActsAsItsRole() {
        Instant now = clock.instant();
        String path = sessions.issue(SCRAPER + "#source", roleArn, ACCOUNT, "s-1", now).orElseThrow();
        SessionCredential session = sessions.resolveByPath(path, now).orElseThrow();

        CallerContext caller = iamService.resolveCallerContext(session.getAccessKeyId(), now);

        assertNull(session.getSessionPolicyDocument());
        assertEquals(Decision.ALLOW, decide(caller, "aps:RemoteWrite", OTHER_WORKSPACE));
        assertEquals(Decision.ALLOW, decide(caller, "aps:QueryMetrics", WORKSPACE));
    }

    /** As the collector's writer role reads it: issued with the session policy, then resolved by its path. */
    private SessionCredential writerSession(Instant now) {
        String path = sessions.issue(SCRAPER + "#writer", roleArn, ACCOUNT, "s-1",
                ScraperCollectorManager.remoteWriteOnly(WORKSPACE), now).orElseThrow();
        return sessions.resolveByPath(path, now).orElseThrow();
    }

    private Decision decide(CallerContext caller, String action, String resource) {
        return evaluator.evaluate(caller, List.of(), action, resource, Map.of());
    }
}
