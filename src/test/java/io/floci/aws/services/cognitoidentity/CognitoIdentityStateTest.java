package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentity;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CognitoIdentityStateTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String PROVIDER = "login.example.test";
    @TempDir Path directory;

    @Test
    void providerChangeAndRemovalPreserveExistingIdentityLinks() {
        CognitoIdentityService owner = service(ACCOUNT);
        IdentityPool pool = owner.createIdentityPool(spec(), REGION);
        CognitoIdentity alice = owner.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(PROVIDER, "alice"), REGION);
        for (String replacement : new String[]{"login.other.test", null}) {
            IdentityPool update = spec();
            update.setIdentityPoolId(pool.getIdentityPoolId());
            update.setDeveloperProviderName(replacement);
            AwsException error = assertThrows(AwsException.class, () -> owner.updateIdentityPool(update, REGION));
            assertEquals("InvalidParameterException", error.getErrorCode());
            CognitoIdentityService restored = service(ACCOUNT);
            assertEquals(PROVIDER, restored.describeIdentityPool(pool.getIdentityPoolId(), REGION)
                    .getDeveloperProviderName());
            assertEquals(alice.identityId(), restored.developerIdentity(pool.getIdentityPoolId(), null,
                    Map.of(PROVIDER, "alice"), REGION).identityId());
        }
    }

    @Test
    void unchangedProviderAllowsOtherPoolUpdates() {
        CognitoIdentityService owner = service(ACCOUNT);
        IdentityPool pool = owner.createIdentityPool(spec(), REGION);
        IdentityPool update = spec();
        update.setIdentityPoolId(pool.getIdentityPoolId());
        update.setIdentityPoolName("renamed");
        owner.updateIdentityPool(update, REGION);
        IdentityPool restored = service(ACCOUNT).describeIdentityPool(pool.getIdentityPoolId(), REGION);
        assertEquals("renamed", restored.getIdentityPoolName());
        assertEquals(PROVIDER, restored.getDeveloperProviderName());
    }

    @Test
    void linksPaginationDeactivationAndDeletionSurvivePersistentReload() {
        CognitoIdentityService first = service(ACCOUNT);
        IdentityPool pool = first.createIdentityPool(spec(), REGION);
        CognitoIdentity guest = first.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        CognitoIdentity linked = first.developerIdentity(pool.getIdentityPoolId(), guest.identityId(),
                Map.of(PROVIDER, "alice"), REGION);
        first.developerIdentity(pool.getIdentityPoolId(), linked.identityId(), Map.of(PROVIDER, "bob"), REGION);
        assertThrows(AwsException.class, () -> CognitoIdentityService.requireGuest(pool, linked));
        CognitoIdentityService restarted = service(ACCOUNT);
        CognitoIdentity restored = restarted.publicIdentity(linked.identityId(), REGION);
        assertEquals(restored.described(), restarted.describeIdentity(linked.identityId(), REGION));
        assertEquals(guest.creationDate(), restored.creationDate());
        assertEquals(List.of("alice", "bob"), restored.developerUserIdentifiers());
        CognitoIdentityService.DeveloperUsers page = restarted.lookupDeveloperIdentity(pool.getIdentityPoolId(),
                restored.identityId(), null, 1, null, REGION);
        assertEquals(List.of("alice"), page.developerUserIdentifiers());
        assertEquals(List.of("bob"), restarted.lookupDeveloperIdentity(pool.getIdentityPoolId(), restored.identityId(),
                null, 1, page.nextToken(), REGION).developerUserIdentifiers());
        restarted.unlinkDeveloperIdentity(restored.identityId(), pool.getIdentityPoolId(), PROVIDER, "alice", REGION);
        restarted.unlinkDeveloperIdentity(restored.identityId(), pool.getIdentityPoolId(), PROVIDER, "bob", REGION);
        CognitoIdentityService afterUnlink = service(ACCOUNT);
        CognitoIdentity disabled = afterUnlink.publicIdentity(restored.identityId(), REGION);
        assertEquals(List.of("DISABLED"), afterUnlink.describeIdentity(restored.identityId(), REGION).logins());
        assertFalse(disabled.active());
        assertTrue(disabled.authenticated(), "Last unlink must never turn an authenticated identity into a guest");
        assertTrue(afterUnlink.listIdentities(pool.getIdentityPoolId(), 60, null, true, REGION).identities().isEmpty());
        assertThrows(AwsException.class, () -> CognitoIdentityService.requireGuest(pool, disabled));
        afterUnlink.deleteIdentities(List.of(disabled.identityId()), REGION);
        assertThrows(AwsException.class, () -> service(ACCOUNT).describeIdentity(disabled.identityId(), REGION));
        assertEquals(pool.getIdentityPoolId(), service(ACCOUNT).describeIdentityPool(pool.getIdentityPoolId(), REGION)
                .getIdentityPoolId());
    }

    @Test
    void refusesCrossPoolLinksForeignAdministrativeReadsAndInvalidDeleteBeforeMutation() {
        CognitoIdentityService owner = service(ACCOUNT);
        IdentityPool pool = owner.createIdentityPool(spec(), REGION);
        IdentityPool other = owner.createIdentityPool(spec(), REGION);
        CognitoIdentity alice = owner.developerIdentity(pool.getIdentityPoolId(), null, Map.of(PROVIDER, "alice"), REGION);
        CognitoIdentity bob = owner.developerIdentity(pool.getIdentityPoolId(), null, Map.of(PROVIDER, "bob"), REGION);
        assertThrows(AwsException.class, () -> owner.developerIdentity(pool.getIdentityPoolId(), bob.identityId(),
                Map.of(PROVIDER, "alice"), REGION));
        assertThrows(AwsException.class, () -> owner.developerIdentity(other.getIdentityPoolId(), alice.identityId(),
                Map.of(PROVIDER, "alice"), REGION));
        ObjectNode delete = JacksonConfig.jsonMapper().createObjectNode();
        delete.putArray("IdentityIdsToDelete").add(alice.identityId()).add("invalid");
        assertThrows(AwsException.class, () -> new CognitoIdentityJsonHandler(owner, JacksonConfig.jsonMapper(),
                new RequestContext()).handle("DeleteIdentities", delete, REGION));
        assertEquals(alice, owner.publicIdentity(alice.identityId(), REGION));
        assertEquals(alice.described(), owner.describeIdentity(alice.identityId(), REGION));
        CognitoIdentityService foreign = service("999999999999");
        assertThrows(AwsException.class, () -> foreign.describeIdentity(alice.identityId(), REGION));
        assertThrows(AwsException.class, () -> foreign.lookupDeveloperIdentity(pool.getIdentityPoolId(), null, "alice",
                60, null, REGION));
        assertEquals(alice, foreign.publicIdentity(alice.identityId(), REGION), "Public identity lookup resolves its owner");
        assertThrows(AwsException.class, () -> owner.publicIdentity(alice.identityId(), "us-west-2"));
        assertThrows(AwsException.class, () -> owner.getId(pool.getIdentityPoolId(), "999999999999", Map.of(), REGION));
        owner.deleteIdentityPool(pool.getIdentityPoolId(), REGION);
        assertThrows(AwsException.class, () -> service(ACCOUNT).publicIdentity(alice.identityId(), REGION));
        assertEquals(other.getIdentityPoolId(), service(ACCOUNT).describeIdentityPool(other.getIdentityPoolId(), REGION)
                .getIdentityPoolId());
    }

    @Test
    void aDeveloperIdentityIsReturnedWithTheDateItIsStoredWith() {
        AtomicLong millis = new AtomicLong();
        Clock moving = mock(Clock.class);
        when(moving.instant()).thenAnswer(call -> Instant.ofEpochMilli(millis.incrementAndGet()));
        CognitoIdentityService service = service(ACCOUNT, moving);
        IdentityPool pool = service.createIdentityPool(spec(), REGION);

        CognitoIdentity alice = service.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(PROVIDER, "alice"), REGION);

        assertEquals(alice, service.publicIdentity(alice.identityId(), REGION));
    }

    @Test
    void failedTokenPreparationDoesNotPublishADeveloperLink() {
        CognitoIdentityService service = service(ACCOUNT);
        IdentityPool pool = service.createIdentityPool(spec(), REGION);
        assertThrows(IllegalStateException.class, () -> service.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(PROVIDER, "alice"), REGION, identity -> {
                    throw new IllegalStateException("signing unavailable");
                }));
        assertTrue(service(ACCOUNT).listIdentities(pool.getIdentityPoolId(), 60, null, false, REGION)
                .identities().isEmpty());
    }

    private CognitoIdentityService service(String account) {
        return service(account, Clock.systemUTC());
    }

    private CognitoIdentityService service(String account, Clock clock) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(call ->
                store(account, call.getArgument(1), call.getArgument(2)));
        return new CognitoIdentityService(factory, new RegionResolver(REGION, account), JacksonConfig.jsonMapper(),
                null, null, null, null, clock);
    }

    private <T> StorageBackend<String, T> store(String account, String filename, TypeReference<Map<String, T>> type) {
        PersistentStorage<String, T> storage = new PersistentStorage<>(directory.resolve(filename), type);
        storage.load();
        return new AccountAwareStorageBackend<>(storage, null, account);
    }

    private IdentityPool spec() {
        IdentityPool pool = new IdentityPool();
        pool.setIdentityPoolName("identity-state");
        pool.setDeveloperProviderName(PROVIDER);
        pool.setAllowUnauthenticatedIdentities(true);
        pool.setAllowClassicFlow(true);
        return pool;
    }
}
