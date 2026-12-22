package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Group membership decides which group policies apply to a user. It is held on both the group and the user, so a
 * refused store write must leave both as the stores hold them, and a group already stored must be stored back.
 */
class IamMembershipCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP_POLICY = policyDocument("group");

    private final AtomicBoolean refuseUsers = new AtomicBoolean();
    private final AtomicBoolean refuseGroups = new AtomicBoolean();
    private final Map<String, List<String>> storedMembers = new HashMap<>();
    private final Map<String, List<String>> storedMemberships = new HashMap<>();
    private IamService iam;
    private String memberKeyId;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, IamUser> users = new InMemoryStorage<>() {
            @Override
            public void put(String key, IamUser value) {
                if (refuseUsers.get()) {
                    throw new IllegalStateException("the user store refused the write");
                }
                storedMemberships.put(key, new ArrayList<>(value.getGroupNames()));
                super.put(key, value);
            }
        };
        InMemoryStorage<String, IamGroup> groups = new InMemoryStorage<>() {
            @Override
            public void put(String key, IamGroup value) {
                if (refuseGroups.get()) {
                    throw new IllegalStateException("the group store refused the write");
                }
                storedMembers.put(key, new ArrayList<>(value.getUserNames()));
                super.put(key, value);
            }
        };
        iam = new IamService(users, groups, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), false);
        iam.createUser("bob", "/");
        iam.createUser("carol", "/");
        iam.createGroup("team", "/");
        iam.putGroupPolicy("team", "grant", GROUP_POLICY);
        memberKeyId = iam.createAccessKey("bob").getAccessKeyId();
    }

    /** The group policies IAM evaluates for bob: what the authorization path reads from the stores. */
    private List<String> evaluatedGroupPolicies() {
        return iam.heldPolicies(memberKeyId).orElseThrow().identity().stream()
                .filter(held -> "group".equals(held.attachmentType())).map(IamService.HeldPolicy::policyName).toList();
    }

    @Test
    void aRefusedUserWriteOnAddLeavesNoMembershipAndStoresTheGroupBack() {
        refuseUsers.set(true);

        assertThrows(IllegalStateException.class, () -> iam.addUserToGroup("team", "bob"));

        assertEquals(List.of(), iam.getGroup("team").getUserNames());
        assertEquals(List.of(), iam.getUser("bob").getGroupNames());
        assertEquals(List.of(), evaluatedGroupPolicies());
        assertEquals(List.of(), storedMembers.get("team"));
    }

    @Test
    void aRefusedGroupWriteOnAddChangesNothing() {
        refuseGroups.set(true);

        assertThrows(IllegalStateException.class, () -> iam.addUserToGroup("team", "bob"));

        assertEquals(List.of(), iam.getGroup("team").getUserNames());
        assertEquals(List.of(), iam.getUser("bob").getGroupNames());
        assertEquals(List.of(), evaluatedGroupPolicies());
    }

    @Test
    void aRefusedUserWriteOnRemoveKeepsTheMembershipOnBothSides() {
        iam.addUserToGroup("team", "bob");
        assertEquals(List.of("grant"), evaluatedGroupPolicies());
        refuseUsers.set(true);

        assertThrows(IllegalStateException.class, () -> iam.removeUserFromGroup("team", "bob"));

        assertEquals(List.of("bob"), iam.getGroup("team").getUserNames());
        assertEquals(List.of("team"), iam.getUser("bob").getGroupNames());
        assertEquals(List.of("grant"), evaluatedGroupPolicies());
        assertEquals(List.of("bob"), storedMembers.get("team"));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredMembership() {
        refuseUsers.set(true);
        assertThrows(IllegalStateException.class, () -> iam.addUserToGroup("team", "bob"));
        refuseUsers.set(false);

        iam.addUserToGroup("team", "bob");
        iam.addUserToGroup("team", "carol");
        iam.removeUserFromGroup("team", "carol");

        assertEquals(List.of("bob"), iam.getGroup("team").getUserNames());
        assertEquals(List.of("team"), iam.getUser("bob").getGroupNames());
        assertEquals(List.of("grant"), evaluatedGroupPolicies());
    }

    @Test
    void aRefusedGroupWriteDuringAUserRenameLeavesTheGroupListingTheOldName() {
        iam.addUserToGroup("team", "bob");
        refuseGroups.set(true);

        assertThrows(IllegalStateException.class, () -> iam.updateUser("bob", "robert", null));

        assertEquals(List.of("bob"), iam.getGroup("team").getUserNames());
    }

    @Test
    void aRefusedUserWriteDuringAGroupRenameLeavesTheMemberListingTheOldGroup() {
        iam.addUserToGroup("team", "bob");
        refuseUsers.set(true);

        assertThrows(IllegalStateException.class, () -> iam.updateGroup("team", "squad", null));

        assertEquals(List.of("team"), iam.getUser("bob").getGroupNames());
    }

    @Test
    void theMembershipListsAreVolatile() throws NoSuchFieldException {
        assertTrue(Modifier.isVolatile(IamUser.class.getDeclaredField("groupNames").getModifiers()));
        assertTrue(Modifier.isVolatile(IamGroup.class.getDeclaredField("userNames").getModifiers()));
    }
}
