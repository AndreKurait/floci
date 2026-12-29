package io.floci.aws.services.iam;

import io.floci.aws.core.common.GivenEncryptionContext;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The setting and what is kept of a context, for an invented service. */
class ForwardedEncryptionContextsTest {

    private static final String CREATE = "example:CreateThing";
    private static final String THING = "arn:aws:example:us-east-1:111122223333:thing/one";
    private static final String PART = THING + "/part/a";
    private static final Map<String, String> CONTEXT = Map.of("workload", "search-1");
    private static final List<Forwarded> ENCRYPT = uses("kms:GenerateDataKey", "kms:Decrypt");
    private static final List<Forwarded> DECRYPT = uses("kms:Decrypt");

    private final AccountAwareStorageBackend<Map<String, String>> store =
            AccountAwareStorageBackend.inMemory("000000000000");
    private GivenEncryptionContext served;
    private final ForwardedEncryptionContexts contexts = contexts(CREATE + "=settings.workloadContext");

    private ForwardedEncryptionContexts contexts(String... entries) {
        return new ForwardedEncryptionContexts(List.of(entries), () -> served, () -> store);
    }

    private static List<Forwarded> uses(String... actions) {
        return List.of(actions).stream()
                .map(action -> new Forwarded(action, "key", null, "example", false, null, null, null)).toList();
    }

    private static GivenEncryptionContext read(ForwardedEncryptionContexts contexts, String operation, Object request) {
        return contexts.read(operation, JacksonConfig.jsonMapper().valueToTree(request));
    }

    /** What goes with {@code uses} for {@code arn}, once they are allowed. */
    private Map<String, String> made(List<Forwarded> uses, String arn) {
        Map<String, String> pairs = contexts.of(uses, arn);
        contexts.keep(uses, arn, pairs);
        return pairs;
    }

    private void encrypted(String arn, Map<String, String> pairs) {
        served = new GivenEncryptionContext("example", pairs);
        made(ENCRYPT, arn);
        contexts.answered(served);
        served = null;
    }

    @Test
    void theNamedMemberOfTheOperationsRequestGivesItsPairs() {
        Map<String, Object> request = Map.of("name", "one", "settings",
                Map.of("workloadContext", Map.of("workload", "search-1", "blank", "", "number", 1)));
        assertEquals(new GivenEncryptionContext("example", CONTEXT), read(contexts, CREATE, request));
        for (Object without : List.of(Map.of(), Map.of("settings", "text"),
                Map.of("settings", Map.of("workloadContext", "text")))) {
            assertEquals(new GivenEncryptionContext("example", Map.of()), read(contexts, CREATE, without),
                    without.toString());
        }
        assertEquals(Map.of(), contexts.read(CREATE, null).pairs());
        assertEquals(Map.of(), read(contexts, "example:CopyThing", request).pairs());
        assertFalse(contexts.reads("example:CopyThing"));
        assertTrue(contexts.deletes("example:DeleteThing"));
        assertFalse(contexts.deletes("example:DeleteThings"));
    }

    @Test
    void unsetNothingIsReadOrKept() {
        ForwardedEncryptionContexts unset = contexts();
        served = new GivenEncryptionContext("example", CONTEXT);
        unset.keep(ENCRYPT, THING, CONTEXT);
        assertTrue(unset.isEmpty());
        assertEquals(Map.of(), unset.of(ENCRYPT, THING));
        assertTrue(store.keysForAccount("111122223333").isEmpty());
    }

    // Catches: a resource that is read without the context it was encrypted with, after a restart too.
    @Test
    void whatAResourceWasEncryptedWithGoesWithLaterRequestsForItAndBelowIt() {
        encrypted(THING, CONTEXT);
        for (String arn : List.of(THING, PART)) {
            assertEquals(CONTEXT, made(DECRYPT, arn), arn);
            assertEquals(CONTEXT, contexts(CREATE + "=other").of(DECRYPT, arn), arn);
        }
        assertEquals(Map.of(), made(DECRYPT, THING + "-2"));

        encrypted(PART, Map.of());
        assertEquals(Map.of(), made(DECRYPT, PART));
        assertEquals(CONTEXT, made(DECRYPT, THING));
    }

    // Catches: a new resource, or new data, that an old context still allows.
    @Test
    void encryptingAgainOrDeletingEndsAContext() {
        encrypted(THING, CONTEXT);
        // Work no request waits for, which gives no context.
        assertEquals(Map.of(), made(ENCRYPT, THING));
        assertEquals(Map.of(), made(DECRYPT, THING));

        encrypted(THING, CONTEXT);
        encrypted(PART, Map.of("workload", "search-2"));
        encrypted(THING + "-2", CONTEXT);
        contexts.forget(THING);
        for (String arn : List.of(THING, PART)) {
            assertEquals(Map.of(), made(DECRYPT, arn), arn);
        }
        assertEquals(CONTEXT, made(DECRYPT, THING + "-2"));
        contexts.forget("*");
    }

    // Catches: a request that fails after its key check and leaves its context to a resource it never made or changed.
    @Test
    void onlyTheRequestItselfSeesItsContextUntilItSucceeds() {
        encrypted(THING, CONTEXT);
        Map<String, String> other = Map.of("workload", "search-2");
        for (String arn : List.of(THING, PART)) {
            served = new GivenEncryptionContext("example", other);
            made(ENCRYPT, arn);
            assertEquals(other, contexts.of(DECRYPT, arn), arn);
            served = GivenEncryptionContext.nothing();
            assertEquals(CONTEXT, contexts.of(DECRYPT, arn), arn);
        }
        served = GivenEncryptionContext.nothing();
        assertEquals(Map.of(), made(ENCRYPT, THING));
        served = null;
        assertEquals(CONTEXT, contexts.of(DECRYPT, THING));
        assertEquals(List.of(THING), List.copyOf(store.keysForAccount("111122223333")));
    }

    @Test
    void aContextGivenToOneServiceIsNoOtherServices() {
        served = new GivenEncryptionContext("other", CONTEXT);
        assertEquals(Map.of(), made(ENCRYPT, THING));
        assertEquals(Map.of(), made(DECRYPT, THING));
    }

    @Test
    void malformedEntriesAreRefused() {
        for (String entry : List.of(CREATE, "example=context", "=context", CREATE + "=", CREATE + "=settings..context",
                CREATE + "=.context")) {
            assertThrows(IllegalArgumentException.class, () -> contexts(entry), entry);
        }
        assertThrows(IllegalArgumentException.class, () -> contexts(CREATE + "=a", CREATE + "=b"));
    }
}
