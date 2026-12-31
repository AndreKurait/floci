package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.services.dsql.DsqlPrincipals;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DsqlEndpointTest {

    private static final String HOST = "abcdefghijklmnopqrstuvwxyz.dsql.us-east-1.on.aws";
    private static final String ACCOUNT = "111122223333";

    private final MutableClock clock = new MutableClock();
    private final IamService iamService = mock(IamService.class);
    private final IamAuthTokenAuthorizer authorizer = mock(IamAuthTokenAuthorizer.class);
    private final DsqlPrincipals principals = mock(DsqlPrincipals.class);
    private DsqlEndpoint endpoint;

    @BeforeEach
    void createEndpoint() {
        endpoint = new DsqlEndpoint(mock(DsqlTlsCertificates.class), iamService, authorizer, principals,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), clock);
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.stop();
    }

    /**
     * Ending a session waits for its client to take what it is sent, so the check of a session whose
     * client stopped reading can block; another session's check due with it still runs on time.
     */
    @Test
    void aCheckThatBlocksHoldsBackNoOtherCheck() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch otherRan = new CountDownLatch(1);
        try {
            endpoint.schedule(clock.instant(), () -> {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // Stopping the endpoint interrupts the check, which then ends as a blocked write would.
                    Thread.currentThread().interrupt();
                }
            });
            endpoint.schedule(clock.instant(), otherRan::countDown);

            assertTrue(otherRan.await(10, TimeUnit.SECONDS), "the second check must not wait for the first");
        } finally {
            release.countDown();
        }
    }

    /** The session is alive while its token is checked and has ended when the endpoint asks who connects. */
    @Test
    @ResourceLock(ParallelLocks.PORTS)
    void aSessionThatEndsWhileItSignsInIsNotTheAccountsRoot() throws Exception {
        String token = tokenOfASession();
        assertTrue(endpoint.admit(token, "admin", HOST, "127.0.0.1").allowed());

        when(iamService.sessionEnded("ASIAENDED")).thenReturn(true);

        DsqlEndpoint.Admission admission = endpoint.admit(token, "admin", HOST, "127.0.0.1");
        assertFalse(admission.allowed());
        assertNull(admission.hint());
    }

    /** The hint names who was denied, so a session that has ended by then is refused without one. */
    @Test
    @ResourceLock(ParallelLocks.PORTS)
    void aDeniedSessionThatHasEndedSinceIsRefusedWithoutAHint() throws Exception {
        String token = tokenOfASession();
        String denied = "with " + PolicyType.RESOURCE_BASED_POLICY.explicitDeny();
        when(authorizer.refusal(any(), any(), any(), any())).thenReturn(Optional.of(denied));
        when(principals.callerOf("ASIAENDED"))
                .thenReturn(IamService.CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":root", ACCOUNT))
                .thenThrow(new AwsException("ExpiredTokenException", "expired", 403));
        DsqlEndpoint.Admission named = endpoint.admit(token, "admin", HOST, "127.0.0.1");
        assertTrue(named.hint().contains("arn:aws:iam::" + ACCOUNT + ":root"), named.hint());

        DsqlEndpoint.Admission ended = endpoint.admit(token, "admin", HOST, "127.0.0.1");

        assertFalse(ended.allowed());
        assertEquals(named.state(), ended.state());
        assertNull(ended.hint());
    }

    /** A sign-in token for a cluster this endpoint serves, signed with a session's credentials. */
    private String tokenOfASession() throws Exception {
        DsqlCluster cluster = new DsqlCluster();
        cluster.setEndpoint(HOST);
        cluster.setArn("arn:aws:dsql:us-east-1:" + ACCOUNT + ":cluster/abcdefghijklmnopqrstuvwxyz");
        cluster.setRegion("us-east-1");
        cluster.setAccountId(ACCOUNT);
        endpoint.register(cluster, new DsqlDatabases.Backend("127.0.0.1", 1, "postgres", "dbowner", null,
                RoleNames.IDENTITY, BackendCredentials.TRUST));
        when(iamService.findSecretKeyInAnyAccount("ASIAENDED", "token"))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("secret", null)));
        return SigV4TokenTestHelper.createDsqlToken(HOST, "us-east-1", "DbConnectAdmin", "ASIAENDED", "secret",
                Instant.now(), 900, "token");
    }
}
