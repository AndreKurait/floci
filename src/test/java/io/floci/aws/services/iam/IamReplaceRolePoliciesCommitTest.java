package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Replacing a service role's policies changes its attachments, inline policies and boundary together: a refused store
 * write must leave all of them, and the attachment counts, as the store holds them.
 */
class IamReplaceRolePoliciesCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String OLD_INLINE = policyDocument("old");
    private static final String NEW_INLINE = policyDocument("new");

    private final AtomicBoolean refuse = new AtomicBoolean();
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
                if (refuse.get()) {
                    throw new IllegalStateException("the role store refused the write");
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
        iam.replaceRolePolicies("worker", roleId, List.of(first), Map.of("old", OLD_INLINE), boundary, 3600);
    }

    @Test
    void aRefusedReplacementLeavesTheRoleAndTheCountsAsTheStoreHoldsThem() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.replaceRolePolicies("worker", roleId, List.of(second),
                Map.of("new", NEW_INLINE), null, 7200));

        IamRole role = iam.getRole("worker");
        assertEquals(List.of(first), role.getAttachedPolicyArns());
        assertEquals(Map.of("old", OLD_INLINE), role.getInlinePolicies());
        assertEquals(boundary, role.getPermissionsBoundaryArn());
        assertEquals(3600, role.getMaxSessionDuration());
        assertEquals(1, iam.getPolicy(first).getAttachmentCount());
        assertEquals(0, iam.getPolicy(second).getAttachmentCount());
    }

    @Test
    void aReplacementAfterARefusedOneStartsFromTheStoredRoleAndMovesTheCounts() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> iam.replaceRolePolicies("worker", roleId, List.of(second),
                Map.of("new", NEW_INLINE), null, 7200));
        refuse.set(false);

        iam.replaceRolePolicies("worker", roleId, List.of(second), Map.of("new", NEW_INLINE), null, 7200);

        IamRole role = iam.getRole("worker");
        assertEquals(List.of(second), role.getAttachedPolicyArns());
        assertEquals(Map.of("new", NEW_INLINE), role.getInlinePolicies());
        assertNull(role.getPermissionsBoundaryArn());
        assertEquals(7200, role.getMaxSessionDuration());
        assertEquals(0, iam.getPolicy(first).getAttachmentCount());
        assertEquals(1, iam.getPolicy(second).getAttachmentCount());
    }

    @Test
    void aReplacementNamingAMissingPolicyChangesNothing() {
        assertThrows(RuntimeException.class, () -> iam.replaceRolePolicies("worker", roleId,
                List.of(second + "Missing"), Map.of(), null, 3600));

        assertEquals(List.of(first), iam.getRole("worker").getAttachedPolicyArns());
        assertEquals(1, iam.getPolicy(first).getAttachmentCount());
    }
}
