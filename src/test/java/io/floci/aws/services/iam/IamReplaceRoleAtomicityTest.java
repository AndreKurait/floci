package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Replacing a service role's policies is one write: while the store is still taking it, a reader sees the whole old
 * role, and afterwards the whole new one, never the new attachments with the old boundary.
 */
class IamReplaceRoleAtomicityTest {
    private static final String ACCOUNT = "000000000000";

    private final AtomicBoolean hold = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private IamService iam;
    private String roleId;
    private String first;
    private String second;
    private String boundary;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, IamRole> roles = new InMemoryStorage<>() {
            @Override
            public void put(String key, IamRole value) {
                if (hold.getAndSet(false)) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS), "the held write was never released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                super.put(key, value);
            }
        };
        iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), roles, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), false);
        roleId = iam.createRole("worker", "/", EMPTY_POLICY_DOCUMENT, null, 3600, Map.of()).getRoleId();
        first = iam.createPolicy("first", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        second = iam.createPolicy("second", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        boundary = iam.createPolicy("boundary", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        iam.replaceRolePolicies("worker", roleId, List.of(first), Map.of("old", policyDocument("old")), boundary, 3600);
    }

    @Test
    void aReaderSeesTheWholeOldRoleWhileTheReplacementIsBeingStoredAndTheWholeNewOneAfter() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            hold.set(true);
            Future<?> replacement = pool.submit(() -> iam.replaceRolePolicies("worker", roleId, List.of(second),
                    Map.of("new", policyDocument("new")), null, 7200));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the replacement never reached the store");

            IamRole during = iam.getRole("worker");
            assertEquals(List.of(first), during.getAttachedPolicyArns());
            assertEquals(Map.of("old", policyDocument("old")), during.getInlinePolicies());
            assertEquals(boundary, during.getPermissionsBoundaryArn());
            assertEquals(3600, during.getMaxSessionDuration());

            release.countDown();
            replacement.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        IamRole after = iam.getRole("worker");
        assertEquals(List.of(second), after.getAttachedPolicyArns());
        assertEquals(Map.of("new", policyDocument("new")), after.getInlinePolicies());
        assertNull(after.getPermissionsBoundaryArn());
        assertEquals(7200, after.getMaxSessionDuration());
    }
}
