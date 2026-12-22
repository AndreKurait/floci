package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamPolicy;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * While default versions are created, switched and undone after a refused store write, the managed policy and its
 * permissions boundary never drop out of what IAM evaluates for a caller.
 */
class IamPolicyVersionInterleavingTest {
    private static final String ACCOUNT = "000000000000";

    @Test
    void aManagedPolicyAndABoundaryNeverDropOutWhileTheirDefaultVersionChanges() throws Exception {
        AtomicBoolean refuse = new AtomicBoolean();
        InMemoryStorage<String, IamPolicy> policies = new InMemoryStorage<>() {
            @Override
            public void put(String key, IamPolicy value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the policy store refused the write");
                }
                super.put(key, value);
            }
        };
        IamService iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                policies, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), false);
        iam.createUser("alice", "/");
        String keyId = iam.createAccessKey("alice").getAccessKeyId();
        String managed = iam.createPolicy("managed", "/", null, policyDocument("m1"), Map.of()).getArn();
        String boundary = iam.createPolicy("boundary", "/", null, policyDocument("b1"), Map.of()).getArn();
        iam.attachUserPolicy("alice", managed);
        iam.putUserPermissionsBoundary("alice", boundary);
        iam.createPolicyVersion(managed, policyDocument("m2"), false);

        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger misses = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                while (!stop.get()) {
                    IamService.HeldPolicies held = iam.heldPolicies(keyId).orElseThrow();
                    boolean managedHeld = held.identity().stream().anyMatch(policy -> managed.equals(policy.arn()));
                    if (!managedHeld || held.permissionsBoundaryArn() == null || iam.getPolicy(managed)
                            .getDefaultDocument() == null || iam.getPolicy(boundary).getDefaultDocument() == null) {
                        misses.incrementAndGet();
                    }
                }
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        reader.start();
        try {
            for (int round = 0; round < 1500; round++) {
                refuse.set(true);
                assertThrows(IllegalStateException.class,
                        () -> iam.createPolicyVersion(managed, policyDocument("refused"), true));
                assertThrows(IllegalStateException.class, () -> iam.setDefaultPolicyVersion(managed, "v2"));
                refuse.set(false);
                String created = iam.createPolicyVersion(managed, policyDocument("m3"), true).getVersionId();
                iam.setDefaultPolicyVersion(managed, "v1");
                iam.deletePolicyVersion(managed, created);
            }
        } finally {
            stop.set(true);
            reader.join();
        }

        assertNull(failure.get());
        assertEquals(0, misses.get());
    }
}
