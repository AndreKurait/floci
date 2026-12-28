package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.batch.BatchJobRoleCredentials.JobCredentials;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsCredentialsProxy;
import io.floci.aws.services.ecs.container.EcsRoleTrust;
import io.floci.aws.services.ecs.container.EcsTaskLinkLocalAddresses;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentialsServer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.ServiceRoleAuthorizers;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The session of a job's role against a real {@link IamService}: whom STS answers for it, and who gets none. */
class BatchJobRoleCredentialsTest {

    private static final String ACCOUNT = "123456789012";
    private static final String RUN = "batch-job-1-1";
    private static final String CALLER = "arn:aws:sts::" + ACCOUNT + ":assumed-role/job-role/job-1";
    private static final Optional<String> NETWORK = Optional.of("jobs");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final EcsCredentialsProxy proxy = mock(EcsCredentialsProxy.class);
    private final EcsTaskLinkLocalAddresses addresses = new EcsTaskLinkLocalAddresses();
    private IamService iam;
    private EcsTaskRoleCredentials sessions;
    private BatchJobRoleCredentials credentials;

    @BeforeEach
    void setUp() {
        iam = IamServiceTestHelper.iamServiceWithUserPolicy("key", "secret", "submitter", "{}");
        when(config.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(21600L);
        sessions = new EcsTaskRoleCredentials(iam, config);
        EcsTaskRoleCredentialsServer server = mock(EcsTaskRoleCredentialsServer.class);
        when(server.start()).thenReturn(CompletableFuture.completedFuture(null));
        credentials = new BatchJobRoleCredentials(config, sessions,
                new ContainerCredentialsEndpoint(server, proxy, addresses),
                new EcsRoleTrust(ServiceRoleAuthorizers.over(config, iam)));
    }

    @Test
    void aJobsCallerIsItsRoleUntilTheAttemptEnds() {
        JobCredentials handed = credentials.provision(job(), RUN, role("job-role", "ecs-tasks", ""), NETWORK);

        String path = handed.env().get(ContainerCredentialsEndpoint.RELATIVE_URI);
        assertEquals(1, handed.env().size());
        String key = sessions.resolveByPath(path, Instant.now()).orElseThrow().getAccessKeyId();
        assertEquals(Optional.of(CALLER), iam.resolveCallerArn(key));
        assertEquals(Optional.of(RUN), addresses.holderOf(handed.linkLocalAddress()));
        verify(proxy).ensureProxyOn("jobs");

        credentials.revoke(RUN);
        credentials.releaseAddress(RUN);

        assertTrue(sessions.resolveByPath(path, Instant.now()).isEmpty());
        assertTrue(iam.resolveCallerArn(key).isEmpty());
        assertTrue(addresses.holderOf(handed.linkLocalAddress()).isEmpty());
    }

    @Test
    void onTheDefaultBridgeTheSessionIsHandedAsKeys() {
        JobCredentials handed = credentials.provision(job(), RUN, role("job-role", "ecs-tasks", ""),
                Optional.empty());

        assertEquals(Optional.of(CALLER), iam.resolveCallerArn(handed.env().get("AWS_ACCESS_KEY_ID")));
        assertNull(handed.linkLocalAddress());
        verify(proxy, never()).ensureProxyOn(any());
    }

    @Test
    void aJobWithoutAJobRoleHasNone() {
        assertEquals(JobCredentials.NONE, credentials.provision(job(), RUN, null, NETWORK));
        assertEquals(JobCredentials.NONE, credentials.provision(job(), RUN, " ", NETWORK));
    }

    /** The condition is the one the Amazon ECS guide has in the trust policy of a task role. */
    @Test
    void underEnforcementARoleIsHandedWhoseTrustIsWrittenAsTheGuideHasIt() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        String condition = """
                ,"Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:ecs:%s:123456789012:*"},
                              "StringEquals":{"aws:SourceAccount":"123456789012"}}""";

        assertEquals(1, credentials.provision(job(), RUN, role("job-role", "ecs-tasks",
                condition.formatted("us-east-1")), NETWORK).env().size());
        assertRefused(role("elsewhere", "ecs-tasks", condition.formatted("us-west-2")));
    }

    @Test
    void underEnforcementARoleThatCannotBeAssumedFailsTheAttempt() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        assertRefused(role("instance", "ec2", ""));
        assertRefused("arn:aws:iam::" + ACCOUNT + ":role/missing");
        assertRefused("arn:aws:iam::444455556666:role/job-role");
        verify(proxy, never()).ensureProxyOn(any());
    }

    @Test
    void withEnforcementOffOnlyAMissingRoleIsNotHanded() {
        assertEquals(JobCredentials.NONE,
                credentials.provision(job(), RUN, "arn:aws:iam::" + ACCOUNT + ":role/missing", NETWORK));
        assertEquals(1, credentials.provision(job(), RUN, role("instance", "ec2", ""), NETWORK).env().size());
    }

    @Test
    void aSessionIsRenewedOnlyWhileTheRoleTrustsTheTask() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        String path = credentials.provision(job(), RUN, role("job-role", "ecs-tasks", ""), NETWORK).env()
                .get(ContainerCredentialsEndpoint.RELATIVE_URI);
        Instant start = Instant.now();
        SessionCredential first = sessions.resolveByPath(path, start).orElseThrow();
        SessionCredential second = sessions.resolveByPath(path, start.plusSeconds(21500)).orElseThrow();
        assertNotEquals(first.getAccessKeyId(), second.getAccessKeyId());

        iam.updateAssumeRolePolicy("job-role", trust("ec2", ""));

        assertEquals(second.getAccessKeyId(),
                sessions.resolveByPath(path, start.plusSeconds(43000)).orElseThrow().getAccessKeyId());
        assertTrue(sessions.resolveByPath(path, start.plusSeconds(43200)).isEmpty());
    }

    private void assertRefused(String role) {
        AwsException refused = assertThrows(AwsException.class,
                () -> credentials.provision(job(), RUN, role, NETWORK));
        assertTrue(refused.getMessage().startsWith("ECS was unable to assume the role '" + role
                + "' that was provided for this task."), refused.getMessage());
    }

    private String role(String name, String service, String condition) {
        return iam.createRole(name, "/", trust(service, condition), null, 3600, null).getArn();
    }

    private static String trust(String service, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                 "Principal":{"Service":"%s.amazonaws.com"}%s}]}""".formatted(service, condition);
    }

    private static BatchJob job() {
        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobArn("arn:aws:batch:us-east-1:" + ACCOUNT + ":job/job-1");
        return job;
    }
}
