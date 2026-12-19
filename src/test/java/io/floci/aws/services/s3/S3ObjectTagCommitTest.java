package io.floci.aws.services.s3;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An object version's tags are an authorization input (s3:ExistingObjectTag): a store that refuses a tagging write must
 * leave every reader the tags the store holds, whether the version is stored under one key or, in a versioned bucket,
 * under its version key and the latest key.
 */
class S3ObjectTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET = "tagged";
    private static final String KEY = "doc.txt";
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

    @TempDir
    Path directory;

    /** Writes the store still accepts; negative for any number. */
    private final AtomicInteger allowed = new AtomicInteger(-1);
    private S3Service service;
    private String version;

    private void open(boolean versioned) {
        InMemoryStorage<String, S3Object> raw = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, S3Object value) {
                refuseWhenSpent();
                super.put(key, value);
            }

            @Override
            public synchronized void putAllAtomically(Map<String, S3Object> entries) {
                refuseWhenSpent();
                super.putAllAtomically(entries);
            }

            private void refuseWhenSpent() {
                int left = allowed.get();
                if (left == 0) {
                    throw new IllegalStateException("the object store refused the write");
                }
                if (left > 0) {
                    allowed.decrementAndGet();
                }
            }
        };
        AccountAwareStorageBackend<Bucket> buckets = AccountAwareStorageBackend.inMemory(ACCOUNT);
        AccountAwareStorageBackend<S3Object> objects = new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
        service = new S3Service(buckets, objects, directory, true, false);
        service.createBucket(BUCKET, "us-east-1");
        if (versioned) {
            service.putBucketVersioning(BUCKET, "Enabled");
        }
        version = service.putObject(BUCKET, KEY, "payload".getBytes(UTF_8), "text/plain", Map.of()).getVersionId();
        service.putObjectTagging(BUCKET, KEY, null, new HashMap<>(SEED));
    }

    private Map<String, String> read() {
        return service.getObjectTagging(BUCKET, KEY, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(boolean versioned) {
        open(versioned);
        allowed.set(0);

        assertThrows(IllegalStateException.class,
                () -> service.putObjectTagging(BUCKET, KEY, null, new HashMap<>(Map.of("env", "dev"))));

        assertEquals(SEED, read());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagDeleteLeavesTheTagsInPlaceForTheNextAuthorization(boolean versioned) {
        open(versioned);
        allowed.set(0);

        assertThrows(IllegalStateException.class, () -> service.deleteObjectTagging(BUCKET, KEY, null));

        assertEquals(SEED, read());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds(boolean versioned) {
        open(versioned);
        allowed.set(0);
        assertThrows(IllegalStateException.class,
                () -> service.putObjectTagging(BUCKET, KEY, null, new HashMap<>(Map.of("env", "dev"))));
        allowed.set(-1);

        service.putObjectTagging(BUCKET, KEY, null, new HashMap<>(Map.of("owner", "ops")));

        assertEquals(Map.of("owner", "ops"), read());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook(boolean versioned) {
        open(versioned);
        Map<String, String> before = read();

        service.putObjectTagging(BUCKET, KEY, null, new HashMap<>(Map.of("env", "dev")));
        Map<String, String> after = read();

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev"), after);
        assertNotSame(before, after);
        assertThrows(UnsupportedOperationException.class, () -> after.put("late", "write"));
    }

    /**
     * In a versioned bucket the current version is stored under its version key and under the latest key. When the
     * store takes the first entry and refuses the second, the version no reader can reach has no new tags either.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true})
    void aStoreThatRefusesTheSecondOfTheTwoEntriesLeavesTheMemoryTagsAsTheyWere(boolean versioned) {
        open(versioned);
        allowed.set(1);

        assertThrows(IllegalStateException.class,
                () -> service.putObjectTagging(BUCKET, KEY, null, new HashMap<>(Map.of("env", "dev"))));

        assertEquals(SEED, read());
        assertEquals(SEED, service.getObjectTagging(BUCKET, KEY, version));
    }
}
