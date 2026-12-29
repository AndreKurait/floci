package io.floci.aws.services.identitystore;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.identitystore.model.Group;
import io.floci.aws.services.identitystore.model.Membership;
import io.floci.aws.services.identitystore.model.User;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Identity Store answers IAM with the group and the user of a membership its id names, and with the group, user or
 * membership a lookup's members find, as its handlers find them, and with what a condition key of its own holds.
 */
class IdentityStoreStoredResourceArnsTest {

    private static final String STORE = "d-1234567890";
    private static final String GLOBAL_PARTITION = "000000000000";
    private static final String REGION = "us-east-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private IdentityStoreService service;
    private SsoAdminService ssoAdmin;
    private IdentityStoreStoredResourceArns stored;
    private Group group;
    private User user;
    private Membership membership;

    @BeforeEach
    void setUp() {
        service = new IdentityStoreService(AccountAwareStorageBackend.inMemory(GLOBAL_PARTITION),
                AccountAwareStorageBackend.inMemory(GLOBAL_PARTITION),
                AccountAwareStorageBackend.inMemory(GLOBAL_PARTITION),
                AccountAwareStorageBackend.inMemory(GLOBAL_PARTITION),
                AccountAwareStorageBackend.inMemory(GLOBAL_PARTITION), mapper);
        ssoAdmin = Mockito.mock(SsoAdminService.class);
        stored = new IdentityStoreStoredResourceArns(service, ssoAdmin, new RegionResolver(REGION, GLOBAL_PARTITION));
        group = service.createGroup(mapper.createObjectNode().put("IdentityStoreId", STORE)
                .put("DisplayName", "Admins"));
        user = service.createUser(mapper.createObjectNode().put("IdentityStoreId", STORE).put("UserName", "alice")
                .put("DisplayName", "Alice"));
        ObjectNode request = mapper.createObjectNode().put("IdentityStoreId", STORE).put("GroupId", group.groupId());
        request.putObject("MemberId").put("UserId", user.userId());
        membership = service.createMembership(request);
    }

    @Test
    void aMembershipReachesItsGroupAndItsUser() {
        assertEquals(List.of("arn:aws:identitystore:::group/" + group.groupId(),
                        "arn:aws:identitystore:::user/" + user.userId()),
                stored.through("MembershipId", membership.membershipId(), REGION));
        assertEquals(List.of(), stored.through("MembershipId", "1234567890-missing", REGION));
        assertEquals(List.of(), stored.through("GroupId", group.groupId(), REGION));
    }

    @Test
    void aLookupFindsWhatItsHandlerFinds() {
        assertEquals(Optional.of("arn:aws:identitystore:::membership/" + membership.membershipId()),
                stored.findByMembers("GroupMembership", List.of("IdentityStoreId", "GroupId", "MemberId.UserId"),
                        List.of(STORE, group.groupId(), user.userId()), REGION));
        assertEquals(Optional.of("arn:aws:identitystore:::user/" + user.userId()),
                stored.findByMembers("User", List.of("IdentityStoreId",
                                "AlternateIdentifier.UniqueAttribute.AttributePath",
                                "AlternateIdentifier.UniqueAttribute.AttributeValue"),
                        List.of(STORE, "userName", "alice"), REGION));
        assertEquals(Optional.of("arn:aws:identitystore:::group/" + group.groupId()),
                stored.findByMembers("Group", List.of("IdentityStoreId",
                                "AlternateIdentifier.UniqueAttribute.AttributePath",
                                "AlternateIdentifier.UniqueAttribute.AttributeValue"),
                        List.of(STORE, "displayName", "Admins"), REGION));
    }

    @Test
    void aStoresPrimaryRegionIsItsInstances() {
        SsoInstance instance = new SsoInstance("arn:aws:sso:::instance/ssoins-1234567890abcdef", STORE, "org",
                "111122223333", "eu-central-1", 0L, "ACTIVE", null, false, null);
        Mockito.when(ssoAdmin.instanceOfIdentityStore(STORE)).thenReturn(Optional.of(instance));
        for (String name : List.of(STORE, "arn:aws:identitystore::111122223333:identitystore/" + STORE)) {
            assertEquals(Optional.of(List.of("eu-central-1")), stored.recordedOf("Identitystore", name,
                    "PrimaryRegion", mapper.createObjectNode(), REGION));
        }
        // A store no instance holds was enabled in no Region.
        assertEquals(Optional.of(List.of()), stored.recordedOf("Identitystore", "d-0000000000", "PrimaryRegion",
                mapper.createObjectNode(), REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"User", "Group"})
    void theIssuersOfAnIdentityAreItsIdentifiersAndUnknownToAnUpdateOfThem(String type) {
        String arn = "arn:aws:identitystore::111122223333:identitystore/" + STORE;
        Mockito.when(ssoAdmin.identityStoreArn(STORE, GLOBAL_PARTITION, REGION)).thenReturn(arn);
        String id = "User".equals(type) ? user.userId() : group.groupId();
        ObjectNode adopted = update(type, id, "externalIds", "[{\"Issuer\":\"https://one\",\"Id\":\"1\"}]");
        assertEquals(Optional.of(List.of()), issuers(type, id, mapper.createObjectNode()));
        assertEquals(Optional.empty(), issuers(type, id, adopted));

        if ("User".equals(type)) {
            service.updateUser(adopted);
        } else {
            service.updateGroup(adopted);
        }
        Optional<List<String>> one = Optional.of(List.of(arn + "/provisioningtenant/https://one"));
        assertEquals(one, issuers(type, id, mapper.createObjectNode()));
        assertEquals(one, issuers(type, id, adopted));
        assertEquals(one, issuers(type, id, update(type, id, "displayName", "\"Other\"")));
        // An update the store refuses changes nothing.
        assertEquals(one, issuers(type, id, update(type, id, "noSuchAttribute", "\"x\"")));
        for (String value : List.of("[]", "[{\"Issuer\":\"https://two\",\"Id\":\"1\"}]")) {
            assertEquals(Optional.empty(), issuers(type, id, update(type, id, "externalIds", value)), value);
        }
        assertEquals(Optional.of(List.of()), issuers(type, "1234567890-missing", mapper.createObjectNode()));
    }

    private Optional<List<String>> issuers(String type, String id, ObjectNode request) {
        return stored.recordedOf(type, id, "ExternalIds.Issuer", request, REGION);
    }

    private ObjectNode update(String type, String id, String path, String value) {
        ObjectNode request = mapper.createObjectNode().put("IdentityStoreId", STORE).put(type + "Id", id);
        request.putArray("Operations").addObject().put("AttributePath", path)
                .set("AttributeValue", mapper.readTree(value));
        return request;
    }

    @Test
    void anIdentityStoreIsTheOneInTheAccountWhoseInstanceHoldsIt() {
        Mockito.when(ssoAdmin.identityStoreOwner(STORE)).thenReturn(Optional.of("111122223333"));
        assertEquals(Optional.of("arn:aws:identitystore::111122223333:identitystore/" + STORE),
                stored.find("Identitystore", List.of(STORE), REGION));
        // A store no instance holds is not answered, so it stays in the caller's account.
        Mockito.when(ssoAdmin.identityStoreOwner("d-0000000000")).thenReturn(Optional.empty());
        assertEquals(Optional.empty(), stored.find("Identitystore", List.of("d-0000000000"), REGION));
    }

    @Test
    void anIdentityStoreNamedByItsArnIsReachedInTheAccountHoldingItAlone() {
        SsoInstance instance = new SsoInstance("arn:aws:sso:::instance/ssoins-1234567890abcdef", STORE, "org",
                "111122223333", REGION, 0L, "ACTIVE", null, false, null);
        Mockito.when(ssoAdmin.instanceOfIdentityStore(STORE)).thenReturn(Optional.of(instance));
        Mockito.when(ssoAdmin.instanceOfIdentityStore("d-0000000000")).thenReturn(Optional.empty());
        String member = "444455556666";

        assertTrue(stored.reachedInItsAccount("arn:aws:identitystore::111122223333:identitystore/" + STORE, member));
        assertFalse(stored.reachedInItsAccount("arn:aws:identitystore::777788889999:identitystore/" + STORE, member));
        assertFalse(stored.reachedInItsAccount("arn:aws:identitystore::111122223333:identitystore/d-0000000000",
                member));
        assertFalse(stored.reachedInItsAccount("arn:aws:identitystore:::group/" + group.groupId(), member));
    }

    @Test
    void aLookupFindingNothingFindsNone() {
        assertEquals(Optional.empty(), stored.findByMembers("User", List.of("IdentityStoreId",
                        "AlternateIdentifier.UniqueAttribute.AttributePath",
                        "AlternateIdentifier.UniqueAttribute.AttributeValue"),
                List.of(STORE, "userName", "nobody"), REGION));
        assertEquals(Optional.empty(), stored.findByMembers("Group", List.of("IdentityStoreId",
                        "AlternateIdentifier.ExternalId.Issuer", "AlternateIdentifier.ExternalId.Id"),
                List.of(STORE, "issuer", "none"), REGION));
        assertEquals(Optional.empty(), stored.find("User", List.of("alice"), REGION));
    }
}
