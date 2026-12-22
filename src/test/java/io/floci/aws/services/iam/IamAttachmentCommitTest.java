package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamService.HeldPolicy;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Attached managed policies are an authorization input: a refused store write must leave every reader the policies the
 * store holds, for a user, a group and a role.
 */
class IamAttachmentCommitTest {
    private static final String ACCOUNT = "000000000000";

    enum Kind { USER, GROUP, ROLE }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private IamService iam;
    private String accessKeyId;
    private String first;
    private String second;

    private <V> InMemoryStorage<String, V> refusing() {
        return new InMemoryStorage<>() {
            @Override
            public void put(String key, V value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @BeforeEach
    void setUp() {
        iam = new IamService(this.<IamUser>refusing(), this.<IamGroup>refusing(), this.<IamRole>refusing(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), false);
        iam.createUser("alice", "/");
        iam.createGroup("team", "/");
        iam.createUser("bob", "/");
        iam.addUserToGroup("team", "bob");
        iam.createRole("worker", "/", EMPTY_POLICY_DOCUMENT, null, 3600, Map.of());
        accessKeyId = iam.createAccessKey("alice").getAccessKeyId();
        first = iam.createPolicy("first", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        second = iam.createPolicy("second", "/", null, IDENTITY_POLICY, Map.of()).getArn();
    }

    private void attach(Kind kind, String policyArn) {
        switch (kind) {
            case USER -> iam.attachUserPolicy("alice", policyArn);
            case GROUP -> iam.attachGroupPolicy("team", policyArn);
            case ROLE -> iam.attachRolePolicy("worker", policyArn);
        }
    }

    private void detach(Kind kind, String policyArn) {
        switch (kind) {
            case USER -> iam.detachUserPolicy("alice", policyArn);
            case GROUP -> iam.detachGroupPolicy("team", policyArn);
            case ROLE -> iam.detachRolePolicy("worker", policyArn);
        }
    }

    /** The managed policies IAM evaluates for the principal: what the authorization path reads from the stores. */
    private List<String> evaluated(Kind kind) {
        return switch (kind) {
            case USER -> iam.heldPolicies(accessKeyId).orElseThrow().identity().stream().map(HeldPolicy::arn).toList();
            case GROUP -> iam.getGroup("team").getAttachedPolicyArns();
            case ROLE -> iam.getRole("worker").getAttachedPolicyArns();
        };
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedAttachLeavesEveryReaderThePoliciesTheStoreHolds(Kind kind) {
        attach(kind, first);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> attach(kind, second));

        assertEquals(List.of(first), evaluated(kind));
        assertEquals(1, iam.getPolicy(first).getAttachmentCount());
        assertEquals(0, iam.getPolicy(second).getAttachmentCount());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedDetachLeavesThePolicyAttached(Kind kind) {
        attach(kind, first);
        attach(kind, second);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> detach(kind, first));

        assertEquals(List.of(first, second), evaluated(kind));
        assertEquals(1, iam.getPolicy(first).getAttachmentCount());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteAfterARefusedOneStartsFromThePoliciesTheStoreHolds(Kind kind) {
        attach(kind, first);
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> attach(kind, second));
        refuse.set(false);

        attach(kind, second);
        detach(kind, first);

        assertEquals(List.of(second), evaluated(kind));
        assertEquals(0, iam.getPolicy(first).getAttachmentCount());
        assertEquals(1, iam.getPolicy(second).getAttachmentCount());
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"USER", "ROLE"})
    void aRefusedRollbackOfADetachLeavesThePolicyDetached(Kind kind) {
        attach(kind, first);
        Runnable rollback = kind == Kind.USER ? iam.detachUserPolicyWithRollback("alice", first)
                : iam.detachRolePolicyWithRollback("worker", first);
        assertEquals(List.of(), evaluated(kind));
        refuse.set(true);

        assertThrows(IllegalStateException.class, rollback::run);

        assertEquals(List.of(), evaluated(kind));
        refuse.set(false);
        rollback.run();
        assertEquals(List.of(first), evaluated(kind));
    }

    @Test
    void aListAReaderTookIsNotChangedByALaterWrite() {
        attach(Kind.ROLE, first);
        List<String> before = iam.getRole("worker").getAttachedPolicyArns();

        attach(Kind.ROLE, second);

        assertEquals(List.of(first), before);
        assertEquals(List.of(first, second), iam.getRole("worker").getAttachedPolicyArns());
    }
}
