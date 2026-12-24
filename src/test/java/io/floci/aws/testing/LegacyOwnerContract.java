package io.floci.aws.testing;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a service does with the values it saved before stores kept accounts apart, which sit under keys with no account:
 * each goes to the account it names and to no other, whoever asks first, and to the default account when it names no
 * usable one. A test extends this and lists the service's stores.
 */
public abstract class LegacyOwnerContract {

    protected static final String REGION = "us-east-1";
    protected static final String DEFAULT_ACCOUNT = "000000000000";
    protected static final String OWNER = "111111111111";
    protected static final String OTHER = "222222222222";

    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);

    private final RequestContext request = new RequestContext();
    private final Map<String, InMemoryStorage<String, Object>> raw = new HashMap<>();
    private final InMemoryStorageFactory stores = new InMemoryStorageFactory(DEFAULT_ACCOUNT, requests());
    protected final RegionResolver regions = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
        @Override
        public String getAccountId() {
            return request.getAccountId();
        }
    };

    protected LegacyOwnerContract() {
        request.setAccountId(DEFAULT_ACCOUNT);
    }

    /**
     * A store whose values or keys name their owner: its file, how the reference to an account is written, the
     * references that name no usable account, and the key and the value a reference is saved under and in.
     */
    public record Saved(String file, Function<String, String> reference, List<String> unusable,
                           Function<String, String> key, Function<String, Object> value) {

        /** A store whose values name their owner by an ARN of {@code service}, null for one saved without it. */
        public static Saved byArn(String file, String key, String service, String resource,
                                  Function<String, Object> value) {
            return new Saved(file, account -> arn(service, account, resource),
                    Stream.of(null, "", "not-an-arn", arn(service, "", resource), arn(service, "12345", resource),
                            arn(service, "abcdefghijkl", resource)).toList(),
                    reference -> key, value);
        }

        /** A store whose values keep the ID of their owner's account. */
        public static Saved byAccountId(String file, String key, Function<String, Object> value) {
            return new Saved(file, account -> account, Stream.of(null, "", "12345", "abcdefghijkl").toList(),
                    reference -> key, value);
        }

        /**
         * A store whose keys are an ARN of {@code service}, the owner's, followed by {@code suffix}, and whose values
         * tell no owner.
         */
        public static Saved byArnInKey(String file, String service, String resource, String suffix, Object value) {
            Function<String, String> key = account -> arn(service, account, resource) + suffix;
            return new Saved(file, key, List.of("not-an-arn", key.apply(""), key.apply("12345")),
                    reference -> reference, reference -> value);
        }

        private static String arn(String service, String account, String resource) {
            return "arn:aws:" + service + ":" + REGION + ":" + account + ":" + resource;
        }
    }

    /** A store whose value names no owner and belongs to one of the {@link #saved()} values, as saved beside them. */
    public record Follower(String file, String key, Object value) {
    }

    protected abstract List<Saved> saved();

    protected List<Follower> followers() {
        return List.of();
    }

    /** The files of the stores whose values have no owner to tell and stay the default account's. */
    protected Set<String> ownerless() {
        return Set.of();
    }

    /**
     * The files of the stores first created after stores kept accounts apart. They never held a value under a key with
     * no account, so the service moves nothing in them.
     */
    protected Set<String> createdWithAnAccount() {
        return Set.of();
    }

    /** Makes the service over {@code stores} and runs what it runs before it serves a request. */
    protected abstract void start(StorageFactory stores);

    /** Runs {@code call} as {@code account}. */
    protected final void as(String account, Runnable call) {
        String before = request.getAccountId();
        request.setAccountId(account);
        try {
            call.run();
        } finally {
            request.setAccountId(before);
        }
    }

    protected final InMemoryStorage<String, Object> raw(String file) {
        return raw.computeIfAbsent(file, name -> {
            InMemoryStorage<String, Object> store = new InMemoryStorage<>();
            stores.withStore(name, store);
            return store;
        });
    }

    protected final void start() {
        saved().forEach(saved -> raw(saved.file()));
        followers().forEach(follower -> raw(follower.file()));
        start(stores);
    }

    @Test
    void everyStoreOfTheServiceIsListed() {
        start();

        Set<String> listed = new TreeSet<>(ownerless());
        listed.addAll(createdWithAnAccount());
        saved().forEach(saved -> listed.add(saved.file()));
        followers().forEach(follower -> listed.add(follower.file()));
        assertEquals(listed, new TreeSet<>(stores.files()));
    }

    @Test
    void aValueGoesToTheAccountItNamesAtStartAndToNoOther() {
        saveFor(OWNER);

        start();

        assertEach(saved(), Saved::file, saved -> {
            String key = keyFor(saved, OWNER);
            assertEquals(Set.of(OWNER + "/" + key), raw(saved.file()).keys());
            assertEquals(Set.of(OWNER), accountsFinding(saved.file(), key));
        });
        assertEach(followers(), Follower::file, follower -> {
            assertEquals(Set.of(OWNER + "/" + follower.key()), raw(follower.file()).keys());
            assertEquals(Set.of(OWNER), accountsFinding(follower.file(), follower.key()));
        });
    }

    @Test
    void aValueNamingNoUsableAccountIsTheDefaultAccounts() {
        assertEach(saved(), Saved::file, saved -> {
            for (String unusable : saved.unusable()) {
                String key = saved.key().apply(unusable);
                raw(saved.file()).clear();
                raw(saved.file()).put(key, saved.value().apply(unusable));
                start();
                assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + key), raw(saved.file()).keys(), "moved: " + unusable);

                raw(saved.file()).clear();
                raw(saved.file()).put(key, saved.value().apply(unusable));
                assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(saved.file(), key), "asked: " + unusable);
            }
        });
    }

    @Test
    void aValueBroughtInAfterTheStartIsFoundByTheAccountItNamesAlone() {
        start();
        saveFor(OWNER);

        assertEach(saved(), Saved::file, saved ->
                assertEquals(Set.of(OWNER), accountsFinding(saved.file(), keyFor(saved, OWNER))));
    }

    @Test
    void aFollowerOfNothingSavedIsTheDefaultAccounts() {
        followers().forEach(follower -> raw(follower.file()).put(follower.key(), follower.value()));

        start();

        assertEach(followers(), Follower::file, follower ->
                assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(follower.file(), follower.key())));
    }

    @Test
    void whereTheOwnerHoldsTheKeyItsOwnValueStaysAndTheOldOneIsDropped() {
        saveFor(OWNER);
        List<Object> own = new ArrayList<>();
        saved().forEach(saved -> own.add(putFor(saved.file(), OWNER + "/" + keyFor(saved, OWNER),
                saved.value().apply(saved.reference().apply(OWNER)))));
        followers().forEach(follower -> raw(follower.file())
                .put(OWNER + "/" + follower.key(), follower.value()));

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(saved().size(), warnings.size(), warnings::toString);
        List<Saved> all = saved();
        for (int i = 0; i < all.size(); i++) {
            String held = OWNER + "/" + keyFor(all.get(i), OWNER);
            assertEquals(Set.of(held), raw(all.get(i).file()).keys());
            assertSame(own.get(i), raw(all.get(i).file()).get(held).orElseThrow(), all.get(i).file());
        }
        assertEach(followers(), Follower::file, follower ->
                assertEquals(Set.of(OWNER + "/" + follower.key()), raw(follower.file()).keys()));
    }

    @Test
    void aSecondStartMovesAndWarnsOfNothing() {
        saveFor(OWNER);
        start();
        Map<String, Set<String>> moved = new HashMap<>();
        raw.forEach((file, store) -> moved.put(file, Set.copyOf(store.keys())));

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertTrue(warnings.isEmpty(), warnings::toString);
        raw.forEach((file, store) -> assertEquals(moved.get(file), store.keys(), file));
    }

    /** Saves one value of every store, and what follows them, under keys with no account, naming {@code account}. */
    protected final void saveFor(String account) {
        saved().forEach(saved -> putFor(saved.file(), keyFor(saved, account),
                saved.value().apply(saved.reference().apply(account))));
        followers().forEach(follower -> putFor(follower.file(), follower.key(), follower.value()));
    }

    private Object putFor(String file, String key, Object value) {
        raw(file).put(key, value);
        return value;
    }

    private static String keyFor(Saved saved, String account) {
        return saved.key().apply(saved.reference().apply(account));
    }

    /** The accounts that find {@code key} in the store of {@code file}, each asking in turn, the owner after another. */
    private Set<String> accountsFinding(String file, String key) {
        AccountAwareStorageBackend<Object> store = stores.create("any", file, null);
        Set<String> found = new TreeSet<>();
        for (String account : OTHERS_FIRST) {
            as(account, () -> store.get(key).ifPresent(value -> found.add(account)));
        }
        return found;
    }

    private static <T> void assertEach(List<T> items, Function<T, String> name, ThrowingConsumer<T> check) {
        assertAll(items.stream().map(item -> (Executable) () -> assertAll(name.apply(item), () -> check.accept(item))));
    }

    private interface ThrowingConsumer<T> {
        void accept(T item) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private Instance<RequestContext> requests() {
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(request);
        return instance;
    }
}
