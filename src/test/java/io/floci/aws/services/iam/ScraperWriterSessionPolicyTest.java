package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.ScraperCollectorManager;
import io.floci.aws.services.aps.model.Scraper;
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
 * An AMP scraper's writer session, issued and renewed by its collector's own code, decided by a real
 * {@link IamService} and {@link IamPolicyEvaluator}: the role may do anything in AMP, and the session only
 * {@code aps:RemoteWrite} on the scraper's workspace, or, for a scraper writing to a CloudWatch dataset, only
 * {@code cloudwatch:PutMetricData}.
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
        SessionCredential first = writerSession(now);
        Instant nearExpiry = first.getExpiration().minusSeconds(60);
        when(clock.instant()).thenReturn(nearExpiry);

        SessionCredential renewed = writerSession(nearExpiry);

        assertNotEquals(first.getAccessKeyId(), renewed.getAccessKeyId());
        CallerContext caller = iamService.resolveCallerContext(renewed.getAccessKeyId(), nearExpiry);
        assertEquals(Decision.ALLOW, decide(caller, "aps:RemoteWrite", WORKSPACE));
        assertEquals(Decision.DENY, decide(caller, "aps:QueryMetrics", WORKSPACE));
    }

    @Test
    void aCloudWatchCollectorsWriterSessionMayPutMetricDataAndNothingElse() {
        iamService.putRolePolicy("scraper-writer", "all-of-cloudwatch", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"cloudwatch:*","Resource":"*"}]}
                """);
        Instant now = clock.instant();
        SessionCredential first = writerSession(true, now);
        Instant nearExpiry = first.getExpiration().minusSeconds(60);
        when(clock.instant()).thenReturn(nearExpiry);
        SessionCredential renewed = writerSession(true, nearExpiry);

        assertNotEquals(first.getAccessKeyId(), renewed.getAccessKeyId());
        for (SessionCredential writer : List.of(first, renewed)) {
            CallerContext caller = iamService.resolveCallerContext(writer.getAccessKeyId(), nearExpiry);
            // The CloudWatch OTLP endpoint's request, as Floci checks it.
            assertEquals(Decision.ALLOW, decide(caller, "cloudwatch:PutMetricData", "*"));
            assertEquals(Decision.DENY, decide(caller, "cloudwatch:GetMetricData", "*"));
            assertEquals(Decision.DENY, decide(caller, "cloudwatch:DeleteAlarms", "*"));
            assertEquals(Decision.DENY, decide(caller, "aps:RemoteWrite", WORKSPACE));
        }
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

    /** The writer session of scraper s-1, writing to the workspace as the role, as its collector reads it. */
    private SessionCredential writerSession(Instant now) {
        return ScraperCollectorManager.writerSession(sessions, scraper(), roleArn, WORKSPACE, ACCOUNT, now)
                .orElseThrow();
    }

    /** As {@link #writerSession(Instant)}, of a collector writing to a CloudWatch dataset where {@code cloudWatch}. */
    private SessionCredential writerSession(boolean cloudWatch, Instant now) {
        return ScraperCollectorManager.writerSession(sessions, scraper(), roleArn, cloudWatch, "", ACCOUNT, now)
                .orElseThrow();
    }

    private Scraper scraper() {
        Scraper scraper = new Scraper();
        scraper.setScraperId("s-1");
        scraper.setArn(SCRAPER);
        scraper.setRoleArn(roleArn);
        return scraper;
    }

    private Decision decide(CallerContext caller, String action, String resource) {
        return evaluator.evaluate(caller, List.of(), action, resource, Map.of());
    }
}
