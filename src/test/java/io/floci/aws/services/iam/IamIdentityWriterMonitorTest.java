package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every writer of a user, role or managed policy takes the lock the policy writers take, so none of them can store a
 * policy change that is still being committed. A policy write is held inside the store; the other write must wait
 * behind it, and when both finish the record holds both changes.
 */
class IamIdentityWriterMonitorTest {
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "team";
    private static final String USER = "alice";
    private static final String ROLE = "worker";

    enum Writer { TAG_USER, UNTAG_USER, ADD_TO_GROUP, REMOVE_FROM_GROUP, TAG_ROLE, UNTAG_ROLE, TAG_POLICY, UNTAG_POLICY }

    private final AtomicReference<String> armed = new AtomicReference<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private IamService iam;
    private String policyArn;

    private final class Gate<V> extends InMemoryStorage<String, V> {
        private final String name;

        private Gate(String name) {
            this.name = name;
        }

        @Override
        public void put(String key, V value) {
            if (armed.compareAndSet(name, null)) {
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "the gated write was never released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            super.put(key, value);
        }
    }

    @BeforeEach
    void setUp() {
        iam = new IamService(new Gate<IamUser>("users"), new InMemoryStorage<>(), new Gate<IamRole>("roles"),
                new Gate<IamPolicy>("policies"), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false);
        iam.createUser(USER, "/");
        iam.createGroup(GROUP, "/");
        iam.createGroup("team2", "/");
        iam.createRole(ROLE, "/", EMPTY_POLICY_DOCUMENT, null, 3600, Map.of());
        policyArn = iam.createPolicy("managed", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        iam.tagUser(USER, Map.of("env", "prod"));
        iam.tagRole(ROLE, Map.of("env", "prod"));
        iam.tagPolicy(policyArn, Map.of("env", "prod"));
        iam.addUserToGroup(GROUP, USER);
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriterWaitsForAPolicyWriteInFlight(Writer writer) throws Exception {
        String store = switch (writer) {
            case TAG_USER, UNTAG_USER, ADD_TO_GROUP, REMOVE_FROM_GROUP -> "users";
            case TAG_ROLE, UNTAG_ROLE -> "roles";
            case TAG_POLICY, UNTAG_POLICY -> "policies";
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(store);
            Future<?> policyWrite = pool.submit(() -> {
                switch (store) {
                    case "users" -> iam.attachUserPolicy(USER, policyArn);
                    case "roles" -> iam.attachRolePolicy(ROLE, policyArn);
                    default -> iam.createPolicyVersion(policyArn, IDENTITY_POLICY, true);
                }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the policy write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case TAG_USER -> iam.tagUser(USER, Map.of("owner", "ops"));
                    case UNTAG_USER -> iam.untagUser(USER, List.of("env"));
                    case ADD_TO_GROUP -> iam.addUserToGroup("team2", USER);
                    case REMOVE_FROM_GROUP -> iam.removeUserFromGroup(GROUP, USER);
                    case TAG_ROLE -> iam.tagRole(ROLE, Map.of("owner", "ops"));
                    case UNTAG_ROLE -> iam.untagRole(ROLE, List.of("env"));
                    case TAG_POLICY -> iam.tagPolicy(policyArn, Map.of("owner", "ops"));
                    case UNTAG_POLICY -> iam.untagPolicy(policyArn, List.of("env"));
                }
            });
            awaitBlockedOrDone(thread, write);
            assertFalse(write.isDone(), writer + " ran while a policy write was in flight");

            release.countDown();
            policyWrite.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        switch (writer) {
            case TAG_USER -> assertEquals(Map.of("env", "prod", "owner", "ops"), iam.getUser(USER).getTags());
            case UNTAG_USER -> assertEquals(Map.of(), iam.getUser(USER).getTags());
            case ADD_TO_GROUP -> assertEquals(List.of(GROUP, "team2"), iam.getUser(USER).getGroupNames());
            case REMOVE_FROM_GROUP -> assertEquals(List.of(), iam.getUser(USER).getGroupNames());
            case TAG_ROLE -> assertEquals(Map.of("env", "prod", "owner", "ops"), iam.getRole(ROLE).getTags());
            case UNTAG_ROLE -> assertEquals(Map.of(), iam.getRole(ROLE).getTags());
            case TAG_POLICY -> assertEquals(Map.of("env", "prod", "owner", "ops"), iam.getPolicy(policyArn).getTags());
            case UNTAG_POLICY -> assertEquals(Map.of(), iam.getPolicy(policyArn).getTags());
        }
        if ("users".equals(store)) {
            assertTrue(iam.getUser(USER).getAttachedPolicyArns().contains(policyArn));
        } else if ("roles".equals(store)) {
            assertTrue(iam.getRole(ROLE).getAttachedPolicyArns().contains(policyArn));
        }
    }
}
