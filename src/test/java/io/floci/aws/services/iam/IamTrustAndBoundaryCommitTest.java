package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.TRUST_POLICY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A role's trust policy and a principal's permissions boundary are authorization inputs: a refused store write must
 * leave every reader the value the store holds.
 */
class IamTrustAndBoundaryCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_TRUST =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private IamService iam;
    private String userKeyId;
    private String boundary;
    private String otherBoundary;
    private String originalTrust;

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
        iam.createRole("worker", "/", TRUST_POLICY, null, 3600, Map.of());
        userKeyId = iam.createAccessKey("alice").getAccessKeyId();
        boundary = iam.createPolicy("boundary", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn();
        otherBoundary = iam.createPolicy("other", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn();
        originalTrust = iam.getRole("worker").getAssumeRolePolicyDocument();
        iam.putUserPermissionsBoundary("alice", boundary);
        iam.putRolePermissionsBoundary("worker", boundary);
    }

    private String userBoundary() {
        return iam.heldPolicies(userKeyId).orElseThrow().permissionsBoundaryArn();
    }

    @Test
    void aRefusedTrustPolicyUpdateLeavesTheStoredTrustPolicy() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.updateAssumeRolePolicy("worker", OTHER_TRUST));
        assertThrows(IllegalStateException.class,
                () -> iam.updateAssumeRolePolicy("worker", OTHER_TRUST, iam.getRole("worker").getRoleId()));
        assertThrows(IllegalStateException.class,
                () -> iam.restoreAssumeRolePolicy("worker", OTHER_TRUST, iam.getRole("worker").getRoleId()));

        assertEquals(originalTrust, iam.getRole("worker").getAssumeRolePolicyDocument());
    }

    @Test
    void aTrustPolicyWriteAfterARefusedOneStartsFromTheStoredPolicy() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> iam.updateAssumeRolePolicy("worker", OTHER_TRUST));
        refuse.set(false);

        iam.updateAssumeRolePolicy("worker", OTHER_TRUST);

        assertEquals(true, iam.getRole("worker").getAssumeRolePolicyDocument().contains("lambda.amazonaws.com"));
    }

    @Test
    void aRefusedBoundaryChangeLeavesTheBoundaryTheStoreHolds() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.putUserPermissionsBoundary("alice", otherBoundary));
        assertThrows(IllegalStateException.class, () -> iam.deleteUserPermissionsBoundary("alice"));
        assertThrows(IllegalStateException.class, () -> iam.putRolePermissionsBoundary("worker", otherBoundary));
        assertThrows(IllegalStateException.class, () -> iam.deleteRolePermissionsBoundary("worker"));

        assertEquals(boundary, userBoundary());
        assertEquals(boundary, iam.getRole("worker").getPermissionsBoundaryArn());
    }

    @Test
    void aBoundaryWriteAfterARefusedOneStartsFromTheStoredBoundary() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> iam.deleteUserPermissionsBoundary("alice"));
        assertThrows(IllegalStateException.class, () -> iam.putRolePermissionsBoundary("worker", otherBoundary));
        refuse.set(false);

        iam.deleteUserPermissionsBoundary("alice");
        iam.putRolePermissionsBoundary("worker", otherBoundary);

        assertNull(userBoundary());
        assertEquals(otherBoundary, iam.getRole("worker").getPermissionsBoundaryArn());
    }
}
