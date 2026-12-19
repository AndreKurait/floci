package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Inline policies are an authorization input: a refused store write must leave every reader the policies the store
 * holds, for a user, a group and a role.
 */
class IamInlinePolicyCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String ORIGINAL = policyDocument("original");
    private static final String CHANGED = policyDocument("changed");
    private static final String SIBLING = policyDocument("sibling");

    enum Kind { USER, GROUP, ROLE }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private IamService iam;
    private String memberKeyId;
    private String userKeyId;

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
        iam.createUser("bob", "/");
        iam.createGroup("team", "/");
        iam.addUserToGroup("team", "bob");
        iam.createRole("worker", "/", EMPTY_POLICY_DOCUMENT, null, 3600, Map.of());
        userKeyId = iam.createAccessKey("alice").getAccessKeyId();
        memberKeyId = iam.createAccessKey("bob").getAccessKeyId();
        put(Kind.USER, "kept", SIBLING);
        put(Kind.GROUP, "kept", SIBLING);
        put(Kind.ROLE, "kept", SIBLING);
        put(Kind.USER, "p", ORIGINAL);
        put(Kind.GROUP, "p", ORIGINAL);
        put(Kind.ROLE, "p", ORIGINAL);
    }

    private void put(Kind kind, String name, String document) {
        switch (kind) {
            case USER -> iam.putUserPolicy("alice", name, document);
            case GROUP -> iam.putGroupPolicy("team", name, document);
            case ROLE -> iam.putRolePolicy("worker", name, document);
        }
    }

    private void delete(Kind kind, String name) {
        switch (kind) {
            case USER -> iam.deleteUserPolicy("alice", name);
            case GROUP -> iam.deleteGroupPolicy("team", name);
            case ROLE -> iam.deleteRolePolicy("worker", name);
        }
    }

    /** The inline policies IAM evaluates for the principal: what the authorization path reads from the stores. */
    private Map<String, String> evaluated(Kind kind) {
        Map<String, String> inline = new LinkedHashMap<>();
        switch (kind) {
            case USER -> iam.heldPolicies(userKeyId).orElseThrow().identity().stream()
                    .filter(held -> held.policyName() != null)
                    .forEach(held -> inline.put(held.policyName(), held.document()));
            case GROUP -> iam.heldPolicies(memberKeyId).orElseThrow().identity().stream()
                    .filter(held -> held.policyName() != null && "group".equals(held.attachmentType()))
                    .forEach(held -> inline.put(held.policyName(), held.document()));
            case ROLE -> inline.putAll(iam.getRole("worker").getInlinePolicies());
        }
        return new TreeMap<>(inline);
    }

    private Map<String, String> sorted(String... pairs) {
        Map<String, String> expected = new TreeMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            expected.put(pairs[i], pairs[i + 1]);
        }
        return expected;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedPutLeavesEveryReaderThePoliciesTheStoreHolds(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> put(kind, "p", CHANGED));
        assertThrows(IllegalStateException.class, () -> put(kind, "added", CHANGED));

        assertEquals(sorted("kept", SIBLING, "p", ORIGINAL), evaluated(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedDeleteLeavesThePolicyInPlace(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> delete(kind, "p"));

        assertEquals(sorted("kept", SIBLING, "p", ORIGINAL), evaluated(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteAfterARefusedOneStartsFromThePoliciesTheStoreHolds(Kind kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> put(kind, "p", CHANGED));
        refuse.set(false);

        put(kind, "added", CHANGED);
        delete(kind, "kept");

        assertEquals(sorted("added", CHANGED, "p", ORIGINAL), evaluated(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedRollbackOfAPutLeavesThePutDocument(Kind kind) {
        InlinePolicyChange change = switch (kind) {
            case USER -> iam.putUserPolicyWithRollback("alice", "p", CHANGED);
            case GROUP -> iam.putGroupPolicyWithRollback("team", "p", CHANGED);
            case ROLE -> iam.putRolePolicyWithRollback("worker", "p", CHANGED);
        };
        assertEquals(sorted("kept", SIBLING, "p", CHANGED), evaluated(kind));
        refuse.set(true);

        assertThrows(IllegalStateException.class, change.rollback()::run);

        assertEquals(sorted("kept", SIBLING, "p", CHANGED), evaluated(kind));
        refuse.set(false);
        change.rollback().run();
        assertEquals(sorted("kept", SIBLING, "p", ORIGINAL), evaluated(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedRollbackOfADeleteLeavesThePolicyDeleted(Kind kind) {
        InlinePolicyChange change = switch (kind) {
            case USER -> iam.deleteUserPolicyWithRollback("alice", "p");
            case GROUP -> iam.deleteGroupPolicyWithRollback("team", "p");
            case ROLE -> iam.deleteRolePolicyWithRollback("worker", "p");
        };
        refuse.set(true);

        assertThrows(IllegalStateException.class, change.rollback()::run);

        assertEquals(sorted("kept", SIBLING), evaluated(kind));
    }

    @Test
    void aMapAReaderTookIsNotChangedByALaterWrite() {
        Map<String, String> before = iam.getRole("worker").getInlinePolicies();

        put(Kind.ROLE, "added", CHANGED);

        assertEquals(sorted("kept", SIBLING, "p", ORIGINAL), new TreeMap<>(before));
    }
}
