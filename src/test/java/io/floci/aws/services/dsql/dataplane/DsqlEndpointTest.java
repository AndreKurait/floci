package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.services.dsql.DsqlPrincipals;
import io.floci.aws.services.dsql.model.DsqlCluster;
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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DsqlEndpointTest {

    private final MutableClock clock = new MutableClock();
    private final IamService iamService = mock(IamService.class);
    private DsqlEndpoint endpoint;

    @BeforeEach
    void createEndpoint() {
        endpoint = new DsqlEndpoint(mock(DsqlTlsCertificates.class), iamService,
                mock(IamAuthTokenAuthorizer.class), mock(DsqlPrincipals.class),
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
        String host = "abcdefghijklmnopqrstuvwxyz.dsql.us-east-1.on.aws";
        String account = "111122223333";
        DsqlCluster cluster = new DsqlCluster();
        cluster.setEndpoint(host);
        cluster.setArn("arn:aws:dsql:us-east-1:" + account + ":cluster/abcdefghijklmnopqrstuvwxyz");
        cluster.setRegion("us-east-1");
        cluster.setAccountId(account);
        endpoint.register(cluster, new DsqlDatabases.Backend("127.0.0.1", 1, "postgres", "dbowner", null,
                RoleNames.IDENTITY, BackendCredentials.TRUST));
        when(iamService.findSecretKeyInAnyAccount("ASIAENDED", "token"))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("secret", null)));
        String token = SigV4TokenTestHelper.createDsqlToken(host, "us-east-1", "DbConnectAdmin", "ASIAENDED", "secret",
                Instant.now(), 900, "token");
        assertTrue(endpoint.admit(token, "admin", host, "127.0.0.1").allowed());

        when(iamService.sessionEnded("ASIAENDED")).thenReturn(true);

        DsqlEndpoint.Admission admission = endpoint.admit(token, "admin", host, "127.0.0.1");
        assertFalse(admission.allowed());
        assertNull(admission.hint());
    }
}
